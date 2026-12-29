package com.yunx.app.data.network

import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.QuotaInfo
import com.yunx.app.data.network.model.ShareExpire
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 阿里云盘匿名分享概要中的顶层文件预览项。 */
data class AlipanShareFileBrief(
    val fileId: String,
    val fileName: String,
    val isDir: Boolean
)

/** 阿里云盘匿名分享概要信息（`get_share_by_anonymous` 响应）。 */
data class AlipanShareAnonymousInfo(
    val shareId: String,
    val shareTitle: String,
    val shareName: String,
    val displayName: String,
    val hasPwd: Boolean,
    val fileCount: Int,
    val expiration: String,
    val updatedAt: String,
    val fileInfos: List<AlipanShareFileBrief>
) {
    /** 展示标题：按 share_title → share_name → display_name → 首个文件名 依次回退。 */
    val resolvedTitle: String
        get() = shareTitle.ifBlank {
            shareName.ifBlank {
                displayName.ifBlank {
                    fileInfos.firstOrNull()?.fileName.orEmpty()
                }
            }
        }
}

/** 阿里云盘分享令牌（`get_share_token` 响应）。 */
data class AlipanShareToken(
    val shareToken: String,
    val expireTime: String = "",
    val expiresIn: Long = 0L
)

/** 阿里云盘单页文件列表（分享列表或个人盘列表）。 */
data class AlipanShareFilePage(
    val files: List<ShareFile>,
    val nextMarker: String?
)

/** 阿里云盘认证令牌刷新响应（`auth.alipan.com/v2/account/token`）。 */
data class AlipanTokenInfo(
    val accessToken: String,
    val refreshToken: String,
    val userId: String = "",
    val nickname: String = "",
    val defaultDriveId: String = "",
    val resourceDriveId: String = "",
    val expiresIn: Long = 0L
)

/** 阿里云盘账号与网盘驱动器信息（`v2/user/get`）。 */
data class AlipanUserInfo(
    val userId: String,
    val nickname: String,
    val defaultDriveId: String,
    val resourceDriveId: String,
    val backupDriveId: String = ""
) {
    /** 优先使用资源库 driveId（分享转存与常规文件所在库），无则回退默认备份盘 driveId。 */
    val preferredDriveId: String
        get() = resourceDriveId.ifBlank { defaultDriveId.ifBlank { backupDriveId } }
}

/**
 * 阿里云盘全功能 API 封装：
 * - 分享解析：匿名概要、提取码换令牌、游标分页列文件、分享文件直链与转存；
 * - 账号认证：refresh_token 刷新、用户信息、空间容量、设备会话 secp256k1 签名与自动建会话重试；
 * - 个人云盘：列目录、搜索、新建文件夹、重命名、移动、移入回收站、彻底删除、创建分享链接、个人盘直链下载。
 */
