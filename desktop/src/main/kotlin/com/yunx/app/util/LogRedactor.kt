package com.yunx.app.util

import java.net.URI

/** Redacts capability-bearing URL paths, queries, fragments and user info. */
object LogRedactor {
    private val absoluteUrl = Regex("""(?:https?|baidu-p2p)://[^\s\"'<>]+""", RegexOption.IGNORE_CASE)
    // 值前可带 Authorization 的认证方案（`Bearer xxx` / `Basic xxx`）：方案与凭证中间有空格，
    // 只匹配第一个词会只打码 `Bearer`、把真正的凭证留在导出日志里，所以方案与凭证一起打码（上游 #331）。
    private val secretAssignment = Regex(
        """(?i)\b(cookie|authorization|access[_-]?token|refresh[_-]?token|captcha[_-]?token|bduss|stoken|__puus|__pus|rmkey|signature|psign|sign[_-]?key|uinfo|sign)\b(\s*[=:]\s*)((?:(?:bearer|basic|token)\s+)?[^\s,;]+)"""
    )

    fun url(value: Any?): String {
        val raw = value?.toString()?.takeIf { it.isNotBlank() } ?: return "<none>"
        // P2P 快照包含身份、密钥与带签名 CDN 地址，不能写入日志。
        if (raw.startsWith("baidu-p2p://", ignoreCase = true)) return "baidu-p2p://<redacted>"
        return runCatching {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase() ?: return@runCatching "<relative-url>"
            val host = uri.host?.lowercase() ?: return@runCatching "<$scheme-url>"
            val defaultPort = (scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80)
            val port = if (uri.port >= 0 && !defaultPort) ":${uri.port}" else ""
            "$scheme://$host$port"
        }.getOrDefault("<invalid-url>")
    }

    fun line(value: String): String {
        val withoutUrls = absoluteUrl.replace(value) { match -> url(match.value) }
        return secretAssignment.replace(withoutUrls) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}<redacted>"
        }
    }
}
