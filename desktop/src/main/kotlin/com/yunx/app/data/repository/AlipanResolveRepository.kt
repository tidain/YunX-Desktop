package com.yunx.app.data.repository

import com.yunx.app.data.network.AlipanApi
import com.yunx.app.data.network.AlipanApiException
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.data.network.ShareLinkParser
import com.yunx.app.data.network.SharePlatform
import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareSession
import java.util.concurrent.ConcurrentHashMap

/**
 * 阿里云盘分享解析与转存下载仓库。
 *
 * 完整对齐 [ShareResolveRepository] 契约：
 * 1. [createSession]：免登录解析链接与提取码 → 换取 `x-share-token`；
 * 2. [listFiles]：按游标自动翻页列举分享目录（兼容 `/folder/{folderId}` 深链）；
 * 3. [ensureTempDir] / [transferFile]：在个人盘创建/复用临时目录并调用 `v3/batch /file/copy` 转存；
 * 4. [getShareDownloadLink]：优先调用 `get_share_link_download_url` 直接取链，若接口受限则自动回退
 *    「转存至 `.yunx_temp` → 取个人盘下载直链 `v2/file/get_download_url` → 返回 `cleanupDirFid` 待清理」，
 *    并在令牌过期时自动续期重试。
 */
class AlipanResolveRepository(
    private val api: AlipanApi,
    private val accountRepository: AlipanAccountRepository? = null
) : ShareResolveRepository {

    /** 记录带 `/folder/{folderId}` 分享链接的初始目录，供根目录列举时自动定位。 */
    private val initialFolderIds = ConcurrentHashMap<String, String>()

    override suspend fun createSession(link: String, pwd: String?, cookie: String): Result<ShareSession> {
        val parsed = ShareLinkParser.parse(link)
        if (parsed == null || parsed.platform != SharePlatform.ALIPAN) {
            return Result.failure(IllegalArgumentException("无法识别阿里云盘分享链接"))
        }
        return runCatching {
            val sharePwd = pwd?.trim()?.takeIf { it.isNotEmpty() } ?: parsed.pwd?.trim().orEmpty()
            val info = api.getShareByAnonymous(parsed.shareId)
            if (info.hasPwd && sharePwd.isEmpty()) {
                throw AlipanApiException(
                    "此阿里云盘分享需要提取码，请输入提取码后重试",
                    code = "SharePwdRequired"
                )
            }
            val token = api.getShareToken(parsed.shareId, sharePwd)
            val folderId = AlipanConstants.extractFolderId(link)
            if (folderId != null) {
                initialFolderIds[parsed.shareId] = folderId
            } else {
                initialFolderIds.remove(parsed.shareId)
            }
            val title = info.resolvedTitle.ifBlank { "阿里云盘分享" }
            ShareSession(shareId = parsed.shareId, stoken = token.shareToken, title = title)
        }
    }

    override suspend fun listFiles(session: ShareSession, dirFid: String, cookie: String): Result<List<ShareFile>> =
        runCatching {
            val trimmedDir = dirFid.trim()
            val targetDir = if (trimmedDir.isEmpty() || trimmedDir == AlipanConstants.ROOT_PARENT_ID) {
                initialFolderIds[session.shareId] ?: AlipanConstants.ROOT_PARENT_ID
            } else {
                trimmedDir
            }
            api.listAllShareFiles(
                shareId = session.shareId,
                shareToken = session.stoken,
                parentFileId = targetDir
            )
        }

    override suspend fun ensureTempDir(cookie: String): Result<String> = runWithAuth(cookie) { auth ->
        val rootItems = api.listPersonalFiles(
            accessToken = auth.accessToken,
            driveId = auth.driveId,
            parentFileId = AlipanConstants.ROOT_PARENT_ID,
            userId = auth.userId,
            refreshToken = auth.refreshToken
        )
        val existing = rootItems.firstOrNull { it.isdir && it.fname == AlipanConstants.TEMP_DIR_NAME }
        if (existing != null && existing.fid.isNotBlank()) {
            existing.fid
        } else {
            api.createFolder(
                accessToken = auth.accessToken,
                driveId = auth.driveId,
                parentFileId = AlipanConstants.ROOT_PARENT_ID,
                name = AlipanConstants.TEMP_DIR_NAME,
                checkNameMode = "refuse",
                userId = auth.userId,
                refreshToken = auth.refreshToken
            )
        }
    }

    override suspend fun transferFile(
        session: ShareSession,
        file: ShareFile,
        toDirFid: String,
        cookie: String,
        skipSpaceCheck: Boolean
    ): Result<String> = runWithAuth(cookie) { auth ->
        val savedIds = api.saveShareFiles(
            accessToken = auth.accessToken,
            shareId = session.shareId,
            shareToken = session.stoken,
            fileIds = listOf(file.fid),
            toDriveId = auth.driveId,
            toParentFileId = toDirFid.ifBlank { AlipanConstants.ROOT_PARENT_ID },
            autoRename = true,
            userId = auth.userId,
            refreshToken = auth.refreshToken
        )
        savedIds.firstOrNull() ?: throw AlipanApiException("转存成功但未返回新文件 ID", code = "EmptyFileId")
    }

    /** 批量转存分享文件到指定个人目录（供转存弹窗使用）。 */
    suspend fun saveFilesToDrive(
        session: ShareSession,
        fileIds: List<String>,
        toDirFid: String
    ): Result<List<String>> = runWithAuth("") { auth ->
        api.saveShareFiles(
            accessToken = auth.accessToken,
            shareId = session.shareId,
            shareToken = session.stoken,
            fileIds = fileIds,
            toDriveId = auth.driveId,
            toParentFileId = toDirFid.ifBlank { AlipanConstants.ROOT_PARENT_ID },
            autoRename = true,
            userId = auth.userId,
            refreshToken = auth.refreshToken
        )
    }

    override suspend fun getDownloadLink(fid: String, cookie: String): Result<DownloadLink> =
        runWithAuth(cookie) { auth ->
            api.getPersonalDownloadLink(
                accessToken = auth.accessToken,
                driveId = auth.driveId,
                file = ShareFile(fid = fid, fname = "", fsize = 0L, isdir = false, pdirFid = "", fidToken = ""),
                userId = auth.userId,
                refreshToken = auth.refreshToken
            )
        }

    override suspend fun getShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
        cookie: String,
        skipSpaceCheck: Boolean
    ): Result<DownloadLink> = runCatching {
        if (accountRepository == null) {
            if (cookie.isBlank()) {
                throw IllegalStateException("请先到「网盘」页登录阿里云盘账号后再下载")
            }
            return@runCatching api.getShareDownloadLink(
                shareId = session.shareId,
                shareToken = session.stoken,
                file = file,
                accessToken = cookie
            )
        }
        accountRepository.withFreshAccount { account ->
            val driveId = accountRepository.activeDriveId(account)
            // 优先尝试直接取分享下载直链（无需占用个人盘空间）
            val direct = runCatching {
                api.getShareDownloadLink(
                    shareId = session.shareId,
                    shareToken = session.stoken,
                    file = file,
                    accessToken = account.accessToken,
                    userId = account.userId,
                    refreshToken = account.refreshToken
                )
            }.getOrElse { err ->
                // 令牌失效直接上抛给 withFreshAccount 触发自动刷新重试
                if (err is AlipanApiException &&
                    (err.code == "AccessTokenInvalid" || err.code == "AccessTokenExpired" || err.code == "HTTP_401")
                ) {
                    throw err
                }
                null
            }
            if (direct != null) return@withFreshAccount direct

            // 回退路径：转存到个人盘临时目录 `.yunx_temp` 再取个人盘直链，并记录 cleanupDirFid 供下载完成后自动清理
            val tempDirId = ensureTempDirInternal(account.accessToken, driveId, account.userId, account.refreshToken)
            val savedIds = api.saveShareFiles(
                accessToken = account.accessToken,
                shareId = session.shareId,
                shareToken = session.stoken,
                fileIds = listOf(file.fid),
                toDriveId = driveId,
                toParentFileId = tempDirId,
                autoRename = true,
                userId = account.userId,
                refreshToken = account.refreshToken
            )
            val savedFid = savedIds.firstOrNull()
                ?: throw AlipanApiException("临时转存未返回文件 ID，无法获取下载直链", code = "EmptyFileId")
            val personalLink = try {
                api.getPersonalDownloadLink(
                    accessToken = account.accessToken,
                    driveId = driveId,
                    file = file.copy(fid = savedFid),
                    userId = account.userId,
                    refreshToken = account.refreshToken
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // 取个人盘直链失败时立即清理刚转存的临时文件，避免残留到 .yunx_temp
                runCatching {
                    api.deleteFiles(
                        accessToken = account.accessToken,
                        driveId = driveId,
                        fileIds = listOf(savedFid),
                        userId = account.userId,
                        refreshToken = account.refreshToken
                    )
                }
                throw e
            }
            personalLink.copy(cleanupDirFid = savedFid)
        }.getOrThrow()
    }

    /** 下载完成/取消后自动清理临时转存文件（由 ResolveViewModel 通过 cleanupDirFid 回调）。 */
    override suspend fun cleanupTempDir(dirFid: String, cookie: String) {
        if (dirFid.isBlank()) return
        if (accountRepository != null) {
            deleteTempFile(dirFid)
        } else if (cookie.isNotBlank()) {
            runCatching {
                val info = api.getUserInfo(cookie)
                val driveId = info.preferredDriveId
                if (driveId.isNotBlank()) {
                    api.deleteFiles(cookie, driveId, listOf(dirFid), userId = info.userId)
                }
            }
        }
    }

    /** 删除个人盘中临时转存的单个文件（供下载完成/取消后清理）。 */
    suspend fun deleteTempFile(fileId: String) {
        if (fileId.isBlank()) return
        val repo = accountRepository ?: return
        repo.withFreshAccount { account ->
            val driveId = repo.activeDriveId(account)
            if (driveId.isNotBlank()) {
                api.deleteFiles(
                    accessToken = account.accessToken,
                    driveId = driveId,
                    fileIds = listOf(fileId),
                    userId = account.userId,
                    refreshToken = account.refreshToken
                )
            }
        }
    }

    override suspend fun getGuestShareDownloadLink(
        session: ShareSession,
        file: ShareFile
    ): Result<DownloadLink> = Result.failure(
        IllegalStateException("下载需要先登录阿里云盘（未登录仅能浏览文件列表）")
    )

    private data class AuthContext(
        val accessToken: String,
        val driveId: String,
        val userId: String,
        val refreshToken: String
    )

    private suspend fun <T> runWithAuth(cookie: String, block: suspend (AuthContext) -> T): Result<T> {
        val repo = accountRepository
        if (repo != null) {
            return repo.withFreshAccount { acc ->
                val driveId = repo.activeDriveId(acc)
                if (driveId.isBlank()) {
                    throw AlipanApiException("未获取到阿里云盘空间 ID，请重新登录", code = "EmptyDriveId")
                }
                block(AuthContext(acc.accessToken, driveId, acc.userId, acc.refreshToken))
            }
        }
        return runCatching {
            if (cookie.isBlank()) {
                throw IllegalStateException("请先登录阿里云盘账号")
            }
            val info = api.getUserInfo(cookie)
            block(AuthContext(cookie, info.preferredDriveId, info.userId, ""))
        }
    }

    private suspend fun ensureTempDirInternal(
        accessToken: String,
        driveId: String,
        userId: String,
        refreshToken: String
    ): String {
        val rootItems = api.listPersonalFiles(
            accessToken = accessToken,
            driveId = driveId,
            parentFileId = AlipanConstants.ROOT_PARENT_ID,
            userId = userId,
            refreshToken = refreshToken
        )
        val existing = rootItems.firstOrNull { it.isdir && it.fname == AlipanConstants.TEMP_DIR_NAME }
        if (existing != null && existing.fid.isNotBlank()) return existing.fid
        return api.createFolder(
            accessToken = accessToken,
            driveId = driveId,
            parentFileId = AlipanConstants.ROOT_PARENT_ID,
            name = AlipanConstants.TEMP_DIR_NAME,
            checkNameMode = "refuse",
            userId = userId,
            refreshToken = refreshToken
        )
    }
}
