package com.yunx.app.data.repository

import com.yunx.app.data.network.PikPakApi
import com.yunx.app.data.network.PikPakConstants
import com.yunx.app.data.network.ShareLinkParser
import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareSession
import com.yunx.app.util.Log
import kotlinx.coroutines.delay
import java.util.UUID

/**
 * PikPak 分享解析仓库：
 * - createSession：调用 /drive/v1/share 校验提取码并缓存 pass_code_token 到 [ShareSession.stoken]
 * - listFiles：根目录走 /drive/v1/share，子目录走 /drive/v1/share/detail，自动翻页
 * - getShareDownloadLink：若分享项本身自带直链（暂存于 fidToken）则直接用；
 *   否则在个人盘建临时目录 → restore 转存 → 轮询任务完成 → 取直链 → 下载完清理临时目录
 */
class PikPakResolveRepository(
    private val api: PikPakApi,
    private val tokenProvider: suspend () -> String? = { null },
    private val deviceIdProvider: () -> String? = { null }
) : ShareResolveRepository {

    override suspend fun createSession(link: String, pwd: String?, cookie: String): Result<ShareSession> {
        val parsed = ShareLinkParser.parse(link)
            ?: return Result.failure(IllegalArgumentException("无法识别 PikPak 分享链接"))
        return runCatching {
            val token = cookie.ifBlank { tokenProvider().orEmpty() }
            val dev = deviceIdProvider().orEmpty()
            val passCode = pwd?.takeIf { it.isNotBlank() } ?: parsed.pwd.orEmpty()
            val page = api.getShare(
                shareId = parsed.shareId,
                passCode = passCode,
                accessToken = token,
                deviceId = dev
            )
            ShareSession(
                shareId = parsed.shareId,
                stoken = page.passCodeToken,
                title = page.title.ifBlank { "PikPak 分享" }
            )
        }
    }

    override suspend fun listFiles(session: ShareSession, dirFid: String, cookie: String): Result<List<ShareFile>> =
        runCatching {
            val token = cookie.ifBlank { tokenProvider().orEmpty() }
            val dev = deviceIdProvider().orEmpty()
            val all = mutableListOf<ShareFile>()
            val seen = mutableSetOf<String>()
            var pageToken = ""
            var pages = 0
            do {
                val page = if (dirFid.isBlank() || dirFid == "0") {
                    api.getShare(
                        shareId = session.shareId,
                        accessToken = token,
                        deviceId = dev,
                        pageToken = pageToken
                    )
                } else {
                    api.getShareDetail(
                        shareId = session.shareId,
                        parentId = dirFid,
                        passCodeToken = session.stoken,
                        accessToken = token,
                        deviceId = dev,
                        pageToken = pageToken
                    )
                }
                page.files.forEach { if (seen.add(it.fid)) all.add(it) }
                pageToken = page.nextPageToken
                pages++
            } while (pageToken.isNotBlank() && pages < 500)
            all
        }

    override suspend fun ensureTempDir(cookie: String): Result<String> = runCatching {
        val token = cookie.ifBlank { tokenProvider().orEmpty() }
        if (token.isBlank()) throw IllegalStateException("请先登录 PikPak 云盘")
        api.createDir(token, deviceIdProvider().orEmpty(), "", "${PikPakConstants.TEMP_DIR_PREFIX}${UUID.randomUUID().toString().take(8)}")
    }

    override suspend fun transferFile(
        session: ShareSession,
        file: ShareFile,
        toDirFid: String,
        cookie: String,
        skipSpaceCheck: Boolean
    ): Result<String> = runCatching {
        val token = cookie.ifBlank { tokenProvider().orEmpty() }
        if (token.isBlank()) throw IllegalStateException("请先登录 PikPak 云盘")
        val dev = deviceIdProvider().orEmpty()
        val restore = api.restoreShare(
            accessToken = token,
            deviceId = dev,
            shareId = session.shareId,
            passCodeToken = session.stoken,
            fileIds = listOf(file.fid),
            parentId = toDirFid
        )
        if (restore.taskId.isNotBlank()) waitTaskDone(token, dev, restore.taskId)
        restore.targetFolderId.ifBlank { toDirFid }
    }

    override suspend fun getDownloadLink(fid: String, cookie: String): Result<DownloadLink> = runCatching {
        val token = cookie.ifBlank { tokenProvider().orEmpty() }
        if (token.isBlank()) throw IllegalStateException("请先登录 PikPak 云盘")
        api.getDownloadLink(token, deviceIdProvider().orEmpty(), fid)
    }

    override suspend fun getShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
        cookie: String,
        skipSpaceCheck: Boolean
    ): Result<DownloadLink> = runCatching {
        // 如果分享响应直接带回了有效直链，直接返回，免转存
        if (file.fidToken.startsWith("http")) {
            return@runCatching DownloadLink(
                fid = file.fid,
                filename = file.fname,
                downloadUrl = file.fidToken,
                size = file.fsize
            )
        }
        val token = cookie.ifBlank { tokenProvider().orEmpty() }
        if (token.isBlank()) throw IllegalStateException("请先登录 PikPak 云盘后再下载")
        val dev = deviceIdProvider().orEmpty()
        val t0 = System.currentTimeMillis()
        Log.i("YunX-PikPak", "getShareDownloadLink start: name=${file.fname} fid=${file.fid} shareId=${session.shareId}")
        try {
            val restore = api.restoreShare(
                accessToken = token,
                deviceId = dev,
                shareId = session.shareId,
                passCodeToken = session.stoken,
                fileIds = listOf(file.fid),
                parentId = ""
            )
            Log.i("YunX-PikPak", "restoreShare done: taskId=${restore.taskId} targetFolder=${restore.targetFolderId} (${System.currentTimeMillis() - t0}ms)")
            if (restore.taskId.isNotBlank()) waitTaskDone(token, dev, restore.taskId)
            val searchFolderId = restore.targetFolderId
            if (searchFolderId.isBlank()) {
                throw IllegalStateException("PikPak 转存未返回目标目录 ID")
            }
            val target = pollCopiedFile(token, dev, searchFolderId, file)
            Log.i("YunX-PikPak", "copied file found: ${target.fid} (${System.currentTimeMillis() - t0}ms)")
            val link = api.getDownloadLink(token, dev, target.fid, file.fname)
            Log.i("YunX-PikPak", "download link ok (${System.currentTimeMillis() - t0}ms)")
            // 仅把转存出来的单个文件 ID 作为 cleanupDirFid 传入，下载完成后仅清理该临时文件，不删用户的「来自共享」文件夹
            link.copy(fid = target.fid, filename = file.fname, cleanupDirFid = target.fid)
        } catch (e: Exception) {
            Log.w("YunX-PikPak", "getShareDownloadLink failed: ${e.message}")
            throw e
        }
    }

    override suspend fun cleanupTempDir(dirFid: String, cookie: String) {
        if (dirFid.isBlank()) return
        val token = cookie.ifBlank { tokenProvider().orEmpty() }
        if (token.isBlank()) return
        runCatching { api.deleteFiles(token, deviceIdProvider().orEmpty(), listOf(dirFid)) }
    }

    private suspend fun waitTaskDone(token: String, dev: String, taskId: String) {
        repeat(15) { attempt ->
            val (phase, msg) = api.getTaskPhase(token, dev, taskId)
            when (phase) {
                "PHASE_TYPE_COMPLETE" -> return
                "PHASE_TYPE_ERROR" -> throw IllegalStateException("PikPak 转存失败：${msg.ifBlank { phase }}")
            }
            delay(if (attempt < 5) 400 else 800)
        }
        Log.w("YunX-PikPak", "waitTaskDone reached max retries, checking folder anyway: $taskId")
    }

    private suspend fun pollCopiedFile(
        token: String,
        dev: String,
        folderId: String,
        source: ShareFile
    ): ShareFile {
        repeat(12) { attempt ->
            val page = api.listFiles(token, dev, folderId)
            val hit = page.files.firstOrNull { !it.isdir && it.fname == source.fname }
                ?: page.files.firstOrNull { !it.isdir }
            if (hit != null) return hit
            delay(if (attempt < 4) 400 else 700)
        }
        throw IllegalStateException("PikPak 转存超时：未在临时目录找到文件 ${source.fname}")
    }
}
