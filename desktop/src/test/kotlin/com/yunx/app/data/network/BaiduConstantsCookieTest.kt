package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 登录态判定的两个口径（维护者评审：不能再强制 BDUSS+STOKEN，否则老用户会被静默登出）。
 */
class BaiduConstantsCookieTest {

    @Test
    fun hasLoginCookieAcceptsBdussOnly() {
        assertTrue(BaiduConstants.hasLoginCookie("BDUSS=abc"))
        assertTrue(BaiduConstants.hasLoginCookie("STOKEN=s; BDUSS=abc"))
        assertTrue(BaiduConstants.hasLoginCookie("Cookie: BDUSS=abc; STOKEN=s"))
        assertFalse(BaiduConstants.hasLoginCookie("STOKEN=s"))
        assertFalse(BaiduConstants.hasLoginCookie("BDUSS="))
        assertFalse(BaiduConstants.hasLoginCookie("BDUSS=undefined"))
        assertFalse(BaiduConstants.hasLoginCookie(""))
        assertFalse(BaiduConstants.hasLoginCookie(null))
    }

    @Test
    fun savingLoginRequiresBothFieldsEvenWhenExistingAccountIsReadable() {
        val legacy = "BDUSS=abc"
        assertTrue(BaiduConstants.hasLoginCookie(legacy))
        assertFalse(BaiduConstants.isValidCookie(legacy))
        assertFalse(BaiduConstants.isValidCookie("$legacy; STOKEN="))
        assertFalse(BaiduConstants.isValidCookie("$legacy; STOKEN=undefined"))
        assertFalse(BaiduConstants.isValidCookie("$legacy; OTHER_STOKEN=s"))
        assertFalse(BaiduConstants.isValidCookie("STOKEN=s"))
        assertTrue(BaiduConstants.isValidCookie("$legacy; STOKEN=s"))
    }

    @Test
    fun completeLoginNeedsBothBdussAndStoken() {
        assertTrue(BaiduConstants.isCompleteLoginCookie("BDUSS=abc; STOKEN=s"))
        assertFalse(BaiduConstants.isCompleteLoginCookie("BDUSS=abc"))
        assertFalse(BaiduConstants.isCompleteLoginCookie("STOKEN=s"))
        assertFalse(BaiduConstants.isCompleteLoginCookie(null))
    }

    @Test
    fun sanitizeDropsJunkAndSortsByName() {
        assertEquals(
            "BDUSS=abc; STOKEN=s",
            BaiduConstants.sanitizeCookie("Cookie: STOKEN=s; BDUSS=abc; junk; X=undefined; Y=null")
        )
        // 同名 Cookie 只保留第一次出现的值（调用方按 Pan 域优先拼接）
        assertEquals("BDUSS=first", BaiduConstants.sanitizeCookie("BDUSS=first; BDUSS=second"))
        // 控制字符整项丢弃，避免网页内容被塞进请求头
        assertEquals("BDUSS=abc", BaiduConstants.sanitizeCookie("BDUSS=abc; BAD=a\u0000b"))
    }
}
