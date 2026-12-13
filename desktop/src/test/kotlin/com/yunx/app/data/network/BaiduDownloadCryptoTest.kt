package com.yunx.app.data.network

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 百度下载链路里与 Android 无关的纯计算：uinfo 解码、rand/psign、Seed 包头、P2P 分片 AES-CTR。
 *
 * 这些是 PR 新增的核心算法，之前完全没有单测（维护者评审意见）。
 */
class BaiduDownloadCryptoTest {

    private val keyHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    private val ivHex = "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100"

    /** 与 [BaiduDownloadCrypto.decryptP2pSlice] 对称的加密实现（仅测试用）。 */
    private fun encryptSlice(
        plain: ByteArray,
        keyHex: String,
        ivHex: String,
        sliceIndex: Long
    ): ByteArray {
        val key = MessageDigest.getInstance("SHA-256")
            .digest((keyHex + sliceIndex.toString()).toByteArray(Charsets.US_ASCII))
        val iv = MessageDigest.getInstance("SHA-256")
            .digest((ivHex + sliceIndex.toString()).toByteArray(Charsets.US_ASCII))
            .copyOf(16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    // ---------- 编码 ----------

    @Test
    fun hexRoundTrip() {
        val bytes = byteArrayOf(0x00, 0xFF.toByte(), 0x10, 0x7F)
        assertEquals("00ff107f", BaiduDownloadCrypto.hex(bytes))
        assertArrayEquals(bytes, BaiduDownloadCrypto.decodeHex("00ff107f"))
        // 大写输入也接受
        assertArrayEquals(bytes, BaiduDownloadCrypto.decodeHex("00FF107F"))
        assertNull(BaiduDownloadCrypto.decodeHex("abc"))
        assertNull(BaiduDownloadCrypto.decodeHex("zz"))
    }

    @Test
    fun base64UrlRoundTripHasNoPaddingOrPlus() {
        val bytes = ByteArray(37) { (it * 7).toByte() }
        val encoded = BaiduDownloadCrypto.encodeBase64Url(bytes)
        assertFalse(encoded.contains('='))
        assertFalse(encoded.contains('+'))
        assertFalse(encoded.contains('/'))
        assertArrayEquals(bytes, BaiduDownloadCrypto.decodeBase64Url(encoded))
        assertNull(BaiduDownloadCrypto.decodeBase64Url(""))
    }

    @Test
    fun rc4IsSymmetric() {
        val data = "yunx-p2p".toByteArray()
        val key = "123456".toByteArray()
        assertArrayEquals(data, BaiduDownloadCrypto.rc4(BaiduDownloadCrypto.rc4(data, key), key))
        // 空 key 返回空结果（不抛异常）
        assertEquals(0, BaiduDownloadCrypto.rc4(data, ByteArray(0)).size)
    }

    @Test
    fun decodeUinfoRecoversSignKey() {
        val uid = "123456789"
        val sk = ByteArray(16) { (it * 3).toByte() }
        // uinfo = Base64(RC4(sk, uid))：RC4 对称，解码即还原
        val uinfo = Base64.getEncoder()
            .encodeToString(BaiduDownloadCrypto.rc4(sk, uid.toByteArray(Charsets.US_ASCII)))
        assertArrayEquals(sk, BaiduDownloadCrypto.decodeUinfo(uinfo, uid))
        assertNull(BaiduDownloadCrypto.decodeUinfo("", uid))
    }

    // ---------- 签名 ----------

    @Test
    fun makeRandIsDeterministicAndDevuidSensitive() {
        val sk = ByteArray(16) { it.toByte() }
        val first = BaiduDownloadCrypto.makeRand("bduss", "42", sk, 1_700_000_000L, "DEVUID")
        val second = BaiduDownloadCrypto.makeRand("bduss", "42", sk, 1_700_000_000L, "DEVUID")
        assertEquals(first, second)
        assertEquals(40, first.length) // SHA-1 十六进制
        assertNotEquals(first, BaiduDownloadCrypto.makeRand("bduss", "42", sk, 1_700_000_000L, "OTHER"))
        assertNotEquals(first, BaiduDownloadCrypto.makeRand("bduss", "42", sk, 1_700_000_001L, "DEVUID"))
    }

    @Test
    fun makePsignSortsValuesAndAppendsRuntimeKey() {
        val params = linkedMapOf("b" to "2", "a" to "1")
        val inner = BaiduDownloadCrypto.md5Hex("12")
        val expected = BaiduDownloadCrypto.md5Hex(inner + "sk")
        assertEquals(expected, BaiduDownloadCrypto.makePsign(params, "sk"))
        // 顺序无关
        assertEquals(
            BaiduDownloadCrypto.makePsign(params, "sk"),
            BaiduDownloadCrypto.makePsign(linkedMapOf("a" to "1", "b" to "2"), "sk")
        )
        // psign 自身不参与签名
        assertEquals(
            BaiduDownloadCrypto.makePsign(params, "sk"),
            BaiduDownloadCrypto.makePsign(linkedMapOf("a" to "1", "b" to "2", "psign" to "x"), "sk")
        )
        // 密钥不同 → 结果不同
        assertNotEquals(
            BaiduDownloadCrypto.makePsign(params, "sk"),
            BaiduDownloadCrypto.makePsign(params, "sk2")
        )
        // 空密钥必须直接失败，避免有人把「没有密钥」静默当成可用
        assertTrue(runCatching { BaiduDownloadCrypto.makePsign(params, " ") }.isFailure)
    }

    @Test
    fun makeLogIdPacksTimestampAndSequence() {
        assertEquals(1_700_000_000_123L, BaiduDownloadCrypto.makeLogId(1_700_000_000L, 123L))
    }

    // ---------- Seed 包头 ----------

    @Test
    fun seedPacketRoundTripAndCrcGuard() {
        val payload = "hello-seed-payload".toByteArray()
        val packet = BaiduDownloadCrypto.buildSeedPacket(
            payload = payload,
            cmd = BaiduDownloadCrypto.SEED_CMD_REQUEST,
            timestamp = 1_700_000_000L,
            sequence = 0x12345L
        )
        assertArrayEquals(payload, BaiduDownloadCrypto.unpackSeedPacket(packet))
        // 头 CRC 被改 → 整包拒收
        val corrupted = packet.copyOf()
        corrupted[0] = (corrupted[0].toInt() xor 0x01).toByte()
        assertNull(BaiduDownloadCrypto.unpackSeedPacket(corrupted))
        // 长度不足 / 密文长度与头不一致 → 拒收
        assertNull(BaiduDownloadCrypto.unpackSeedPacket(ByteArray(8)))
        assertNull(BaiduDownloadCrypto.unpackSeedPacket(packet.copyOf(packet.size - 1)))
    }

    // ---------- P2P 分片解密 ----------

    @Test
    fun decryptsEachSliceIndependently() {
        val sliceSize = 8192
        val plain = ByteArray(sliceSize * 2) { (it % 251).toByte() }
        val cipherText = encryptSlice(plain.copyOfRange(0, sliceSize), keyHex, ivHex, 0) +
            encryptSlice(plain.copyOfRange(sliceSize, sliceSize * 2), keyHex, ivHex, 1)

        assertArrayEquals(
            plain,
            BaiduDownloadCrypto.decryptP2pRange(cipherText, keyHex, ivHex, 0, sliceSize)
        )
        // 从第 2 片起点单独解密也必须正确：sliceIndex 是分片号而不是字节偏移
        assertArrayEquals(
            plain.copyOfRange(sliceSize, sliceSize * 2),
            BaiduDownloadCrypto.decryptP2pRange(
                cipherText.copyOfRange(sliceSize, sliceSize * 2),
                keyHex,
                ivHex,
                sliceSize.toLong(),
                sliceSize
            )
        )
        // 用错分片号会把内容解坏（必须能测出来，否则 offset 错位会静默写入坏数据）
        val wrong = BaiduDownloadCrypto.decryptP2pSlice(
            encryptSlice(plain.copyOfRange(0, sliceSize), keyHex, ivHex, 0),
            keyHex,
            ivHex,
            1L
        )
        assertFalse(wrong.contentEquals(plain.copyOfRange(0, sliceSize)))
    }

    @Test
    fun rejectsMisalignedOrNegativeStart() {
        assertTrue(
            runCatching { BaiduDownloadCrypto.decryptP2pRange(ByteArray(16), keyHex, ivHex, 100L) }
                .isFailure
        )
        assertTrue(
            runCatching { BaiduDownloadCrypto.decryptP2pRange(ByteArray(16), keyHex, ivHex, -1L) }
                .isFailure
        )
        assertTrue(
            runCatching { BaiduDownloadCrypto.decryptP2pSlice(ByteArray(16), keyHex, ivHex, -1L) }
                .isFailure
        )
    }

    @Test
    fun emptyCipherTextStaysEmpty() {
        assertEquals(0, BaiduDownloadCrypto.decryptP2pRange(ByteArray(0), keyHex, ivHex, 0).size)
    }
}
