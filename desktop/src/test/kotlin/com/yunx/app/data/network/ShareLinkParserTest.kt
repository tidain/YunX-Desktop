package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLinkParserTest {

    @Test
    fun parsesAllSupportedPlatforms() {
        val cases = listOf(
            "https://pan.quark.cn/s/Abc123?pwd=a1B2" to (SharePlatform.QUARK to "Abc123"),
            "https://drive.uc.cn/s/Abc123" to (SharePlatform.UC to "Abc123"),
            "https://pan.xunlei.com/s/Abc_123-xy" to (SharePlatform.XUNLEI to "Abc_123-xy"),
            "https://pan.baidu.com/s/1Abc_123-xy?pwd=9xYz" to (SharePlatform.BAIDU to "Abc_123-xy"),
            "https://yun.139.com/shareweb/#/w/i/Abc_123" to (SharePlatform.C139 to "Abc_123"),
            "https://www.123pan.com/s/2785Vv-T4Ded" to (SharePlatform.PAN123 to "2785Vv-T4Ded")
        )

        cases.forEach { (text, expected) ->
            val parsed = ShareLinkParser.parse(text)!!
            assertEquals(expected.first, parsed.platform)
            assertEquals(expected.second, parsed.shareId)
        }
    }

    @Test
    fun explicitTextPasswordIsExtracted() {
        val parsed = ShareLinkParser.parse("链接 https://drive.uc.cn/s/Abc123 提取码：a1B2")!!
        assertEquals("a1B2", parsed.pwd)
    }

    @Test
    fun rejectsUnrelatedUrl() {
        assertNull(ShareLinkParser.parse("https://example.com/s/Abc123"))
    }

    @Test
    fun parsesLanznHostFamily() {
        // 新域名族 lanzn（上游 #197/#228）：https://<用户子域>.lanzn.com/<shareId>
        val file = ShareLinkParser.parse("https://wow2333.lanzn.com/iXnuF4c8sqmb")!!
        assertEquals(SharePlatform.LANZOU, file.platform)
        assertEquals("iXnuF4c8sqmb", file.shareId)

        val folder = ShareLinkParser.parse("https://aaa.lanzn.com/b0abcd?pwd=1234")!!
        assertEquals(SharePlatform.LANZOU, folder.platform)
        assertEquals("b0abcd", folder.shareId)
        assertEquals("1234", folder.pwd)

        // 域名族改动必须与 LanzouConstants 同步
        assertTrue(LanzouConstants.isLanzouHost("wow2333.lanzn.com"))
        assertTrue(LanzouConstants.isLanzouHost("lanzn.com"))
        assertTrue(LanzouConstants.isLanzouHost("wwx.lanzoui.com"))
        assertFalse(LanzouConstants.isLanzouHost("www.ilanzou.com"))
    }

    @Test
    fun parsesAlipanAndAliyundriveLinksAndPasswords() {
        val newDomain = ShareLinkParser.parse("https://www.alipan.com/s/Abc123Def45")!!
        assertEquals(SharePlatform.ALIPAN, newDomain.platform)
        assertEquals("Abc123Def45", newDomain.shareId)
        assertNull(newDomain.pwd)

        val legacyDomain = ShareLinkParser.parse("https://www.aliyundrive.com/s/XyZ_987-01?pwd=a1B2")!!
        assertEquals(SharePlatform.ALIPAN, legacyDomain.platform)
        assertEquals("XyZ_987-01", legacyDomain.shareId)
        assertEquals("a1B2", legacyDomain.pwd)

        val bareWithQuery = ShareLinkParser.parse("https://alipan.com/s/Bare001?share_pwd=9xYz")!!
        assertEquals(SharePlatform.ALIPAN, bareWithQuery.platform)
        assertEquals("Bare001", bareWithQuery.shareId)
        assertEquals("9xYz", bareWithQuery.pwd)

        val textWithSpacePwd = ShareLinkParser.parse("「资源」 https://www.alipan.com/s/TxtShare99 提取码 ab12 点击保存")!!
        assertEquals(SharePlatform.ALIPAN, textWithSpacePwd.platform)
        assertEquals("TxtShare99", textWithSpacePwd.shareId)
        assertEquals("ab12", textWithSpacePwd.pwd)

        val folderLink = "https://www.alipan.com/s/FoldShare1/folder/64a957744876479ab17941b29d1289c6ebdd71ef。 提取码：5678"
        val parsedFolder = ShareLinkParser.parse(folderLink)!!
        assertEquals(SharePlatform.ALIPAN, parsedFolder.platform)
        assertEquals("FoldShare1", parsedFolder.shareId)
        assertEquals("5678", parsedFolder.pwd)
        assertEquals("64a957744876479ab17941b29d1289c6ebdd71ef", AlipanConstants.extractFolderId(folderLink))
        assertNull(AlipanConstants.extractFolderId("https://www.alipan.com/s/Abc123Def45"))

        // 非法或仿冒域名不得误识别为阿里云盘
        assertNull(ShareLinkParser.parse("https://evilalipan.com/s/Abc123"))
        assertNull(ShareLinkParser.parse("https://www.alipan.com/drive/files"))
        assertNull(ShareLinkParser.parse("https://www.alipan.com/s/"))
    }
}
