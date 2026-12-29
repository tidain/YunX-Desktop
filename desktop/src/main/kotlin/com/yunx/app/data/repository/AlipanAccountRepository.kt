package com.yunx.app.data.repository

import com.yunx.app.data.db.AlipanAccountDao
import com.yunx.app.data.db.AlipanAccountEntity
import com.yunx.app.data.db.resolveAccountSlot
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.AlipanApi
import com.yunx.app.data.network.AlipanApiException
import com.yunx.app.data.network.AlipanConstants
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 阿里云盘账号仓库：
 * - 支持网页登录自动捕获 `localStorage.token` JSON 或手动导入 `refresh_token` / `access_token`；
 * - 自动校验并补全 `userId`、`nickname`、`defaultDriveId`、`resourceDriveId`；
 * - 支持多账号独立行存储（按 `userId` 分配行 ID，不覆盖已有账号）与自动续期旋转 `refresh_token`。
 */
class AlipanAccountRepository(
    private val dao: AlipanAccountDao,
    private val api: AlipanApi
) {
    private val refreshMutex = Mutex()
    /** 记录已尝试补全 resourceDriveId 的账号版本，避免单盘账号每次请求都重复补查。 */
    private val driveBackfillAttempted = ConcurrentHashMap.newKeySet<String>()

    fun observeAccount(): Flow<AlipanAccountEntity?> = dao.observeAccount()

    fun observeAccounts(): Flow<List<AlipanAccountEntity>> = dao.observeAccounts()

    suspend fun getAccount(): AlipanAccountEntity? = dao.getAccount()

    suspend fun getAccounts(): List<AlipanAccountEntity> = dao.getAccounts()

    /**
     * 解析用户输入（refresh_token / localStorage token JSON / access_token），校验并保存账号。
     * [newAccount] 为 true 时按项目多账号约定新增独立非主账号行；为 false 时覆盖当前主账号（或同 userId 已有账号行）。
     */
    suspend fun loginWithInput(rawInput: String, newAccount: Boolean = false): Result<AlipanAccountEntity> = runCatching {
        val parsed = parseCredentialInput(rawInput)
        var accessToken = parsed.accessToken
        var refreshToken = parsed.refreshToken
        var userId = parsed.userId
        var nickname = parsed.nickname
        var defaultDriveId = parsed.defaultDriveId
        var resourceDriveId = parsed.resourceDriveId

        if (refreshToken.isNotBlank()) {
            val refreshed = api.refreshToken(refreshToken)
            accessToken = refreshed.accessToken
            refreshToken = refreshed.refreshToken
            if (refreshed.userId.isNotBlank()) userId = refreshed.userId
            if (refreshed.nickname.isNotBlank()) nickname = refreshed.nickname
            if (refreshed.defaultDriveId.isNotBlank()) defaultDriveId = refreshed.defaultDriveId
            if (refreshed.resourceDriveId.isNotBlank()) resourceDriveId = refreshed.resourceDriveId
        }
        if (accessToken.isBlank()) {
            throw IllegalArgumentException("请输入有效的阿里云盘 Refresh Token 或登录 JSON")
        }
        if (defaultDriveId.isBlank() || resourceDriveId.isBlank() || userId.isBlank() || nickname.isBlank()) {
            val info = api.getUserInfo(accessToken)
            if (userId.isBlank()) userId = info.userId
            if (nickname.isBlank()) nickname = info.nickname
            if (defaultDriveId.isBlank()) defaultDriveId = info.defaultDriveId.ifBlank { info.backupDriveId }
            if (resourceDriveId.isBlank()) resourceDriveId = info.resourceDriveId
        }
        val existingAccounts = dao.getAccounts()
        val primaryExisting = existingAccounts.firstOrNull { it.isPrimary } ?: existingAccounts.firstOrNull()
        val matchedExisting = if (!newAccount && userId.isNotBlank()) {
            existingAccounts.firstOrNull { it.userId == userId }
        } else {
            null
        }
        // 复用项目统一多账号槽位规则：日常登录覆盖现有主账号保留 id/主标记/备注；添加账号使用新非主槽位
        val slot = if (matchedExisting != null) {
            resolveAccountSlot(DownloadPlatform.ALIPAN, matchedExisting, newAccount = false)
        } else {
            resolveAccountSlot(DownloadPlatform.ALIPAN, primaryExisting, newAccount)
        }
        val entity = AlipanAccountEntity(
            id = slot.id,
            accessToken = accessToken,
            refreshToken = refreshToken,
            defaultDriveId = defaultDriveId,
            resourceDriveId = resourceDriveId,
            userId = userId,
            nickname = nickname.ifBlank { "阿里云盘用户" },
            updatedAt = System.currentTimeMillis(),
            isPrimary = slot.isPrimary,
            remark = slot.remark
        )
        dao.upsert(entity)
        entity
    }

    /** 获取当前可用主账号；过期自动静默续期，旧账号缺少 `resourceDriveId` 时自动补全并落库。 */
    suspend fun ensureValidAccount(): Result<AlipanAccountEntity> = runCatching {
        val current = dao.getAccount() ?: throw IllegalStateException("请先登录阿里云盘账号")
        val age = System.currentTimeMillis() - current.updatedAt
        val needRefresh = current.refreshToken.isNotBlank() &&
            (current.accessToken.isBlank() || age >= AlipanConstants.TOKEN_REFRESH_INTERVAL_MS)
        val valid = if (needRefresh) refreshAccountLocked(current) else current
        backfillDriveIdsIfNeeded(valid)
    }

    /** 强制刷新主账号令牌（遇到 `AccessTokenInvalid` / 401 时调用）。 */
    suspend fun refreshActiveAccount(): Result<AlipanAccountEntity> = runCatching {
        val current = dao.getAccount() ?: throw IllegalStateException("请先登录阿里云盘账号")
        refreshAccountLocked(current)
    }

    /** 在有效登录态下执行操作；遇到令牌失效且具备 `refreshToken` 时自动刷新并重试一次。 */
    suspend fun <T> withFreshAccount(block: suspend (AlipanAccountEntity) -> T): Result<T> = runCatching {
        val acc = ensureValidAccount().getOrThrow()
        try {
            block(acc)
        } catch (e: AlipanApiException) {
            if ((e.code == "AccessTokenInvalid" || e.code == "AccessTokenExpired" || e.code == "HTTP_401") &&
                acc.refreshToken.isNotBlank()
            ) {
                val refreshed = refreshAccountLocked(acc)
                block(refreshed)
            } else {
                throw e
            }
        }
    }

    /** 返回当前可用的主账号 accessToken（过期时自动续期，未登录返回 null）。 */
    suspend fun ensureAccessToken(): String? =
        ensureValidAccount().getOrNull()?.accessToken?.takeIf { it.isNotBlank() }

    /** 返回全部已登录账号的 accessToken（主账号优先，供多账号下载轮换 C1 使用）。 */
    suspend fun allCredentials(): List<String> =
        dao.getAccounts().mapNotNull { it.accessToken.takeIf(String::isNotBlank) }

    /** 获取账号的默认操作空间 ID（优先资源库，其次备份盘）。 */
    fun activeDriveId(account: AlipanAccountEntity): String =
        account.resourceDriveId.ifBlank { account.defaultDriveId }

    /**
     * 对历史已入库但缺少 `resourceDriveId` / `defaultDriveId` / `userId` 的账号自动补全并回写数据库，
     * 解决老版本只拿到备份盘 ID 导致「资源库显示为空」的问题，用户无需退出重登。
     */
    private suspend fun backfillDriveIdsIfNeeded(account: AlipanAccountEntity): AlipanAccountEntity {
        if (account.accessToken.isBlank()) return account
        if (account.resourceDriveId.isNotBlank() && account.defaultDriveId.isNotBlank() && account.userId.isNotBlank()) {
            return account
        }
        val attemptKey = "${account.id}:${account.updatedAt}"
        if (attemptKey in driveBackfillAttempted) return account
        return refreshMutex.withLock {
            val latest = dao.getAccounts().firstOrNull { it.id == account.id } ?: account
            if (latest.resourceDriveId.isNotBlank() && latest.defaultDriveId.isNotBlank() && latest.userId.isNotBlank()) {
                return@withLock latest
            }
            val latestKey = "${latest.id}:${latest.updatedAt}"
            if (latestKey in driveBackfillAttempted) return@withLock latest
            // 仅在接口成功响应后才记录本次尝试：瞬时网络失败允许下次调用重试；成功但账号本身无资源库则不再重复请求
            val info = runCatching { api.getUserInfo(latest.accessToken) }.getOrNull() ?: return@withLock latest
            driveBackfillAttempted.add(latestKey)
            val mergedDefault = latest.defaultDriveId.ifBlank { info.defaultDriveId.ifBlank { info.backupDriveId } }
            val mergedResource = latest.resourceDriveId.ifBlank { info.resourceDriveId }
            val mergedUserId = latest.userId.ifBlank { info.userId }
            val mergedNickname = if (latest.nickname.isBlank() || latest.nickname == "阿里云盘用户") {
                info.nickname.ifBlank { latest.nickname }
            } else {
                latest.nickname
            }
            if (mergedDefault == latest.defaultDriveId &&
                mergedResource == latest.resourceDriveId &&
                mergedUserId == latest.userId &&
                mergedNickname == latest.nickname
            ) {
                return@withLock latest
            }
            val patched = latest.copy(
                defaultDriveId = mergedDefault,
                resourceDriveId = mergedResource,
                userId = mergedUserId,
                nickname = mergedNickname.ifBlank { "阿里云盘用户" }
            )
            dao.upsert(patched)
            patched
        }
    }

    suspend fun logout() {
        dao.clear()
    }

    private suspend fun refreshAccountLocked(target: AlipanAccountEntity): AlipanAccountEntity =
        refreshMutex.withLock {
            val latest = dao.getAccounts().firstOrNull { it.id == target.id } ?: target
            if (latest.updatedAt > target.updatedAt && latest.accessToken != target.accessToken && latest.accessToken.isNotBlank()) {
                return@withLock latest
            }
            if (latest.refreshToken.isBlank()) {
                throw AlipanApiException("阿里云盘登录已失效，请重新登录", code = "AccessTokenInvalid")
            }
            val refreshed = api.refreshToken(latest.refreshToken)
            var defaultDrive = refreshed.defaultDriveId.ifBlank { latest.defaultDriveId }
            var resourceDrive = refreshed.resourceDriveId.ifBlank { latest.resourceDriveId }
            var userId = refreshed.userId.ifBlank { latest.userId }
            var nickname = refreshed.nickname.ifBlank { latest.nickname }
            if (defaultDrive.isBlank() || resourceDrive.isBlank() || userId.isBlank()) {
                runCatching { api.getUserInfo(refreshed.accessToken) }.getOrNull()?.let { info ->
                    if (userId.isBlank()) userId = info.userId
                    if (nickname.isBlank()) nickname = info.nickname
                    if (defaultDrive.isBlank()) defaultDrive = info.defaultDriveId.ifBlank { info.backupDriveId }
                    if (resourceDrive.isBlank()) resourceDrive = info.resourceDriveId
                }
            }
            val updated = latest.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken,
                defaultDriveId = defaultDrive,
                resourceDriveId = resourceDrive,
                userId = userId,
                nickname = nickname.ifBlank { "阿里云盘用户" },
                updatedAt = System.currentTimeMillis()
            )
            dao.upsert(updated)
            updated
        }

    internal data class ParsedCredential(
        val accessToken: String = "",
        val refreshToken: String = "",
        val userId: String = "",
        val nickname: String = "",
        val defaultDriveId: String = "",
        val resourceDriveId: String = ""
    )

    internal companion object {
        /** 支持粘贴纯 refresh_token、JWT access_token 或浏览器 localStorage["token"] 完整 JSON。 */
        internal fun parseCredentialInput(rawInput: String): ParsedCredential {
            val trimmed = rawInput.trim().trim('"', '\'')
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("请输入阿里云盘 Refresh Token 或登录凭证 JSON")
            }
            if (trimmed.startsWith("{")) {
                val json = runCatching { JSONObject(trimmed) }.getOrElse {
                    throw IllegalArgumentException("JSON 凭证格式不正确")
                }
                return ParsedCredential(
                    accessToken = json.optString("access_token", "").trim()
                        .ifEmpty { json.optString("accessToken", "").trim() },
                    refreshToken = json.optString("refresh_token", "").trim()
                        .ifEmpty { json.optString("refreshToken", "").trim() },
                    userId = json.optString("user_id", "").trim()
                        .ifEmpty { json.optString("userId", "").trim() },
                    nickname = json.optString("nick_name", "").trim()
                        .ifEmpty { json.optString("user_name", "").trim() }
                        .ifEmpty { json.optString("nickname", "").trim() },
                    defaultDriveId = json.optString("default_drive_id", "").trim()
                        .ifEmpty { json.optString("defaultDriveId", "").trim() },
                    resourceDriveId = json.optString("resource_drive_id", "").trim()
                        .ifEmpty { json.optString("resourceDriveId", "").trim() }
                )
            }
            val noBearer = trimmed.removePrefix("Bearer ").removePrefix("bearer ").trim()
            // JWT 形态（三段点分且以 eyJ 开头）视为 access_token，其余默认视为 refresh_token
            return if (noBearer.startsWith("eyJ") && noBearer.count { it == '.' } == 2) {
                ParsedCredential(accessToken = noBearer)
            } else {
                ParsedCredential(refreshToken = noBearer)
            }
        }
    }
}
