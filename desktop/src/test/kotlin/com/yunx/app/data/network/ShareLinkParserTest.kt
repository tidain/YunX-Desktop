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
}
