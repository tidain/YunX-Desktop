package com.yunx.app.data.network

import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.QuotaInfo
import com.yunx.app.data.network.model.ShareExpire
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareInfo
import com.yunx.app.data.network.model.ShareSession
import com.yunx.app.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** PikPak OAuth2 令牌响应 */
data class PikPakTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Long,
    val userId: String = ""
)

/** PikPak 账号信息 */
data class PikPakAccountInfo(
    val userId: String,
    val nickname: String,
    val email: String = ""
)

/** PikPak 分享转存结果 */
data class PikPakRestoreResult(
    val taskId: String,
    /** PikPak 实际转存落地的目录 ID（响应里的 file_id，通常为「来自共享」） */
    val targetFolderId: String
)

/** PikPak 分享解析结果 */
data class PikPakSharePage(
    val title: String,
    val files: List<ShareFile>,
    val passCodeToken: String,
    val nextPageToken: String = ""
)

/** PikPak 个人盘分页结果 */
data class PikPakFilePage(
    val files: List<ShareFile>,
    val nextPageToken: String
)

/** PikPak API 异常（携带服务端错误码，便于识别 captcha / token 过期） */
class PikPakApiException(
    val code: String,
    message: String,
    val verificationUrl: String = ""
) : RuntimeException(message)

/**
 * PikPak 云盘 API 封装（OkHttp，复用全局 [HttpClients.apiClient] 以自动生效 HTTP 代理）。
 *
 * 与迅雷云盘底层 Drive API 同源：
 * - 登录：captcha/init → /v1/auth/signin（或 refresh_token / JCEF 网页登录）→ /v1/user/me
 * - 个人盘：/drive/v1/about、/drive/v1/files、/drive/v1/files/{id}
 * - 分享：/drive/v1/share、/drive/v1/share/detail、/drive/v1/share/restore、/drive/v1/tasks/{id}
 */
