package com.yunx.app.data.network

import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI

/** 解析后的 PikPak 网页登录凭据 */
data class PikPakWebTokens(
    val accessToken: String,
    val refreshToken: String,
    val deviceId: String
)

/**
 * PikPak 网页登录：站点 localStorage 凭据解析 + JCEF Cookie 桥脚本。
 *
 * 与 [XunleiWebCredential] 同一套实现思路：
 * 桌面 JCEF 拿不到 `executeJavaScript` 返回值，因此轮询注入 JS 将 `localStorage` 中的
 * `credentials*` 对象（含 `access_token`/`refresh_token`）与 `deviceid` 打包分片写入
 * `yunx_pp_cred_*` Cookie，再由 Kotlin 从 `CefCookieManager` 读回。
 */
object PikPakWebCredential {

    const val LOGIN_URL = "https://mypikpak.com/drive/login"

    const val CRED_COOKIE_PREFIX = "yunx_pp_cred_"
    const val CRED_COOKIE_COUNT = "yunx_pp_cred_n"

    /** 仅允许从 PikPak 可信 HTTPS 域名读取登录态 */
    fun isTrustedUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return runCatching {
            val uri = URI(url)
            val host = uri.host?.lowercase().orEmpty()
            uri.scheme.equals("https", ignoreCase = true) &&
                (host == "mypikpak.com" || host.endsWith(".mypikpak.com") ||
                    host == "pikpak.io" || host.endsWith(".pikpak.io"))
        }.getOrDefault(false)
    }

    /** 解析桥接脚本输出或用户手动粘贴的内容（支持 JSON 对象、带引号 JSON 字符串、裸 refresh_token） */
    fun parse(raw: String): PikPakWebTokens? {
        val text = raw.trim()
        if (text.isBlank()) return null

        // 形态 1：JSON 对象（桥接输出或 localStorage 的 credentials 值）
        val obj: JSONObject? = runCatching {
            when (val parsed = JSONTokener(text).nextValue()) {
                is JSONObject -> parsed
                is String -> {
                    val inner = parsed.trim()
                    if (inner.startsWith("{")) JSONObject(inner) else null
                }
                else -> null
            }
        }.getOrNull()

        if (obj != null) {
            val at = obj.optString("access_token").ifBlank { obj.optString("accessToken") }.trim()
            val rt = obj.optString("refresh_token").ifBlank { obj.optString("refreshToken") }.trim()
            val rawDev = obj.optString("device_id")
                .ifBlank { obj.optString("deviceid") }
                .ifBlank { obj.optString("deviceId") }
                .trim()
            val dev = if (rawDev.startsWith("wdi10.")) {
                rawDev.removePrefix("wdi10.").take(32)
            } else {
                rawDev
            }
            if (at.isNotBlank() || rt.isNotBlank()) {
                return PikPakWebTokens(accessToken = at, refreshToken = rt, deviceId = dev)
            }
            return null
        }

        // 形态 2：裸 refresh_token（不含空白且长度足够）
        if (text.length >= 20 && text.none { it.isWhitespace() }) {
            return PikPakWebTokens(accessToken = "", refreshToken = text, deviceId = "")
        }
        return null
    }

    /**
     * 注入到 mypikpak.com 页面的 Cookie 桥脚本：
     * 扫描 localStorage 中键名包含 credentials 的 JSON 对象（含 access_token/refresh_token），
     * 附带 deviceid，encodeURIComponent 后按 1800 字节分片写进 yunx_pp_cred_* Cookie。
     */
    val COOKIE_BRIDGE_SCRIPT: String = """
        (function () {
            try {
                var cred = null;
                for (var i = 0; i < localStorage.length; i++) {
                    var k = localStorage.key(i) || '';
                    if (k.toLowerCase().indexOf('credentials') !== -1) {
                        var v = localStorage.getItem(k);
                        if (!v) continue;
                        var parsed = JSON.parse(v);
                        if (parsed && (parsed.access_token || parsed.refresh_token)) {
                            cred = {
                                access_token: parsed.access_token || '',
                                refresh_token: parsed.refresh_token || '',
                                device_id: ''
                            };
                            break;
                        }
                    }
                }
                if (!cred) return;
                var dev = localStorage.getItem('deviceid') || localStorage.getItem('device_id') || '';
                if (!dev) {
                    var m = document.cookie.match(/(?:^|;\s*)deviceid=([^;]+)/);
                    if (m) dev = decodeURIComponent(m[1]);
                }
                cred.device_id = dev || '';
                var enc = encodeURIComponent(JSON.stringify(cred));
                var chunk = 1800;
                var n = Math.ceil(enc.length / chunk);
                var attrs = '; path=/; SameSite=Lax; Secure';
                for (var j = 0; j < n; j++) {
                    document.cookie = '${CRED_COOKIE_PREFIX}' + j + '=' + enc.slice(j * chunk, (j + 1) * chunk) + attrs;
                }
                document.cookie = '${CRED_COOKIE_COUNT}=' + n + attrs;
            } catch (e) {}
        })();
    """.trimIndent()

    /** 「添加账号」时清除网页登录态（localStorage + 桥接 Cookie），避免静默登回旧账号 */
    val CLEAR_SESSION_SCRIPT: String = """
        (function () {
            try {
                var keys = [];
                for (var i = 0; i < localStorage.length; i++) {
                    var k = localStorage.key(i) || '';
                    if (k.toLowerCase().indexOf('credentials') !== -1 || k.toLowerCase().indexOf('captcha') !== -1) {
                        keys.push(k);
                    }
                }
                keys.forEach(function (k) { localStorage.removeItem(k); });
                var past = '; path=/; max-age=0';
                document.cookie = '${CRED_COOKIE_COUNT}=' + past;
                for (var j = 0; j < 16; j++) {
                    document.cookie = '${CRED_COOKIE_PREFIX}' + j + '=' + past;
                }
            } catch (e) {}
        })();
    """.trimIndent()
}
