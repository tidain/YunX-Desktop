package com.yunx.app.data.repository

import com.yunx.app.data.db.PikPakAccountDao
import com.yunx.app.data.db.PikPakAccountEntity
import com.yunx.app.data.db.resolveAccountSlot
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.PikPakApi
import com.yunx.app.data.network.PikPakConstants
import com.yunx.app.data.network.PikPakTokens
import kotlinx.coroutines.flow.Flow

/**
 * PikPak 账号仓库：支持「邮箱/密码登录」与「Refresh Token 直接导入」，
 * access_token 过期时自动用 refresh_token 续期并落库。
 */
class PikPakAccountRepository(
    private val dao: PikPakAccountDao,
    private val api: PikPakApi
) {
    fun observeAccount(): Flow<PikPakAccountEntity?> = dao.observeAccount()

    @Volatile
    private var cachedDeviceId: String? = null

    @Volatile
    private var accessExpiresAt: Long = 0L

    fun cachedDeviceId(): String? = cachedDeviceId

    suspend fun getAccount(): PikPakAccountEntity? =
        dao.getAccount().also { cachedDeviceId = it?.deviceId }

    suspend fun allCredentials(): List<String> =
        dao.getAccounts().map { it.accessToken }.filter { it.isNotBlank() }

    /** 邮箱/密码登录并落库 */
    suspend fun login(
        username: String,
        password: String,
        newAccount: Boolean = false
    ): Result<PikPakAccountEntity> = runCatching {
        val existing = dao.getAccount()
        val deviceId = existing?.deviceId.orEmpty().ifBlank { PikPakConstants.newDeviceId() }
        cachedDeviceId = deviceId
        val tokens = api.signIn(username, password, deviceId)
        accessExpiresAt = expiryOf(tokens)
        val info = api.fetchAccountInfo(tokens.accessToken, deviceId)
        val slot = resolveAccountSlot(DownloadPlatform.PIKPAK, existing, newAccount)
        val entity = PikPakAccountEntity(
            id = slot.id,
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.ifBlank { existing?.refreshToken.orEmpty() },
            deviceId = deviceId,
            account = info?.email.orEmpty().ifBlank { username.trim() },
            nickname = info?.nickname.orEmpty().ifBlank { username.trim() },
            isPrimary = slot.isPrimary,
            remark = slot.remark
        )
        dao.upsert(entity)
        entity
    }

    /** 使用 Refresh Token 直接登录（规避账密登录可能触发的人机验证） */
    suspend fun loginWithRefreshToken(
        refreshToken: String,
        customDeviceId: String = "",
        newAccount: Boolean = false
    ): Result<PikPakAccountEntity> = runCatching {
        val cleanToken = refreshToken.trim()
        require(cleanToken.isNotBlank()) { "请粘贴 Refresh Token" }
        val existing = dao.getAccount()
        val deviceId = customDeviceId.trim()
            .ifBlank { existing?.deviceId.orEmpty() }
            .ifBlank { PikPakConstants.newDeviceId() }
        cachedDeviceId = deviceId
        val tokens = api.refreshToken(cleanToken, deviceId)
            ?: throw IllegalStateException("Refresh Token 无效或已过期（请确认网络代理已开启）")
        accessExpiresAt = expiryOf(tokens)
        val info = api.fetchAccountInfo(tokens.accessToken, deviceId)
        val slot = resolveAccountSlot(DownloadPlatform.PIKPAK, existing, newAccount)
        val entity = PikPakAccountEntity(
            id = slot.id,
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.ifBlank { cleanToken },
            deviceId = deviceId,
            account = info?.email.orEmpty(),
            nickname = info?.nickname.orEmpty().ifBlank { "PikPak 用户" },
            isPrimary = slot.isPrimary,
            remark = slot.remark
        )
        dao.upsert(entity)
        entity
    }

    /** 从 JCEF 网页登录提取到的 access_token / refresh_token / device_id 落库 */
    suspend fun saveFromWeb(
        accessToken: String,
        refreshToken: String,
        deviceId: String = "",
        newAccount: Boolean = false
    ): Result<PikPakAccountEntity> = runCatching {
        val cleanAccess = accessToken.trim()
        val cleanRefresh = refreshToken.trim()
        if (cleanAccess.isBlank() && cleanRefresh.isNotBlank()) {
            return@runCatching loginWithRefreshToken(cleanRefresh, deviceId, newAccount).getOrThrow()
        }
        require(cleanAccess.isNotBlank()) { "未获取到有效登录凭证" }
        val existing = dao.getAccount()
        val dev = deviceId.trim().ifBlank { existing?.deviceId.orEmpty() }.ifBlank { PikPakConstants.newDeviceId() }
        cachedDeviceId = dev
        val info = api.fetchAccountInfo(cleanAccess, dev)
        val slot = resolveAccountSlot(DownloadPlatform.PIKPAK, existing, newAccount)
        val entity = PikPakAccountEntity(
            id = slot.id,
            accessToken = cleanAccess,
            refreshToken = cleanRefresh.ifBlank { existing?.refreshToken.orEmpty() },
            deviceId = dev,
            account = info?.email.orEmpty(),
            nickname = info?.nickname.orEmpty().ifBlank { "PikPak 用户" },
            isPrimary = slot.isPrimary,
            remark = slot.remark
        )
        dao.upsert(entity)
        entity
    }

    /** 获取有效 access_token（临近或已过期时自动用 refresh_token 续期并落库） */
    suspend fun ensureAccessToken(): String? {
        val acc = dao.getAccount() ?: return null
        cachedDeviceId = acc.deviceId
        val now = System.currentTimeMillis()
        if (acc.accessToken.isNotBlank() && accessExpiresAt > now + 60_000L) return acc.accessToken
        if (acc.refreshToken.isBlank()) return acc.accessToken.takeIf { it.isNotBlank() }
        val refreshed = api.refreshToken(acc.refreshToken, acc.deviceId.ifBlank { PikPakConstants.newDeviceId() })
            ?: return acc.accessToken.takeIf { it.isNotBlank() }
        accessExpiresAt = expiryOf(refreshed)
        dao.upsert(
            acc.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken.ifBlank { acc.refreshToken },
                updatedAt = now
            )
        )
        return refreshed.accessToken
    }

    /** 供 [PikPakApi.refreshTokenProvider] 在 401 时调用并写回数据库 */
    suspend fun refreshForApi(deviceId: String): PikPakTokens? {
        val acc = dao.getAccount() ?: return null
        val refreshed = api.refreshToken(acc.refreshToken, deviceId.ifBlank { acc.deviceId }) ?: return null
        accessExpiresAt = expiryOf(refreshed)
        dao.upsert(
            acc.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken.ifBlank { acc.refreshToken },
                updatedAt = System.currentTimeMillis()
            )
        )
        return refreshed
    }

    suspend fun logout() {
        cachedDeviceId = null
        accessExpiresAt = 0L
        dao.clear()
    }

    private fun expiryOf(tokens: PikPakTokens): Long =
        if (tokens.expiresIn > 0) System.currentTimeMillis() + tokens.expiresIn * 1000L else 0L
}