class PikPakApi(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() }
) {
    private val client get() = clientProvider()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /** 按 deviceId + action 缓存 captcha token */
    private val captchaCache = ConcurrentHashMap<String, PanCaptcha>()

    /** 401/unauthenticated 时自动刷新并落库（由仓库注入） */
    var refreshTokenProvider: suspend (deviceId: String) -> PikPakTokens? = { null }

    /** 同步读取当前设备 ID（部分调用方未传时兜底） */
    var deviceIdProvider: () -> String? = { null }

    @Volatile
    private var currentAccessToken: String = ""

    // ---------- 验证码盾 ----------

    /** 初始化验证码盾，返回 captcha_token；若服务端下发 url（需人工验证）则抛出 [PikPakApiException] */
    suspend fun initCaptcha(
        deviceId: String,
        action: String,
        username: String = "",
        userId: String = "",
        forceRefresh: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        val dev = resolveDeviceId(deviceId)
        val cacheKey = "$dev|$action"
        if (!forceRefresh) {
            captchaCache[cacheKey]?.takeIf { it.isValid() }?.let { return@withContext it.token }
        }
        val ts = System.currentTimeMillis().toString()
        val meta = JSONObject()
            .put("client_version", PikPakConstants.CLIENT_VERSION)
            .put("package_name", PikPakConstants.PACKAGE_NAME)
            .put("user_id", userId)
            .put("timestamp", ts)
            .put("captcha_sign", PikPakConstants.buildCaptchaSign(dev, ts))
        if (username.isNotBlank()) {
            if (username.contains("@")) meta.put("email", username) else meta.put("username", username)
        }
        val body = JSONObject()
            .put("action", action)
            .put("captcha_token", "")
            .put("client_id", PikPakConstants.CLIENT_ID)
            .put("device_id", dev)
            .put("meta", meta)
            .toString()

        val req = Request.Builder()
            .url(PikPakConstants.CAPTCHA_INIT_URL)
            .header("User-Agent", PikPakConstants.WEB_UA)
            .header("Content-Type", "application/json")
            .header("X-Client-Id", PikPakConstants.CLIENT_ID)
            .header("X-Device-Id", dev)
            .post(body.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = if (raw.startsWith("{")) JSONObject(raw) else JSONObject()
                val url = json.optString("url")
                if (url.isNotBlank() && json.optString("captcha_token").isBlank()) {
                    throw PikPakApiException(
                        "captcha_required",
                        "PikPak 要求人机验证，请改用「Refresh Token 导入」或「网页登录」",
                        url
                    )
                }
                val token = json.optString("captcha_token")
                val expiresIn = json.optLong("expires_in", 300L)
                if (token.isNotBlank()) {
                    captchaCache[cacheKey] = PanCaptcha(
                        token = token,
                        expiresAtMs = System.currentTimeMillis() + (expiresIn - 30L).coerceAtLeast(30L) * 1000L
                    )
                    token
                } else {
                    Log.w(TAG, "initCaptcha failed (${resp.code}) devLen=${deviceId.length} action=$action: $raw")
                    null
                }
            }
        }.onFailure { if (it is PikPakApiException) throw it }.getOrNull()
    }

    // ---------- 认证 ----------

    /** 邮箱/用户名 + 密码登录 */
    suspend fun signIn(
        username: String,
        password: String,
        deviceId: String
    ): PikPakTokens = withContext(Dispatchers.IO) {
        val captcha = initCaptcha(deviceId, "POST:/v1/auth/signin", username = username.trim())
        val body = JSONObject()
            .put("client_id", PikPakConstants.CLIENT_ID)
            .put("username", username.trim())
            .put("password", password)
            .apply { if (!captcha.isNullOrBlank()) put("captcha_token", captcha) }
            .toString()

        val req = Request.Builder()
            .url(PikPakConstants.SIGNIN_URL)
            .header("User-Agent", PikPakConstants.WEB_UA)
            .header("Content-Type", "application/json")
            .header("X-Client-Id", PikPakConstants.CLIENT_ID)
            .header("X-Device-Id", deviceId)
            .apply { if (!captcha.isNullOrBlank()) header("X-Captcha-Token", captcha) }
            .post(body.toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val json = if (raw.startsWith("{")) JSONObject(raw) else JSONObject()
            if (!resp.isSuccessful || json.optString("access_token").isBlank()) {
                val err = json.optString("error").ifBlank { "http_${resp.code}" }
                val desc = json.optString("error_description")
                    .ifBlank { json.optString("message") }
                    .ifBlank { "登录失败（HTTP ${resp.code}）" }
                throw PikPakApiException(err, desc)
            }
            PikPakTokens(
                accessToken = json.optString("access_token"),
                refreshToken = json.optString("refresh_token"),
                expiresIn = json.optLong("expires_in", 7200L),
                userId = json.optString("sub")
            ).also { currentAccessToken = it.accessToken }
        }
    }

    /** 使用 refresh_token 换取新的 access_token */
    suspend fun refreshToken(
        refreshToken: String,
        deviceId: String
    ): PikPakTokens? = withContext(Dispatchers.IO) {
        if (refreshToken.isBlank()) return@withContext null
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("client_id", PikPakConstants.CLIENT_ID)
            .put("refresh_token", refreshToken.trim())
            .toString()

        val req = Request.Builder()
            .url(PikPakConstants.TOKEN_URL)
            .header("User-Agent", PikPakConstants.WEB_UA)
            .header("Content-Type", "application/json")
            .header("X-Client-Id", PikPakConstants.CLIENT_ID)
            .header("X-Device-Id", deviceId)
            .post(body.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful || !raw.startsWith("{")) return@use null
                val json = JSONObject(raw)
                val at = json.optString("access_token")
                if (at.isBlank()) return@use null
                PikPakTokens(
                    accessToken = at,
                    refreshToken = json.optString("refresh_token").ifBlank { refreshToken },
                    expiresIn = json.optLong("expires_in", 7200L),
                    userId = json.optString("sub")
                ).also { currentAccessToken = it.accessToken }
            }
        }.getOrNull()
    }

    /** 拉取当前登录用户信息 */
    suspend fun fetchAccountInfo(
        accessToken: String,
        deviceId: String
    ): PikPakAccountInfo? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(PikPakConstants.USER_ME_URL)
            .header("User-Agent", PikPakConstants.WEB_UA)
            .header("Authorization", "Bearer $accessToken")
            .header("X-Client-Id", PikPakConstants.CLIENT_ID)
            .header("X-Device-Id", deviceId)
            .get()
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                PikPakAccountInfo(
                    userId = json.optString("sub"),
                    nickname = json.optString("name").ifBlank { json.optString("email") },
                    email = json.optString("email")
                )
            }
        }.getOrNull()
    }

    // ---------- 配额 ----------

    suspend fun getQuota(
        accessToken: String,
        deviceId: String
    ): QuotaInfo? = runCatching {
        val json = driveRequest(
            method = "GET",
            url = PikPakConstants.ABOUT_URL,
            accessToken = accessToken,
            deviceId = deviceId,
            action = "GET:/drive/v1/about"
        )
        val q = json.optJSONObject("quota") ?: return@runCatching null
        QuotaInfo(
            used = q.optString("usage").toLongOrNull() ?: q.optLong("usage", 0L),
            total = q.optString("limit").toLongOrNull() ?: q.optLong("limit", 0L),
            usedInTrash = q.optString("usage_in_trash").toLongOrNull() ?: q.optLong("usage_in_trash", 0L)
        )
    }.getOrNull()

    // ---------- 个人盘 ----------

    suspend fun listFiles(
        accessToken: String,
        deviceId: String,
        parentId: String = "",
        pageToken: String = "",
        limit: Int = 100
    ): PikPakFilePage {
        val url = PikPakConstants.FILES_URL.toHttpUrl().newBuilder()
            .addQueryParameter("parent_id", parentId)
            .addQueryParameter("thumbnail_size", "SIZE_MEDIUM")
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("with_audit", "true")
            .addQueryParameter("filters", """{"trashed":{"eq":false},"phase":{"eq":"PHASE_TYPE_COMPLETE"}}""")
            .apply { if (pageToken.isNotBlank()) addQueryParameter("page_token", pageToken) }
            .build()
            .toString()

        val json = driveRequest("GET", url, accessToken, deviceId, "GET:/drive/v1/files")
        val arr = json.optJSONArray("files") ?: JSONArray()
        return PikPakFilePage(
            files = parseFileArray(arr),
            nextPageToken = json.optString("next_page_token")
        )
    }

    /** 创建目录，返回新建目录 ID */
    suspend fun createDir(
        accessToken: String,
        deviceId: String,
        parentId: String,
        name: String
    ): String {
        val body = JSONObject()
            .put("kind", "drive#folder")
            .put("name", name)
            .put("parent_id", parentId)
            .toString()
        val json = driveRequest(
            method = "POST",
            url = PikPakConstants.FILES_URL,
            accessToken = accessToken,
            deviceId = deviceId,
            action = "POST:/drive/v1/files",
            body = body
        )
        return json.optJSONObject("file")?.optString("id").orEmpty()
            .ifBlank { json.optString("id") }
            .ifBlank { throw IllegalStateException("PikPak 创建目录失败：未返回目录 ID") }
    }

    /** 删除文件/目录（默认移入回收站，avoid permanent data loss） */
    suspend fun deleteFiles(
        accessToken: String,
        deviceId: String,
        ids: List<String>,
        permanent: Boolean = false
    ) {
        if (ids.isEmpty()) return
        val body = JSONObject().put("ids", JSONArray(ids)).toString()
        val url = if (permanent) PikPakConstants.BATCH_DELETE_URL else PikPakConstants.BATCH_TRASH_URL
        val action = if (permanent) "POST:/drive/v1/files:batchDelete" else "POST:/drive/v1/files:batchTrash"
        driveRequest("POST", url, accessToken, deviceId, action, body)
    }

    /** 获取个人盘文件下载直链 */
    suspend fun getDownloadLink(
        accessToken: String,
        deviceId: String,
        fileId: String,
        fallbackName: String = ""
    ): DownloadLink {
        val url = "${PikPakConstants.FILES_URL}/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("usage", "FETCH")
            .build()
            .toString()
        val json = driveRequest("GET", url, accessToken, deviceId, "GET:/drive/v1/files/$fileId")
        val dlUrl = extractDownloadUrl(json)
            .ifBlank { throw IllegalStateException("PikPak 未返回有效下载直链，请检查账号权限或网络代理") }
        val name = json.optString("name").ifBlank { fallbackName }
        val size = json.optString("size").toLongOrNull() ?: json.optLong("size", 0L)
        return DownloadLink(fid = fileId, filename = name, downloadUrl = dlUrl, size = size)
    }

    /** 新建分享链接 */
    suspend fun createShare(
        accessToken: String,
        deviceId: String,
        fileIds: List<String>,
        expirationDays: Int = -1,
        passCode: String = ""
    ): ShareInfo {
        val body = JSONObject()
            .put("file_ids", JSONArray(fileIds))
            .put("share_to", "copy")
            .put("params", JSONObject().apply {
                put("expiration_days", expirationDays.toString())
                if (passCode.isNotBlank()) put("pass_code", passCode)
            })
            .toString()
        val json = driveRequest(
            method = "POST",
            url = PikPakConstants.SHARE_URL,
            accessToken = accessToken,
            deviceId = deviceId,
            action = "POST:/drive/v1/share",
            body = body
        )
        return ShareInfo(
            shareUrl = json.optString("share_url"),
            passcode = json.optString("pass_code"),
            pwdId = json.optString("share_id"),
            title = json.optString("share_title"),
            expiredType = ShareExpire.FOREVER
        )
    }

    // ---------- 分享解析 / 转存 ----------

    suspend fun getShare(
        shareId: String,
        passCode: String = "",
        accessToken: String = "",
        deviceId: String = "",
        pageToken: String = ""
    ): PikPakSharePage {
        val dev = resolveDeviceId(deviceId)
        val url = PikPakConstants.SHARE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("share_id", shareId)
            .addQueryParameter("pass_code", passCode)
            .addQueryParameter("limit", "100")
            .addQueryParameter("thumbnail_size", "SIZE_MEDIUM")
            .apply { if (pageToken.isNotBlank()) addQueryParameter("page_token", pageToken) }
            .build()
            .toString()
        val json = driveRequest("GET", url, accessToken, dev, "GET:/drive/v1/share")
        val arr = json.optJSONArray("files") ?: JSONArray()
        val title = json.optString("title").ifBlank {
            if (arr.length() > 0) arr.optJSONObject(0)?.optString("name").orEmpty() else "PikPak 分享"
        }
        return PikPakSharePage(
            title = title,
            files = parseFileArray(arr),
            passCodeToken = json.optString("pass_code_token"),
            nextPageToken = json.optString("next_page_token")
        )
    }

    suspend fun getShareDetail(
        shareId: String,
        parentId: String,
        passCodeToken: String,
        accessToken: String = "",
        deviceId: String = "",
        pageToken: String = ""
    ): PikPakSharePage {
        val dev = resolveDeviceId(deviceId)
        val url = PikPakConstants.SHARE_DETAIL_URL.toHttpUrl().newBuilder()
            .addQueryParameter("share_id", shareId)
            .addQueryParameter("parent_id", parentId)
            .addQueryParameter("pass_code_token", passCodeToken)
            .addQueryParameter("limit", "100")
            .addQueryParameter("thumbnail_size", "SIZE_MEDIUM")
            .apply { if (pageToken.isNotBlank()) addQueryParameter("page_token", pageToken) }
            .build()
            .toString()
        val json = driveRequest("GET", url, accessToken, dev, "GET:/drive/v1/share/detail")
        val arr = json.optJSONArray("files") ?: JSONArray()
        return PikPakSharePage(
            title = "",
            files = parseFileArray(arr),
            passCodeToken = passCodeToken,
            nextPageToken = json.optString("next_page_token")
        )
    }

    /** 转存分享文件到个人盘，返回任务 ID 与实际落地目录 ID（响应里的 file_id） */
    suspend fun restoreShare(
        accessToken: String,
        deviceId: String,
        shareId: String,
        passCodeToken: String,
        fileIds: List<String>,
        parentId: String
    ): PikPakRestoreResult {
        val body = JSONObject()
            .put("share_id", shareId)
            .put("pass_code_token", passCodeToken)
            .put("file_ids", JSONArray(fileIds))
            .put("parent_id", parentId)
            .toString()
        val json = driveRequest(
            method = "POST",
            url = PikPakConstants.SHARE_RESTORE_URL,
            accessToken = accessToken,
            deviceId = deviceId,
            action = "POST:/drive/v1/share/restore",
            body = body
        )
        Log.i(TAG, "restoreShare resp: ${json.toString().take(300)}")
        return PikPakRestoreResult(
            taskId = json.optString("restore_task_id").ifBlank { json.optString("task_id") },
            targetFolderId = json.optString("file_id")
        )
    }

    /** 查询任务状态，返回 phase（如 PHASE_TYPE_COMPLETE / PHASE_TYPE_ERROR） */
    suspend fun getTaskPhase(
        accessToken: String,
        deviceId: String,
        taskId: String
    ): Pair<String, String> {
        val json = driveRequest(
            method = "GET",
            url = "${PikPakConstants.TASKS_URL}/$taskId",
            accessToken = accessToken,
            deviceId = deviceId,
            action = "GET:/drive/v1/tasks/$taskId"
        )
        return json.optString("phase") to json.optString("message")
    }

    /** 将 [ShareSession.stoken]（存 passCodeToken）打包便于跨方法复用 */
    fun extractDirectUrlFromShareJson(obj: JSONObject): String = extractDownloadUrl(obj)

    // ---------- 内部请求封装 ----------

    private suspend fun driveRequest(
        method: String,
        url: String,
        accessToken: String,
        deviceId: String,
        action: String,
        body: String? = null,
        allowRetry: Boolean = true
    ): JSONObject = withContext(Dispatchers.IO) {
        val dev = resolveDeviceId(deviceId)
        val token = currentAccessToken.ifBlank { accessToken }
        val captcha = runCatching { initCaptcha(dev, action) }.getOrNull()

        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", PikPakConstants.WEB_UA)
            .header("Accept", "application/json")
            .header("X-Client-Id", PikPakConstants.CLIENT_ID)
            .header("X-Device-Id", dev)
        if (token.isNotBlank()) builder.header("Authorization", "Bearer $token")
        if (!captcha.isNullOrBlank()) builder.header("X-Captcha-Token", captcha)

        if (method == "POST") {
            builder.header("Content-Type", "application/json")
            builder.post((body ?: "{}").toRequestBody(jsonMediaType))
        } else {
            builder.get()
        }

        val resp = client.newCall(builder.build()).execute()
        val raw = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        val json = if (raw.trimStart().startsWith("{")) JSONObject(raw) else JSONObject()
        if (code in 200..299 && json.optString("error").isBlank()) {
            return@withContext json
        }

        val err = json.optString("error").ifBlank { "http_$code" }
        val msg = json.optString("error_description")
            .ifBlank { json.optString("message") }
            .ifBlank { "PikPak 请求失败（HTTP $code）" }

        // 自动处理 token 过期 / captcha 过期（仅重试一次）
        if (allowRetry && (code == 401 || err == "unauthenticated")) {
            val refreshed = refreshTokenProvider(dev)
            if (refreshed != null) {
                currentAccessToken = refreshed.accessToken
                return@withContext driveRequest(method, url, refreshed.accessToken, dev, action, body, false)
            }
        }
        if (allowRetry && err == "captcha_invalid") {
            runCatching { initCaptcha(dev, action, forceRefresh = true) }
            return@withContext driveRequest(method, url, token, dev, action, body, false)
        }
        throw PikPakApiException(err, msg)
    }

    private fun resolveDeviceId(explicit: String): String {
        val raw = explicit.ifBlank { deviceIdProvider().orEmpty() }.trim()
        val normalized = when {
            raw.startsWith("wdi10.") -> raw.removePrefix("wdi10.").take(32)
            else -> raw
        }
        return normalized.ifBlank { DEFAULT_DEVICE_ID }
    }

    private fun parseFileArray(arr: JSONArray): List<ShareFile> {
        val list = ArrayList<ShareFile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val isDir = o.optString("kind") == "drive#folder"
            val id = o.optString("id")
            val name = o.optString("name")
            if (id.isBlank() || name.isBlank()) continue
            list.add(
                ShareFile(
                    fid = id,
                    fname = name,
                    fsize = if (isDir) 0L else (o.optString("size").toLongOrNull() ?: o.optLong("size", 0L)),
                    isdir = isDir,
                    pdirFid = o.optString("parent_id"),
                    fidToken = extractDownloadUrl(o), // 若分享直接返回直链，暂存于 fidToken 供直接下载判断
                    modifyTime = o.optString("modified_time"),
                    createTime = o.optString("created_time")
                )
            )
        }
        return list
    }

    private fun extractDownloadUrl(json: JSONObject): String {
        json.optString("web_content_link").takeIf { it.isNotBlank() }?.let { return it }
        val medias = json.optJSONArray("medias")
        if (medias != null) {
            for (i in 0 until medias.length()) {
                val url = medias.optJSONObject(i)?.optJSONObject("link")?.optString("url")
                if (!url.isNullOrBlank()) return url
            }
        }
        return ""
    }

    companion object {
        private const val TAG = "YunX-PikPak"
        private val DEFAULT_DEVICE_ID = PikPakConstants.newDeviceId()
    }
}
