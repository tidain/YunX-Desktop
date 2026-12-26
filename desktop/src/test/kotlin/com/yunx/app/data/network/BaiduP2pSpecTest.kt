package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2P 任务快照的编码/解码（写入 download_task.url，进程重启后要能原样恢复）。
 */
class BaiduP2pSpecTest {

    private fun sampleSpec() = BaiduP2pSpec(
        fgid = "0123456789abcdef0123456789abcdef",
        fsId = "123456",
        uid = "42",
        path = "/YunX临时转存/带 空格+加号(1).mp4",
        fileSize = 123_456_789L,
        encryptKeys = listOf(
            BaiduEncryptKey(
                algorithmBit = 256,
                algorithmIv = "iv|with=dirty chars",
                algorithmMode = "CTR",
                key = "k".repeat(64),
                padding = "NoPadding",
                sliceSize = 8192,
                version = 2L
            ),
            BaiduEncryptKey(
                algorithmBit = 256,
                algorithmIv = "another=iv",
                algorithmMode = "CTR",
                key = "m".repeat(64),
                padding = "NoPadding",
                sliceSize = 8192,
                version = 3L
            )
        ),
        sl = 120L,
        fsl = -1L,
        localTime = 1_700_000_000L,
        serverTime = 1_700_000_001L,
        devuid = "DEVUID",
        deviceId = "999",
        cdnUrls = listOf(
            "https://d.pcs.baidu.com/file/a?x=1&y=2",
            "https://d.pcs.baidu.com/file/b"
        )
    )

    @Test
    fun roundTripsAllFields() {
        val spec = sampleSpec()
        val url = spec.toUrl()
        assertTrue(BaiduP2pSpec.isP2p(url))
        assertTrue(url.startsWith(BaiduP2pSpec.PREFIX))
        assertEquals(spec, BaiduP2pSpec.decode(url))
    }

    @Test
    fun roundTripsMinimalSpec() {
        val spec = sampleSpec().copy(
            encryptKeys = emptyList(),
            cdnUrls = emptyList(),
            devuid = "",
            deviceId = "",
            sl = 120L,
            fsl = -1L,
            localTime = 0L,
            serverTime = 0L
        )
        assertEquals(spec, BaiduP2pSpec.decode(spec.toUrl()))
    }

    @Test
    fun rejectsForeignOrBrokenUrls() {
        assertFalse(BaiduP2pSpec.isP2p("https://pan.baidu.com/s/1abc"))
        assertNull(BaiduP2pSpec.decode("https://pan.baidu.com/s/1abc"))
        // 非 Base64 载荷
        assertNull(BaiduP2pSpec.decode(BaiduP2pSpec.PREFIX + "!!!not-base64!!!"))
        assertNull(BaiduP2pSpec.decode(BaiduP2pSpec.PREFIX))
    }

    @Test
    fun rejectsPayloadsMissingRequiredFields() {
        fun encode(text: String): String =
            BaiduP2pSpec.PREFIX + BaiduDownloadCrypto.encodeBase64Url(text.toByteArray())

        // 少 size
        assertNull(
            BaiduP2pSpec.decode(encode("v=2\nfgid=aa\nuid=1\npath=%2Fa\n"))
        )
        // size 非法
        assertNull(
            BaiduP2pSpec.decode(encode("v=2\nfgid=aa\nuid=1\npath=%2Fa\nsize=0\n"))
        )
        // 少 fgid
        assertNull(
            BaiduP2pSpec.decode(encode("v=2\nuid=1\npath=%2Fa\nsize=10\n"))
        )
    }

    @Test
    fun ignoresBrokenKeyLinesWithoutLosingTheTask() {
        fun encode(text: String): String =
            BaiduP2pSpec.PREFIX + BaiduDownloadCrypto.encodeBase64Url(text.toByteArray())

        val spec = BaiduP2pSpec.decode(
            encode(
                "v=2\nfgid=aa\nuid=1\npath=%2Fa\nsize=10\n" +
                    "key=only|three\n" +                       // 字段数不对 → 丢弃该 key
                    "key=256|iv|CTR|k|NoPadding|8192|1\n"      // 合法 key 保留
            )
        )
        assertEquals(1, spec?.encryptKeys?.size)
        assertEquals(1L, spec?.encryptKeys?.single()?.version)
    }
}
