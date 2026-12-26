package com.yunx.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LogRedactorTest {
    @Test
    fun removesPathQueryFragmentAndUserInfo() {
        val redacted = LogRedactor.url("https://user:pass@cdn.example:8443/private/a?sign=secret#token")
        assertEquals("https://cdn.example:8443", redacted)
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("private"))
        assertFalse(redacted.contains("user"))
    }

    @Test
    fun handlesInvalidAndRelativeValues() {
        assertEquals("<relative-url>", LogRedactor.url("segment.ts?token=secret"))
        assertEquals("<none>", LogRedactor.url(null))
    }

    @Test
    fun redactsUrlsAndKnownSecretAssignmentsFromExportedLines() {
        val line = LogRedactor.line(
            "download https://cdn.example/private.bin?sign=url-secret Cookie=session-secret access_token=jwt-secret"
        )
        assertFalse(line.contains("url-secret"))
        assertFalse(line.contains("session-secret"))
        assertFalse(line.contains("jwt-secret"))
        assertEquals("download https://cdn.example Cookie=<redacted> access_token=<redacted>", line)
    }

    @Test
    fun redactsCredentialAfterAuthorizationScheme() {
        // Authorization 头的值是「scheme + 空格 + 凭证」：只打码 scheme 会把真正的凭证留在导出日志里（上游 #331）
        val bearer = LogRedactor.line("request Authorization: Bearer jwt-secret code=200")
        assertFalse(bearer.contains("jwt-secret"))
        assertEquals("request Authorization: <redacted> code=200", bearer)

        val basic = LogRedactor.line("authorization=Basic dXNlcjpwYXNz")
        assertFalse(basic.contains("dXNlcjpwYXNz"))
        assertEquals("authorization=<redacted>", basic)
    }
}
