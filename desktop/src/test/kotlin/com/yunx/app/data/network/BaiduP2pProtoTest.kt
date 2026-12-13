package com.yunx.app.data.network

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seed / TPDATA 的最小 protobuf 编解码（PR 新增协议层，之前没有单测）。
 */
class BaiduP2pProtoTest {

    private class Proto {
        private val out = ByteArrayOutputStream()

        fun varint(field: Int, value: Long) {
            tag(field, 0)
            writeVarint(value)
        }

        fun bytes(field: Int, value: ByteArray) {
            tag(field, 2)
            writeVarint(value.size.toLong())
            out.write(value)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun tag(field: Int, wire: Int) = writeVarint((field.toLong() shl 3) or wire.toLong())

        private fun writeVarint(value: Long) {
            var current = value
            while (current and 0x7FL.inv() != 0L) {
                out.write(((current and 0x7F) or 0x80).toInt())
                current = current ushr 7
            }
            out.write((current and 0x7F).toInt())
        }
    }

    /** 顶层字段解码：wire=0 → Long，wire=2 → ByteArray。 */
    private fun parseFields(bytes: ByteArray): Map<Int, List<Any>> {
        val fields = linkedMapOf<Int, MutableList<Any>>()
        var index = 0
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val value = bytes[index++].toInt() and 0xFF
                result = result or ((value and 0x7F).toLong() shl shift)
                if (value and 0x80 == 0) return result
                shift += 7
            }
        }
        while (index < bytes.size) {
            val tag = readVarint()
            val field = (tag ushr 3).toInt()
            when (tag and 7L) {
                0L -> fields.getOrPut(field) { mutableListOf() }.add(readVarint())
                2L -> {
                    val length = readVarint().toInt()
                    val value = bytes.copyOfRange(index, index + length)
                    index += length
                    fields.getOrPut(field) { mutableListOf() }.add(value)
                }
                else -> error("测试数据里出现了未处理的 wire type: ${tag and 7L}")
            }
        }
        return fields
    }

    private fun ipInt(ip: String): Long {
        val parts = ip.split('.').map { it.toLong() }
        return (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
    }

    private fun peer(
        ip: String = "1.2.3.4",
        publicPort: Long = 9000,
        tcpPort: Long = 6881,
        ranges: List<Pair<Long, Long>> = listOf(28L to 42L)
    ): ByteArray = Proto().apply {
        bytes(1, ByteArray(16) { it.toByte() })
        varint(2, ipInt(ip))
        varint(4, tcpPort)
        varint(6, publicPort)
        varint(13, 7)
        ranges.forEach { (start, end) ->
            bytes(14, Proto().apply { varint(1, start); varint(2, end) }.toByteArray())
        }
        // 未知字段必须被安静跳过
        varint(99, 5)
        bytes(100, byteArrayOf(1, 2, 3))
    }.toByteArray()

    @Test
    fun parsesQueryPeerResponse() {
        val payload = Proto().apply {
            bytes(1, Proto().apply { varint(1, 2) }.toByteArray()) // common_header
            varint(2, 0)            // result
            varint(4, 12_345)       // fileSize
            varint(5, 3600)         // queryInterval
            bytes(6, peer())
            bytes(7, ByteArray(0))  // relay 节点
            varint(98, 1)           // 未知 varint
        }.toByteArray()

        val response = BaiduP2pProto.parseQueryPeerResponse(payload)
        assertEquals(0, response?.result)
        assertEquals(12_345L, response?.fileSize)
        assertEquals(3600, response?.queryInterval)
        assertEquals(1, response?.relayCount)
        assertEquals(2, response?.peerCount)   // 兼容旧口径：peer + relay
        val node = response?.peers?.single()
        assertEquals("1.2.3.4", node?.ip)
        assertEquals(9000, node?.publicPort)
        assertEquals(6881, node?.tcpPort)
        assertEquals(7L, node?.resourceVersion)
        assertEquals(listOf(BaiduP2pProto.PeerRange(28L, 42L)), node?.ranges)
    }

    @Test
    fun rangeListUses2MiBBlocksAndIsHalfOpen() {
        val node = BaiduP2pProto.parseQueryPeerResponse(
            Proto().apply {
                varint(2, 0)
                varint(4, 200L * 1024 * 1024)
                bytes(6, peer(ranges = listOf(28L to 42L)))
            }.toByteArray()
        )?.peers?.single() ?: error("节点解析失败")

        val block = 2L * 1024 * 1024
        assertTrue(node.covers(28 * block, block))
        assertTrue(node.covers(41 * block, block))
        // 区间是 [28, 42) 块：最后一块的末尾仍然可用，越过 42 块就不在负责范围内
        assertTrue(node.covers(42 * block - 1, 1))
        assertFalse(node.covers(42 * block, 1))
        // 起点早于区间
        assertFalse(node.covers(27 * block, block))
        // 长度非法 / 溢出
        assertFalse(node.covers(-1, block))
        assertFalse(node.covers(28 * block, 0))
        assertFalse(node.covers(28 * block, Long.MAX_VALUE))
    }

    @Test
    fun fallsBackToTcpPortWhenPublicPortMissing() {
        val node = BaiduP2pProto.parseQueryPeerResponse(
            Proto().apply {
                varint(2, 0)
                varint(4, 1024)
                bytes(
                    6,
                    Proto().apply {
                        bytes(1, ByteArray(16))
                        varint(2, ipInt("5.6.7.8"))
                        varint(4, 6881)
                        bytes(14, Proto().apply { varint(1, 0); varint(2, 1) }.toByteArray())
                    }.toByteArray()
                )
            }.toByteArray()
        )?.peers?.single() ?: error("节点解析失败")
        assertEquals(6881, node.publicPort)
    }

    @Test
    fun dropsPeersWithoutUsableRangeOrAddress() {
        val response = BaiduP2pProto.parseQueryPeerResponse(
            Proto().apply {
                varint(2, 0)
                varint(4, 1024)
                // 没有 range_list
                bytes(6, Proto().apply { varint(2, ipInt("1.2.3.4")); varint(6, 9000) }.toByteArray())
                // 没有地址
                bytes(6, peer(ip = "0.0.0.0"))
            }.toByteArray()
        )
        assertEquals(0, response?.peers?.size)
    }

    @Test
    fun rejectsMalformedResponses() {
        // 没有 result 字段
        assertNull(BaiduP2pProto.parseQueryPeerResponse(Proto().apply { varint(4, 1) }.toByteArray()))
        // 声明长度超出剩余字节：必须抛错而不是静默返回半截数据
        val truncated = byteArrayOf(0x32, 0x64)
        assertTrue(runCatching { BaiduP2pProto.parseQueryPeerResponse(truncated) }.isFailure)
    }

    @Test
    fun queryPeerEncodesFgidAsRawBytesAndDeclaresNoUpload() {
        val fgid = "00112233445566778899aabbccddeeff"
        val payload = BaiduP2pProto.queryPeer(
            peerId = ByteArray(16) { 1 },
            fgid = fgid,
            fileSize = 100L,
            uid = "42",
            sequence = 7L,
            logId = 8L
        )
        val fields = parseFields(payload)
        // fgid 必须是 16 字节原始值：发 32 字符 ASCII 时 Seed 会返回空 peer_list
        assertEquals(16, (fields[2]?.first() as ByteArray).size)
        assertFalse(String(payload, Charsets.ISO_8859_1).contains(fgid))
        assertEquals(100L, fields[3]?.first())
        assertEquals(0L, fields[5]?.first()) // resource_capability = 0：只下载、不做种
        assertEquals(1L, fields[9]?.first()) // onecloud_flag
        assertEquals(1L, fields[14]?.first()) // pop_flag
    }

    @Test
    fun tpdataRequestCarriesOnlyDownloadFields() {
        val payload = BaiduP2pProto.tpdataRequest(
            fgid = "0123456789abcdef0123456789abcdef",
            uid = "42",
            offset = 1024L,
            length = 2048L,
            devuid = "DEVUID",
            deviceId = "999",
            sl = 120L,
            fsl = -1L,
            locateDownloadLocalTime = 1_700_000_000L,
            locateDownloadServerTime = 1_700_000_001L,
            userLocalTime = 1_700_000_002L
        )
        val fields = parseFields(payload)
        assertEquals("0123456789abcdef0123456789abcdef", String(fields[1]!!.first() as ByteArray))
        assertEquals("42", String(fields[2]!!.first() as ByteArray))
        assertEquals(1024L, fields[3]?.first())
        assertEquals(2048L, fields[4]?.first())
        assertEquals("DEVUID", String(fields[10]!!.first() as ByteArray))
        assertEquals(BaiduConstants.UA_P2SP, String(fields[11]!!.first() as ByteArray))
        assertEquals(BaiduConstants.P2P_SCENE, String(fields[14]!!.first() as ByteArray))
        assertEquals(1_700_000_000L, fields[16]?.first())
        assertEquals(1_700_000_001L, fields[17]?.first())
    }
}