class AlipanApi(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() }
) {
    private val client get() = clientProvider()
    private val jsonMediaType = "application/json;charset=UTF-8".toMediaType()
    private data class CachedDeviceSession(
        val session: AlipanDeviceSigner.DeviceSession,
        val registeredAtMs: Long
    )

    private val deviceSessions = ConcurrentHashMap<String, CachedDeviceSession>()
    /** 按 OSS 主机缓存已验证通过的直链下载 Referer，避免同一节点反复试错 */
    private val verifiedDownloadReferers = ConcurrentHashMap<String, String>()

    // =========================================================================
    // 1. 认证、用户信息与容量
    // =========================================================================

    /** 凭 `refresh_token` 换取新的 `access_token` 与轮转后的 `refresh_token`。 */
    suspend fun refreshToken(refreshToken: String): AlipanTokenInfo = withContext(Dispatchers.IO) {
        val rt = refreshToken.trim()
        if (rt.isEmpty()) {
            throw AlipanApiException("Refresh Token 不能为空", code = "InvalidParameter.RefreshToken")
        }
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("refresh_token", rt)
            .toString()
        val json = executePostJson(
            url = AlipanConstants.AUTH_TOKEN,
            bodyJson = body,
            defaultError = "刷新阿里云盘登录令牌失败"
        )
        val accessToken = json.optCleanString("access_token")
        if (accessToken.isEmpty()) {
            throw AlipanApiException("阿里云盘未返回有效访问令牌", code = "EmptyAccessToken")
        }
        val newRefresh = json.optCleanString("refresh_token").ifEmpty { rt }
        val nickname = json.optCleanString("nick_name").ifEmpty {
            json.optCleanString("user_name").ifEmpty { json.optCleanString("phone") }
        }
        AlipanTokenInfo(
            accessToken = accessToken,
            refreshToken = newRefresh,
            userId = json.optCleanString("user_id"),
            nickname = nickname,
            defaultDriveId = json.optCleanString("default_drive_id"),
            resourceDriveId = json.optCleanString("resource_drive_id"),
            expiresIn = json.optLong("expires_in", 0L).coerceAtLeast(0L)
        )
    }

    /**
     * 获取当前登录用户信息与空间 ID（`default_drive_id` / `backup_drive_id` / `resource_drive_id`）。
     *
     * 阿里云盘改版后，`api.alipan.com/v2/user/get` 往往只返回备份盘 `default_drive_id`，省略资源库
     * `resource_drive_id`；此处对齐官方 Web 前端策略：优先请求 `user.alipan.com/v2/user/get`，
     * 失败则回退 `api.alipan.com/v2/user/get`，若响应仍缺少 `resource_drive_id` 则补调
     * `user.alipan.com/v2/user/driveMigrate` 补齐资源库与备份盘 ID。
     */
    suspend fun getUserInfo(accessToken: String): AlipanUserInfo = withContext(Dispatchers.IO) {
        val auth = cleanBearer(accessToken)
        val json = runCatching {
            executePostJson(
                url = AlipanConstants.USER_GET_EXT,
                bodyJson = "{}",
                defaultError = "获取阿里云盘用户信息失败",
                accessToken = auth
            )
        }.getOrElse {
            executePostJson(
                url = AlipanConstants.USER_GET,
                bodyJson = "{}",
                defaultError = "获取阿里云盘用户信息失败",
                accessToken = auth
            )
        }
        val userId = json.optCleanString("user_id")
        val nickname = json.optCleanString("nick_name").ifEmpty {
            json.optCleanString("user_name").ifEmpty { json.optCleanString("phone") }
        }
        var defaultDriveId = json.optCleanString("default_drive_id")
        var resourceDriveId = json.optCleanString("resource_drive_id")
        var backupDriveId = json.optCleanString("backup_drive_id")
        if (resourceDriveId.isEmpty()) {
            fetchDriveMigrate(auth)?.let { mig ->
                val migRes = mig.optCleanString("resource_drive_id")
                val migBak = mig.optCleanString("backup_drive_id")
                if (migRes.isNotEmpty()) resourceDriveId = migRes
                if (migBak.isNotEmpty()) {
                    backupDriveId = migBak
                    if (defaultDriveId.isEmpty()) defaultDriveId = migBak
                }
            }
        }
        if (defaultDriveId.isEmpty() && resourceDriveId.isEmpty() && backupDriveId.isEmpty()) {
            throw AlipanApiException("未获取到阿里云盘空间 ID，请重新登录", code = "EmptyDriveId")
        }
        AlipanUserInfo(
            userId = userId,
            nickname = nickname,
            defaultDriveId = defaultDriveId,
            resourceDriveId = resourceDriveId,
            backupDriveId = backupDriveId
        )
    }

    private fun fetchDriveMigrate(cleanAccessToken: String): JSONObject? =
        runCatching {
            executePostJson(
                url = AlipanConstants.DRIVE_MIGRATE,
                bodyJson = "{}",
                defaultError = "获取阿里云盘资源库信息失败",
                accessToken = cleanAccessToken
            )
        }.recoverCatching {
            executePostJson(
                url = AlipanConstants.DRIVE_MIGRATE_LEGACY,
                bodyJson = "{}",
                defaultError = "获取阿里云盘资源库信息失败",
                accessToken = cleanAccessToken
            )
        }.getOrNull()

    /** 查询阿里云盘个人空间容量（已用 / 总容量）。 */
    suspend fun getQuota(
        accessToken: String,
        userId: String = "",
        refreshToken: String = ""
    ): QuotaInfo = withContext(Dispatchers.IO) {
        val auth = cleanBearer(accessToken)
        val json = runCatching {
            executeAuthedJson(
                url = AlipanConstants.PERSONAL_INFO,
                bodyJson = "{}",
                defaultError = "获取阿里云盘容量信息失败",
                accessToken = auth,
                userId = userId,
                refreshToken = refreshToken
            )
        }.getOrElse {
            executeAuthedJson(
                url = AlipanConstants.DRIVE_CAPACITY,
                bodyJson = "{}",
                defaultError = "获取阿里云盘容量信息失败",
                accessToken = auth,
                userId = userId,
                refreshToken = refreshToken
            )
        }
        val space = json.optJSONObject("personal_space_info")
        val total = space?.optLong("total_size", -1L)?.takeIf { it > 0L }
            ?: json.optLong("drive_total_size", 0L).coerceAtLeast(0L)
        val used = space?.optLong("used_size", -1L)?.takeIf { it >= 0L }
            ?: json.optLong("drive_used_size", 0L).coerceAtLeast(0L)
        QuotaInfo(used = used, total = total)
    }

    /** 向阿里云盘注册设备公钥会话（遇到 `DeviceSessionSignatureInvalid` 时自动调用）。 */
    suspend fun createDeviceSession(
        accessToken: String,
        refreshToken: String,
        userId: String
    ): AlipanDeviceSigner.DeviceSession = withContext(Dispatchers.IO) {
        val auth = cleanBearer(accessToken)
        val session = AlipanDeviceSigner.buildSession(userId)
        val body = JSONObject()
            .put("deviceName", "YunX-Desktop")
            .put("modelName", "Windows Desktop")
            .put("nonce", session.nonce)
            .put("pubKey", session.publicKeyHex)
            .apply { if (refreshToken.isNotBlank()) put("refreshToken", refreshToken.trim()) }
            .toString()
        executePostJson(
            url = AlipanConstants.CREATE_SESSION,
            bodyJson = body,
            defaultError = "初始化阿里云盘设备会话失败",
            accessToken = auth,
            deviceSession = session
        )
        deviceSessions[userId.trim()] = CachedDeviceSession(session, System.currentTimeMillis())
        session
    }

    // =========================================================================
    // 2. 分享链接解析与分享转存
    // =========================================================================

    /** 获取匿名分享概要信息（标题、是否加密、顶层文件预览等）。 */
    suspend fun getShareByAnonymous(shareId: String): AlipanShareAnonymousInfo = withContext(Dispatchers.IO) {
        val sid = shareId.trim()
        if (sid.isEmpty()) {
            throw IllegalArgumentException("阿里云盘分享链接无效")
        }
        val encodedSid = URLEncoder.encode(sid, Charsets.UTF_8.name())
        val url = "${AlipanConstants.SHARE_BY_ANONYMOUS}?share_id=$encodedSid"
        val body = JSONObject().put("share_id", sid).toString()
        val json = executePostJson(url, body, defaultError = "获取阿里云盘分享信息失败")
        val briefList = parseFileBriefs(json.optJSONArray("file_infos"))
        AlipanShareAnonymousInfo(
            shareId = sid,
            shareTitle = json.optCleanString("share_title"),
            shareName = json.optCleanString("share_name"),
            displayName = json.optCleanString("display_name"),
            hasPwd = json.optBoolean("has_pwd", false),
            fileCount = json.optInt("file_count", briefList.size).coerceAtLeast(0),
            expiration = json.optCleanString("expiration"),
            updatedAt = json.optCleanString("updated_at"),
            fileInfos = briefList
        )
    }

    /** 校验提取码并换取 `x-share-token`（公开分享传空串即可）。 */
    suspend fun getShareToken(shareId: String, sharePwd: String = ""): AlipanShareToken = withContext(Dispatchers.IO) {
        val sid = shareId.trim()
        if (sid.isEmpty()) {
            throw IllegalArgumentException("阿里云盘分享链接无效")
        }
        val trimmedPwd = sharePwd.trim()
        val body = JSONObject()
            .put("share_id", sid)
            .put("share_pwd", trimmedPwd)
            .toString()
        val json = executePostJson(
            url = AlipanConstants.SHARE_TOKEN,
            bodyJson = body,
            defaultError = "获取阿里云盘分享凭证失败",
            pwdBlank = trimmedPwd.isEmpty()
        )
        val token = json.optCleanString("share_token")
        if (token.isEmpty()) {
            throw AlipanApiException("阿里云盘未返回有效分享凭证", code = "EmptyShareToken")
        }
        AlipanShareToken(
            shareToken = token,
            expireTime = json.optCleanString("expire_time"),
            expiresIn = json.optLong("expires_in", 0L).coerceAtLeast(0L)
        )
    }

    /** 分页列出指定目录下的分享文件与子目录（单页）。 */
    suspend fun listShareFilesPage(
        shareId: String,
        shareToken: String,
        parentFileId: String = AlipanConstants.ROOT_PARENT_ID,
        marker: String = "",
        limit: Int = AlipanConstants.PAGE_LIMIT
    ): AlipanShareFilePage = withContext(Dispatchers.IO) {
        val sid = shareId.trim()
        val token = shareToken.trim()
        if (sid.isEmpty()) throw IllegalArgumentException("阿里云盘分享链接无效")
        if (token.isEmpty()) throw AlipanApiException("阿里云盘分享凭证已失效，请重新解析", code = "ShareLinkTokenInvalid")
        val effectiveParentId = parentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID }
        val body = JSONObject()
            .put("share_id", sid)
            .put("parent_file_id", effectiveParentId)
            .put("limit", limit.coerceIn(1, 200))
            .put("order_by", "name")
            .put("order_direction", "ASC")
            .apply { if (marker.isNotBlank()) put("marker", marker) }
            .toString()
        val json = executePostJson(
            url = AlipanConstants.SHARE_FILE_LIST,
            bodyJson = body,
            defaultError = "获取阿里云盘文件列表失败",
            shareToken = token
        )
        val items = json.optJSONArray("items")
        val files = parseShareFiles(items, effectiveParentId)
        val nextMarker = json.optCleanString("next_marker").ifEmpty { null }
        AlipanShareFilePage(files = files, nextMarker = nextMarker)
    }

    /** 自动按 `next_marker` 游标翻页拉取分享目录下全部条目，带游标防循环、去重与防自引用目录保护。 */
    suspend fun listAllShareFiles(
        shareId: String,
        shareToken: String,
        parentFileId: String = AlipanConstants.ROOT_PARENT_ID
    ): List<ShareFile> {
        val effectiveParentId = parentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID }
        return paginateAll(effectiveParentId) { marker ->
            listShareFilesPage(
                shareId = shareId,
                shareToken = shareToken,
                parentFileId = effectiveParentId,
                marker = marker
            )
        }
    }

    /** 获取分享文件下载直链（需要登录态 access_token）。 */
    suspend fun getShareDownloadLink(
        shareId: String,
        shareToken: String,
        file: ShareFile,
        accessToken: String,
        userId: String = "",
        refreshToken: String = ""
    ): DownloadLink = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val body = JSONObject()
            .put("share_id", shareId.trim())
            .put("file_id", file.fid)
            .put("expire_sec", AlipanConstants.DOWNLOAD_URL_EXPIRE_SEC)
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.SHARE_DOWNLOAD_URL,
            bodyJson = body,
            defaultError = "获取阿里云盘下载链接失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken,
            shareToken = shareToken.trim()
        )
        val downloadUrl = json.optCleanString("download_url").ifEmpty { json.optCleanString("url") }
        if (downloadUrl.isEmpty()) {
            throw AlipanApiException("阿里云盘未返回有效下载地址", code = "EmptyDownloadUrl")
        }
        val size = json.optLong("size", -1L).takeIf { it >= 0L } ?: file.fsize
        DownloadLink(
            fid = file.fid,
            filename = file.fname,
            downloadUrl = downloadUrl,
            size = size,
            referer = resolveDownloadReferer(downloadUrl)
        )
    }

    /** 批量转存分享文件/文件夹到个人云盘指定目录，返回转存后的新 `file_id` 列表。 */
    suspend fun saveShareFiles(
        accessToken: String,
        shareId: String,
        shareToken: String,
        fileIds: List<String>,
        toDriveId: String,
        toParentFileId: String = AlipanConstants.ROOT_PARENT_ID,
        autoRename: Boolean = true,
        userId: String = "",
        refreshToken: String = ""
    ): List<String> = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val sid = shareId.trim()
        val token = shareToken.trim()
        val targetDrive = toDriveId.trim()
        val targetParent = toParentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID }
        if (sid.isEmpty() || token.isEmpty()) {
            throw AlipanApiException("阿里云盘分享凭证已失效，请重新解析", code = "ShareLinkTokenInvalid")
        }
        if (targetDrive.isEmpty()) {
            throw AlipanApiException("未获取到目标云盘空间 ID", code = "EmptyDriveId")
        }
        if (fileIds.isEmpty()) return@withContext emptyList()
        val requests = JSONArray()
        fileIds.forEachIndexed { idx, fid ->
            requests.put(
                JSONObject()
                    .put("id", idx.toString())
                    .put("method", "POST")
                    .put("url", "/file/copy")
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put(
                        "body",
                        JSONObject()
                            .put("file_id", fid)
                            .put("share_id", sid)
                            .put("auto_rename", autoRename)
                            .put("to_parent_file_id", targetParent)
                            .put("to_drive_id", targetDrive)
                    )
            )
        }
        val payload = JSONObject()
            .put("requests", requests)
            .put("resource", "file")
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.BATCH,
            bodyJson = payload,
            defaultError = "转存到阿里云盘失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken,
            shareToken = token
        )
        val responses = json.optJSONArray("responses")
            ?: throw AlipanApiException("转存到阿里云盘失败（响应缺少结果列表）", code = "InvalidResponse")
        val savedIds = mutableListOf<String>()
        for (i in 0 until responses.length()) {
            val item = responses.optJSONObject(i) ?: continue
            val status = item.optInt("status", 500)
            val itemBody = item.optJSONObject("body")
            if (status !in 200..299) {
                val code = itemBody?.optCleanString("code").orEmpty()
                val msg = itemBody?.optCleanString("message").orEmpty()
                throw AlipanApiException(
                    mapErrorMessage(code, msg, status, "转存到阿里云盘失败"),
                    code = code.ifEmpty { "HTTP_$status" }
                )
            }
            val newFid = itemBody?.optCleanString("file_id").orEmpty()
            if (newFid.isNotEmpty()) savedIds.add(newFid)
        }
        savedIds
    }

    // =========================================================================
    // 3. 个人云盘浏览与文件管理
    // =========================================================================

    /** 分页列出个人云盘指定目录下的文件与文件夹（单页）。 */
    suspend fun listPersonalFilesPage(
        accessToken: String,
        driveId: String,
        parentFileId: String = AlipanConstants.ROOT_PARENT_ID,
        marker: String = "",
        limit: Int = AlipanConstants.PAGE_LIMIT,
        userId: String = "",
        refreshToken: String = ""
    ): AlipanShareFilePage = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val effectiveParentId = parentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID }
        val body = JSONObject()
            .put("drive_id", driveId.trim())
            .put("parent_file_id", effectiveParentId)
            .put("limit", limit.coerceIn(1, 200))
            .put("order_by", "updated_at")
            .put("order_direction", "DESC")
            .put("all", false)
            .put("fields", "*")
            .put("url_expire_sec", 1600)
            .apply { if (marker.isNotBlank()) put("marker", marker) }
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.FILE_LIST,
            bodyJson = body,
            defaultError = "获取阿里云盘文件列表失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken
        )
        val files = parseShareFiles(json.optJSONArray("items"), effectiveParentId)
        val nextMarker = json.optCleanString("next_marker").ifEmpty { null }
        AlipanShareFilePage(files = files, nextMarker = nextMarker)
    }

    /** 自动游标翻页拉取个人云盘指定目录全部条目。 */
    suspend fun listPersonalFiles(
        accessToken: String,
        driveId: String,
        parentFileId: String = AlipanConstants.ROOT_PARENT_ID,
        userId: String = "",
        refreshToken: String = ""
    ): List<ShareFile> {
        val effectiveParentId = parentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID }
        return paginateAll(effectiveParentId) { marker ->
            listPersonalFilesPage(
                accessToken = accessToken,
                driveId = driveId,
                parentFileId = effectiveParentId,
                marker = marker,
                userId = userId,
                refreshToken = refreshToken
            )
        }
    }

    /** 搜索个人云盘文件（按文件名模糊匹配）。 */
    suspend fun searchPersonalFiles(
        accessToken: String,
        driveId: String,
        keyword: String,
        userId: String = "",
        refreshToken: String = ""
    ): List<ShareFile> = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val kw = keyword.trim()
        if (kw.isEmpty()) return@withContext emptyList()
        val escaped = kw.replace("\\", "\\\\").replace("'", "\\'")
        val body = JSONObject()
            .put("drive_id", driveId.trim())
            .put("query", "name match '$escaped'")
            .put("limit", AlipanConstants.PAGE_LIMIT)
            .put("order_by", "updated_at DESC")
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.FILE_SEARCH,
            bodyJson = body,
            defaultError = "搜索阿里云盘文件失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken
        )
        parseShareFiles(json.optJSONArray("items"), AlipanConstants.ROOT_PARENT_ID)
    }

    /** 在个人云盘指定目录下新建文件夹，返回新建文件夹 `file_id`。 */
    suspend fun createFolder(
        accessToken: String,
        driveId: String,
        parentFileId: String,
        name: String,
        checkNameMode: String = "refuse",
        userId: String = "",
        refreshToken: String = ""
    ): String = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) throw IllegalArgumentException("文件夹名称不能为空")
        val body = JSONObject()
            .put("drive_id", driveId.trim())
            .put("parent_file_id", parentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID })
            .put("name", trimmedName)
            .put("type", "folder")
            .put("check_name_mode", checkNameMode)
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.FILE_CREATE_WITH_FOLDERS,
            bodyJson = body,
            defaultError = "新建文件夹失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken
        )
        val fileId = json.optCleanString("file_id")
        if (fileId.isEmpty()) {
            throw AlipanApiException("新建文件夹未返回有效 ID", code = "EmptyFileId")
        }
        fileId
    }

    /** 重命名个人云盘文件或文件夹。 */
    suspend fun renameFile(
        accessToken: String,
        driveId: String,
        fileId: String,
        newName: String,
        userId: String = "",
        refreshToken: String = ""
    ) = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("新名称不能为空")
        val body = JSONObject()
            .put("drive_id", driveId.trim())
            .put("file_id", fileId.trim())
            .put("name", trimmed)
            .put("check_name_mode", "refuse")
            .toString()
        executeAuthedJson(
            url = AlipanConstants.FILE_UPDATE,
            bodyJson = body,
            defaultError = "重命名失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken
        )
        Unit
    }

    /** 批量移动文件/文件夹到目标目录。 */
    suspend fun moveFiles(
        accessToken: String,
        driveId: String,
        fileIds: List<String>,
        toParentFileId: String,
        userId: String = "",
        refreshToken: String = ""
    ) = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        if (fileIds.isEmpty()) return@withContext
        val targetParent = toParentFileId.trim().ifEmpty { AlipanConstants.ROOT_PARENT_ID }
        executeFileBatch(
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken,
            defaultError = "移动文件失败",
            requests = fileIds.mapIndexed { idx, fid ->
                JSONObject()
                    .put("id", idx.toString())
                    .put("method", "POST")
                    .put("url", "/file/move")
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put(
                        "body",
                        JSONObject()
                            .put("drive_id", driveId.trim())
                            .put("file_id", fid)
                            .put("to_drive_id", driveId.trim())
                            .put("to_parent_file_id", targetParent)
                            .put("auto_rename", true)
                    )
            }
        )
    }

    /** 批量移入回收站（个人云盘删除默认走回收站，安全可恢复）。 */
    suspend fun trashFiles(
        accessToken: String,
        driveId: String,
        fileIds: List<String>,
        userId: String = "",
        refreshToken: String = ""
    ) = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        if (fileIds.isEmpty()) return@withContext
        executeFileBatch(
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken,
            defaultError = "删除文件失败",
            requests = fileIds.mapIndexed { idx, fid ->
                JSONObject()
                    .put("id", idx.toString())
                    .put("method", "POST")
                    .put("url", "/recyclebin/trash")
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put(
                        "body",
                        JSONObject()
                            .put("drive_id", driveId.trim())
                            .put("file_id", fid)
                    )
            }
        )
    }

    /** 彻底删除指定文件（供清理临时转存文件使用）。 */
    suspend fun deleteFiles(
        accessToken: String,
        driveId: String,
        fileIds: List<String>,
        userId: String = "",
        refreshToken: String = ""
    ) = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        if (fileIds.isEmpty()) return@withContext
        executeFileBatch(
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken,
            defaultError = "清理临时文件失败",
            requests = fileIds.mapIndexed { idx, fid ->
                JSONObject()
                    .put("id", idx.toString())
                    .put("method", "POST")
                    .put("url", "/file/delete")
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put(
                        "body",
                        JSONObject()
                            .put("drive_id", driveId.trim())
                            .put("file_id", fid)
                    )
            }
        )
    }

    /** 获取个人云盘文件下载直链（`v2/file/get_download_url`）。 */
    suspend fun getPersonalDownloadLink(
        accessToken: String,
        driveId: String,
        file: ShareFile,
        userId: String = "",
        refreshToken: String = ""
    ): DownloadLink = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        val body = JSONObject()
            .put("drive_id", driveId.trim())
            .put("file_id", file.fid)
            .put("expire_sec", AlipanConstants.PERSONAL_DOWNLOAD_URL_EXPIRE_SEC)
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.FILE_DOWNLOAD_URL,
            bodyJson = body,
            defaultError = "获取阿里云盘文件下载链接失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken
        )
        val downloadUrl = json.optCleanString("url").ifEmpty { json.optCleanString("download_url") }
        if (downloadUrl.isEmpty()) {
            throw AlipanApiException("阿里云盘未返回有效下载地址", code = "EmptyDownloadUrl")
        }
        val size = json.optLong("size", -1L).takeIf { it >= 0L } ?: file.fsize
        DownloadLink(
            fid = file.fid,
            filename = file.fname,
            downloadUrl = downloadUrl,
            size = size,
            referer = resolveDownloadReferer(downloadUrl)
        )
    }

    /**
     * 识别阿里云盘 OSS4 直链签名所绑定的精确 `Referer`。
     *
     * 仅当直链查询参数包含 `x-oss-additional-headers=...referer...` 时，发送 1 字节
     * `Range: bytes=0-0` 探测确认当前直链被 OSS 接受的 Referer（`aliyundrive.com/` 或 `alipan.com/`），
     * 命中后按节点主机缓存，避免下载器因 `SignatureDoesNotMatch` 返回 403。
     */
    internal fun resolveDownloadReferer(downloadUrl: String): String {
        val parsedUri = runCatching { java.net.URI(downloadUrl) }.getOrNull()
        val hostKey = parsedUri?.host?.lowercase().orEmpty()
        val cached = verifiedDownloadReferers[hostKey] ?: verifiedDownloadReferers["*"]
        val rawQuery = parsedUri?.rawQuery.orEmpty().lowercase()
        val needsSignedReferer = rawQuery.contains("x-oss-additional-headers=") && rawQuery.contains("referer")
        if (!needsSignedReferer) {
            return cached ?: AlipanConstants.DOWNLOAD_REFERER_PRIMARY
        }

        val candidates = LinkedHashSet<String>()
        if (!cached.isNullOrBlank()) candidates.add(cached)
        if (hostKey.contains("alipan")) {
            candidates.add(AlipanConstants.DOWNLOAD_REFERER_FALLBACK)
            candidates.add(AlipanConstants.DOWNLOAD_REFERER_PRIMARY)
        } else {
            candidates.add(AlipanConstants.DOWNLOAD_REFERER_PRIMARY)
            candidates.add(AlipanConstants.DOWNLOAD_REFERER_FALLBACK)
        }

        for (candidate in candidates) {
            val req = Request.Builder()
                .url(downloadUrl)
                .get()
                .header("User-Agent", AlipanConstants.WEB_UA)
                .header("Referer", candidate)
                .header("Range", "bytes=0-0")
                .build()
            val code = runCatching {
                client.newCall(req).execute().use { it.code }
            }.getOrNull() ?: continue
            if (code in 200..299 || code == 416) {
                if (hostKey.isNotEmpty()) verifiedDownloadReferers[hostKey] = candidate
                verifiedDownloadReferers["*"] = candidate
                return candidate
            }
            if (code != 403 && code != 400) {
                return candidate
            }
        }
        return cached ?: AlipanConstants.DOWNLOAD_REFERER_PRIMARY
    }

    /** 为个人云盘文件/文件夹创建分享链接（支持提取码与 [ShareExpire] 有效期）。 */
    suspend fun createShareLink(
        accessToken: String,
        driveId: String,
        fileIds: List<String>,
        title: String,
        expiredType: Int = ShareExpire.FOREVER,
        passcode: String = "",
        userId: String = "",
        refreshToken: String = ""
    ): ShareInfo = withContext(Dispatchers.IO) {
        val cleanAuth = cleanBearer(accessToken)
        if (fileIds.isEmpty()) throw IllegalArgumentException("请选择要分享的文件")
        val days = ShareExpire.daysOrNull(expiredType)
        val expiration = if (days == null) {
            ""
        } else {
            Instant.now().plus(days.toLong(), ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString()
        }
        val trimmedPwd = passcode.trim()
        val body = JSONObject()
            .put("drive_id", driveId.trim())
            .put("file_id_list", JSONArray().apply { fileIds.forEach { put(it) } })
            .put("expiration", expiration)
            .apply {
                if (trimmedPwd.isNotEmpty()) put("share_pwd", trimmedPwd)
                if (title.isNotBlank()) put("share_name", title.trim())
            }
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.SHARE_CREATE,
            bodyJson = body,
            defaultError = "创建阿里云盘分享失败",
            accessToken = cleanAuth,
            userId = userId,
            refreshToken = refreshToken
        )
        val shareId = json.optCleanString("share_id")
        val shareUrl = json.optCleanString("share_url").ifEmpty {
            if (shareId.isNotEmpty()) "${AlipanConstants.WEB_SITE}/s/$shareId" else ""
        }
        if (shareUrl.isEmpty()) {
            throw AlipanApiException("阿里云盘未返回有效分享链接", code = "EmptyShareUrl")
        }
        val returnedPwd = json.optCleanString("share_pwd").ifEmpty { trimmedPwd }
        val returnedTitle = json.optCleanString("share_name").ifEmpty { title.ifBlank { "阿里云盘分享" } }
        ShareInfo(
            shareUrl = shareUrl,
            passcode = returnedPwd,
            pwdId = shareId,
            title = returnedTitle,
            expiredType = expiredType
        )
    }

    // =========================================================================
    // 内部辅助
    // =========================================================================

    private suspend fun paginateAll(
        effectiveParentId: String,
        fetchPage: suspend (marker: String) -> AlipanShareFilePage
    ): List<ShareFile> {
        val all = mutableListOf<ShareFile>()
        val seenFids = mutableSetOf<String>()
        val seenMarkers = mutableSetOf<String>()
        var marker = ""
        var page = 0
        while (page < AlipanConstants.MAX_PAGES) {
            val result = fetchPage(marker)
            for (item in result.files) {
                if (item.isdir && item.fid.isNotEmpty() && item.fid == effectiveParentId) continue
                if (item.fid.isEmpty() || seenFids.add(item.fid)) {
                    all.add(item)
                }
            }
            val next = result.nextMarker
            page++
            if (next.isNullOrBlank() || !seenMarkers.add(next)) break
            marker = next
        }
        return all
    }

    private suspend fun executeFileBatch(
        accessToken: String,
        userId: String,
        refreshToken: String,
        defaultError: String,
        requests: List<JSONObject>
    ) {
        val arr = JSONArray().apply { requests.forEach { put(it) } }
        val payload = JSONObject()
            .put("requests", arr)
            .put("resource", "file")
            .toString()
        val json = executeAuthedJson(
            url = AlipanConstants.BATCH,
            bodyJson = payload,
            defaultError = defaultError,
            accessToken = accessToken,
            userId = userId,
            refreshToken = refreshToken
        )
        val responses = json.optJSONArray("responses") ?: return
        for (i in 0 until responses.length()) {
            val item = responses.optJSONObject(i) ?: continue
            val status = item.optInt("status", 200)
            if (status !in 200..299) {
                val itemBody = item.optJSONObject("body")
                val code = itemBody?.optCleanString("code").orEmpty()
                val msg = itemBody?.optCleanString("message").orEmpty()
                throw AlipanApiException(
                    mapErrorMessage(code, msg, status, defaultError),
                    code = code.ifEmpty { "HTTP_$status" }
                )
            }
        }
    }

    /** 带设备会话签名发送鉴权请求；遇到 `DeviceSessionSignatureInvalid` 时自动注册设备会话并重试一次。 */
    private suspend fun executeAuthedJson(
        url: String,
        bodyJson: String,
        defaultError: String,
        accessToken: String,
        userId: String = "",
        refreshToken: String = "",
        shareToken: String? = null
    ): JSONObject {
        val uid = userId.trim()
        val now = System.currentTimeMillis()
        val cached = if (uid.isNotEmpty()) deviceSessions[uid] else null
        val session = when {
            uid.isEmpty() -> null
            cached == null -> AlipanDeviceSigner.buildSession(uid).also {
                deviceSessions[uid] = CachedDeviceSession(it, 0L)
            }
            cached.registeredAtMs > 0L && (now - cached.registeredAtMs) >= AlipanConstants.DEVICE_SESSION_TTL_MS ->
                runCatching { createDeviceSession(accessToken, refreshToken, uid) }.getOrDefault(cached.session)
            else -> cached.session
        }
        return try {
            executePostJson(
                url = url,
                bodyJson = bodyJson,
                defaultError = defaultError,
                shareToken = shareToken,
                accessToken = accessToken,
                deviceSession = session
            )
        } catch (e: AlipanApiException) {
            if ((e.code == "DeviceSessionSignatureInvalid" || e.code == "UserDeviceOffline") && uid.isNotEmpty()) {
                val renewed = createDeviceSession(accessToken, refreshToken, uid)
                executePostJson(
                    url = url,
                    bodyJson = bodyJson,
                    defaultError = defaultError,
                    shareToken = shareToken,
                    accessToken = accessToken,
                    deviceSession = renewed
                )
            } else {
                throw e
            }
        }
    }

    private fun executePostJson(
        url: String,
        bodyJson: String,
        defaultError: String,
        shareToken: String? = null,
        accessToken: String? = null,
        pwdBlank: Boolean = false,
        deviceSession: AlipanDeviceSigner.DeviceSession? = null
    ): JSONObject {
        val builder = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .header("User-Agent", AlipanConstants.WEB_UA)
            .header("Origin", AlipanConstants.ORIGIN)
            .header("Referer", AlipanConstants.REFERER)
            .header("x-canary", if (deviceSession != null) AlipanConstants.CLOUD_CANARY else AlipanConstants.X_CANARY)
            .header("x-request-id", UUID.randomUUID().toString())
            .header("Accept", "application/json, text/plain, */*")
        if (!shareToken.isNullOrBlank()) {
            builder.header("x-share-token", shareToken)
        }
        if (!accessToken.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $accessToken")
        }
        if (deviceSession != null) {
            builder.header("x-device-id", deviceSession.deviceId)
            builder.header("x-signature", deviceSession.signatureHex)
        }
        client.newCall(builder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val json = parseJsonOrNull(raw)
            val errCode = json?.optCleanString("code").orEmpty()
            val errMsg = json?.optCleanString("message").orEmpty()
            if (!response.isSuccessful || errCode.isNotEmpty()) {
                val friendly = mapErrorMessage(
                    code = errCode,
                    rawMessage = errMsg,
                    httpCode = response.code,
                    defaultError = defaultError,
                    pwdBlank = pwdBlank
                )
                throw AlipanApiException(friendly, code = errCode.ifEmpty { "HTTP_${response.code}" })
            }
            return json ?: throw AlipanApiException("$defaultError（响应格式异常）", code = "InvalidResponse")
        }
    }

    private fun cleanBearer(token: String): String {
        val clean = token.trim().removePrefix("Bearer ").removePrefix("bearer ").trim()
        if (clean.isEmpty()) {
            throw AlipanApiException("请先登录阿里云盘账号", code = "AccessTokenInvalid")
        }
        return clean
    }

    private fun parseFileBriefs(array: JSONArray?): List<AlipanShareFileBrief> {
        if (array == null) return emptyList()
        val out = ArrayList<AlipanShareFileBrief>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            out.add(
                AlipanShareFileBrief(
                    fileId = obj.optCleanString("file_id"),
                    fileName = obj.optCleanString("file_name").ifEmpty { obj.optCleanString("name") },
                    isDir = obj.optCleanString("type").equals("folder", ignoreCase = true)
                )
            )
        }
        return out
    }

    private fun parseShareFiles(array: JSONArray?, defaultParentId: String): List<ShareFile> {
        if (array == null) return emptyList()
        val out = ArrayList<ShareFile>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val isDir = obj.optCleanString("type").equals("folder", ignoreCase = true)
            val rawSize = if (isDir) 0L else obj.optLong("size", 0L).coerceAtLeast(0L)
            val createdAt = obj.optCleanString("created_at")
            val updatedAt = obj.optCleanString("updated_at").ifEmpty { createdAt }
            out.add(
                ShareFile(
                    fid = obj.optCleanString("file_id"),
                    fname = obj.optCleanString("name"),
                    fsize = rawSize,
                    isdir = isDir,
                    pdirFid = obj.optCleanString("parent_file_id").ifEmpty { defaultParentId },
                    fidToken = obj.optCleanString("domain_id"),
                    modifyTime = updatedAt,
                    createTime = createdAt
                )
            )
        }
        return out
    }

    private fun parseJsonOrNull(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun JSONObject.optCleanString(key: String): String {
        if (isNull(key)) return ""
        return optString(key, "").trim()
    }

    internal companion object {
        /** 将阿里云盘错误码与 HTTP 状态码统一映射为用户可读的中文错误信息。 */
        internal fun mapErrorMessage(
            code: String,
            rawMessage: String,
            httpCode: Int,
            defaultError: String,
            pwdBlank: Boolean = false
        ): String = when (code) {
            "NotFound.ShareLink", "ShareLink.NotFound", "ShareLinkNotFound" ->
                "阿里云盘分享不存在或已失效"
            "ShareLink.Cancelled", "ShareLinkCancelled" ->
                "该阿里云盘分享已被取消"
            "ShareLink.Expired", "ShareLinkExpired" ->
                "该阿里云盘分享已过期"
            "ShareLink.Forbidden", "ShareLinkForbidden", "ForbiddenShareLink" ->
                "该阿里云盘分享因违规或权限限制无法访问"
            "InvalidParameter.SharePwd", "ShareLink.PwdError", "ShareLinkPwdInvalid", "ShareLink.InvalidPwd" ->
                if (pwdBlank) "此阿里云盘分享需要提取码，请输入提取码后重试" else "提取码错误，请核对后重试"
            "InvalidParameter.ShareId", "ShareLink.Invalid" ->
                "无效的阿里云盘分享链接"
            "ShareLinkTokenInvalid", "ShareLinkTokenExpired" ->
                "阿里云盘分享凭证已失效，请重新解析"
            "NotFound.File", "NotFound.FileId" ->
                "分享中的文件或目录不存在"
            "AlreadyExist.File" ->
                "目标位置已存在同名文件或文件夹"
            "QuotaExhausted.Drive" ->
                "阿里云盘剩余空间不足"
            "AccessTokenInvalid", "AccessTokenExpired", "InvalidParameter.RefreshToken", "RefreshTokenExpired" ->
                "阿里云盘登录已失效，请重新登录"
            "DeviceSessionSignatureInvalid" ->
                "阿里云盘设备会话校验失败，请重新登录"
            "UserNotAllowedAccessDrive", "ForbiddenNoPermission.File" ->
                "阿里云盘授权无效或无访问权限"
            "ParamFlowException", "TooManyRequests", "RequestFrequencyLimit" ->
                "请求过于频繁，请稍后重试"
            else -> when {
                httpCode == 401 -> "阿里云盘登录已失效，请重新登录"
                httpCode == 429 -> "请求过于频繁，请稍后重试"
                rawMessage.isNotBlank() -> "$defaultError：$rawMessage"
                httpCode >= 400 -> "$defaultError（HTTP $httpCode）"
                else -> defaultError
            }
        }
    }
}
