package com.yunx.app.data.download

import com.yunx.app.data.network.BaiduP2pSpec
import com.yunx.app.data.security.CredentialCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 仅允许复制可解析的百度 P2P 快照，普通任务保留原始地址。
 */
class BaiduP2pTaskUrlTest {

    private class FakeCipher(private val failDecrypt: Boolean = false) : CredentialCipher {
        var lastPurpose: String? = null

        override fun encrypt(plaintext: String, purpose: String): String = "yunx:v1:iv:$plaintext"

        override fun decrypt(stored: String, purpose: String): String {
            lastPurpose = purpose
            if (failDecrypt) error("credential key unavailable")
            return stored.removePrefix("yunx:v1:iv:")
        }

        override fun isEncrypted(stored: String): Boolean = stored.startsWith("yunx:v1:")
    }

    private fun specUrl(cdn: List<String> = listOf("https://d.pcs.baidu.com/file/a?x=1")) = BaiduP2pSpec(
        fgid = "0123456789abcdef0123456789abcdef",
        fsId = "1",
        uid = "42",
        path = "/YunX/a.bin",
        fileSize = 1024L,
        encryptKeys = emptyList(),
        cdnUrls = cdn
    ).toUrl()

    /** 模拟 DownloadManager.encodeTaskUrl 的落库形态 */
    private fun storedFrom(plainUrl: String, cipher: FakeCipher): String =
        BaiduP2pSpec.PREFIX + cipher.encrypt(
            plainUrl.removePrefix(BaiduP2pSpec.PREFIX), "download.baiduP2p"
        )

    @Test
    fun normalUrlIsCopiedAsIs() {
        val url = "https://d.pcdd.baidu.com/file/abc"
        assertEquals(url, BaiduP2pTaskUrl.resolve(url, FakeCipher()))
        assertEquals(url, BaiduP2pTaskUrl.copyableTaskUrl(url))
    }

    @Test
    fun encryptedSnapshotIsCopiedAsPlainSnapshot() {
        val plain = specUrl()
        val cipher = FakeCipher()
        val stored = storedFrom(plain, cipher)

        val copied = requireNotNull(BaiduP2pTaskUrl.resolve(stored, cipher))

        // 复制出来的是明文快照（不是密文），并且能再次解码成同一条任务
        assertEquals(plain, copied)
        assertTrue(copied.startsWith(BaiduP2pSpec.PREFIX))
        assertEquals(
            BaiduP2pSpec.decode(plain),
            BaiduP2pSpec.decode(copied)
        )
        // 解密用途串必须与写库时一致，否则 AAD 不匹配会解不开
        assertEquals("download.baiduP2p", cipher.lastPurpose)
    }

    @Test
    fun plainSnapshotPassesThrough() {
        val plain = specUrl()
        assertEquals(plain, BaiduP2pTaskUrl.resolve(plain, FakeCipher()))
    }

    @Test
    fun decryptFailureDoesNotExposeCiphertext() {
        val cipher = FakeCipher(failDecrypt = true)
        assertNull(BaiduP2pTaskUrl.resolve(storedFrom(specUrl(), cipher), cipher))
    }

    @Test
    fun malformedSnapshotsAreNotCopied() {
        val cipher = FakeCipher()
        val invalid = BaiduP2pSpec.PREFIX + "invalid"
        assertNull(BaiduP2pTaskUrl.resolve(invalid, cipher))
        assertNull(BaiduP2pTaskUrl.resolve(storedFrom(invalid, cipher), cipher))
    }

    @Test
    fun blankUrlStaysEmpty() {
        assertEquals("", BaiduP2pTaskUrl.resolve("", FakeCipher()))
        assertEquals(" ", BaiduP2pTaskUrl.resolve(" ", FakeCipher()))
    }
}
