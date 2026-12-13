package com.yunx.app.data.download

import com.yunx.app.data.network.BaiduConstants
import com.yunx.app.data.network.BaiduP2pSpec
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载器的安全边界与分片摘要（维护者评审的必改项 / 端到端校验建议）。
 */
class BaiduP2pDownloaderSecurityTest {

    private fun spec(fileSize: Long) = BaiduP2pSpec(
        fgid = "0123456789abcdef0123456789abcdef",
        fsId = "1",
        uid = "42",
        path = "/a.bin",
        fileSize = fileSize,
        encryptKeys = emptyList()
    )

    @Test
    fun rejectsPlaintextSeedEndpointBeforeAnyNetwork() = runBlocking {
        // 明文 http 会把 fgid/uid/devuid 暴露给中间人：必须在发请求前就失败
        val downloader = BaiduP2pDownloader(seedEndpoint = "http://nj.t.bcsp2p.baidu.com/seed")
        val error = runCatching { downloader.prepare(spec(1024), "BDUSS=x") }.exceptionOrNull()
        assertTrue("应抛出 IOException，实际：$error", error is IOException)
        assertTrue(error?.message?.contains("https") == true)
    }

    @Test
    fun rejectsNonBaiduControlEndpoint() = runBlocking {
        val downloader = BaiduP2pDownloader(seedEndpoint = "https://evil.example.com/seed")
        val error = runCatching { downloader.prepare(spec(1024), "BDUSS=x") }.exceptionOrNull()
        assertTrue("应抛出 IOException，实际：$error", error is IOException)
    }

    @Test
    fun rejectsBlankCookie() = runBlocking {
        val downloader = BaiduP2pDownloader(seedEndpoint = BaiduConstants.P2P_SEED_URL)
        val error = runCatching { downloader.prepare(spec(1024), "  ") }.exceptionOrNull()
        assertTrue("应抛出 IOException，实际：$error", error is IOException)
    }

    @Test
    fun completePartReturnsWholePartDigestWithoutNetwork() = runBlocking {
        val dir = Files.createTempDirectory("p2pd").toFile()
        try {
            val range = BaiduConstants.P2P_RANGE_SIZE.toLong()
            val part = File(dir, "part_0")
            val content = ByteArray(range.toInt()) { 7 }
            part.writeBytes(content)

            val session = BaiduP2pSession(peers = emptyList(), cookie = "BDUSS=x")
            val downloader = BaiduP2pDownloader(seedEndpoint = BaiduConstants.P2P_SEED_URL)
            // 分片已经完整：直接返回整片摘要，不发任何网络请求
            val digest = downloader.downloadRange(spec(range), session, 0L, range - 1, part) {}

            val expected = MessageDigest.getInstance("SHA-256").digest(content)
                .joinToString("") { "%02x".format(it) }
            assertEquals(expected, digest)
            // 摘要必须能发现内容变化（合并阶段靠它拒绝损坏文件）
            part.writeBytes(ByteArray(range.toInt()) { 8 })
            val changed = downloader.downloadRange(spec(range), session, 0L, range - 1, part) {}
            assertTrue(changed != digest)
        } finally {
            dir.deleteRecursively()
        }
    }
}
