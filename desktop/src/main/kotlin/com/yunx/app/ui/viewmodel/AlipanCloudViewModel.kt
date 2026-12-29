package com.yunx.app.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.yunx.app.data.download.DownloadManager
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.AlipanApi
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.data.network.model.QuotaInfo
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareInfo
import com.yunx.app.data.network.model.ShareSession
import com.yunx.app.data.repository.AlipanAccountRepository
import com.yunx.app.data.repository.AlipanResolveRepository
import com.yunx.app.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass

/**
 * 阿里云盘个人网盘 ViewModel：
 * 目录浏览、搜索、空间容量、新建文件夹、重命名、移动、移入回收站、创建分享链接、
 * 分享转存（配合 [AlipanSaveSheet]）、个人盘文件/文件夹单选与批量下载。
 */
class AlipanCloudViewModel(
    private val api: AlipanApi,
    private val accountRepository: AlipanAccountRepository,
    private val resolveRepository: AlipanResolveRepository,
    private val downloadManager: DownloadManager
) : ViewModel() {

    data class Breadcrumb(val fid: String, val name: String)

    /** 切换网盘空间：资源库（默认，分享转存与常规文件所在） / 备份盘（原默认空间）。 */
    enum class DriveSpace(val label: String) {
        RESOURCE("资源库"),
        BACKUP("备份盘")
    }

    var driveSpace by mutableStateOf(DriveSpace.RESOURCE)
        private set

    var files by mutableStateOf<List<ShareFile>>(emptyList())
        private set

    var loading by mutableStateOf(false)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    var quota by mutableStateOf<QuotaInfo?>(null)
        private set

    var breadcrumbs by mutableStateOf(listOf(Breadcrumb(AlipanConstants.ROOT_PARENT_ID, "阿里云盘")))
        private set

    var searchKeyword by mutableStateOf("")
        private set

    var isSearching by mutableStateOf(false)
        private set

    var operating by mutableStateOf(false)
        private set

    var message by mutableStateOf<String?>(null)
        private set

    var shareResult by mutableStateOf<ShareInfo?>(null)
        private set

    /** 当前目录 ID（`root` 为根目录） */
    val currentDirFid: String get() = breadcrumbs.last().fid

    private fun downloadHeaders(referer: String = ""): Map<String, String> = mapOf(
        "User-Agent" to AlipanConstants.WEB_UA,
        "Referer" to referer.ifBlank { AlipanConstants.DOWNLOAD_REFERER_PRIMARY }
    )

    fun consumeMessage() {
        message = null
    }

    fun dismissShareResult() {
        shareResult = null
    }

    private fun resolveDriveId(account: com.yunx.app.data.db.AlipanAccountEntity): String =
        when (driveSpace) {
            DriveSpace.RESOURCE -> account.resourceDriveId.ifBlank { account.defaultDriveId }
            DriveSpace.BACKUP -> account.defaultDriveId.ifBlank { account.resourceDriveId }
        }

    /** 切换资源库 / 备份盘并重新加载根目录。 */
    fun switchDriveSpace(space: DriveSpace) {
        if (driveSpace == space) return
        driveSpace = space
        searchKeyword = ""
        isSearching = false
        files = emptyList()
        breadcrumbs = listOf(Breadcrumb(AlipanConstants.ROOT_PARENT_ID, "阿里云盘"))
        loadDir(AlipanConstants.ROOT_PARENT_ID)
    }

    /** 首次加载或刷新当前目录 + 空间容量。 */
    fun loadInitial() {
        loadQuota()
        loadDir(currentDirFid)
    }

    fun loadQuota() {
        viewModelScope.launch {
            accountRepository.withFreshAccount { acc ->
                api.getQuota(acc.accessToken, acc.userId, acc.refreshToken)
            }.onSuccess { quota = it }
        }
    }

    fun loadDir(dirFid: String = currentDirFid) {
        viewModelScope.launch {
            loading = true
            error = null
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.listPersonalFiles(acc.accessToken, driveId, dirFid, acc.userId, acc.refreshToken)
            }.onSuccess { list ->
                files = list
            }.onFailure { err ->
                error = err.message ?: "加载失败"
            }
            loading = false
        }
    }

    fun enterDir(folder: ShareFile) {
        if (!folder.isdir) return
        isSearching = false
        searchKeyword = ""
        breadcrumbs = breadcrumbs + Breadcrumb(folder.fid, folder.fname)
        loadDir(folder.fid)
    }

    fun navigateToBreadcrumb(index: Int) {
        if (index < 0 || index >= breadcrumbs.size) return
        isSearching = false
        searchKeyword = ""
        breadcrumbs = breadcrumbs.take(index + 1)
        loadDir(breadcrumbs.last().fid)
    }

    fun navigateUp(): Boolean {
        if (isSearching) {
            exitSearch()
            return true
        }
        if (breadcrumbs.size <= 1) return false
        breadcrumbs = breadcrumbs.dropLast(1)
        loadDir(breadcrumbs.last().fid)
        return true
    }

    /** 全盘搜索个人文件。 */
    fun search(keyword: String) {
        val q = keyword.trim()
        if (q.isEmpty()) {
            exitSearch()
            return
        }
        searchKeyword = q
        isSearching = true
        viewModelScope.launch {
            loading = true
            error = null
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.searchPersonalFiles(acc.accessToken, driveId, q, acc.userId, acc.refreshToken)
            }.onSuccess { list ->
                files = list
            }.onFailure { err ->
                error = err.message ?: "搜索失败"
            }
            loading = false
        }
    }

    fun exitSearch() {
        isSearching = false
        searchKeyword = ""
        loadDir(currentDirFid)
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            operating = true
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.createFolder(acc.accessToken, driveId, currentDirFid, trimmed, userId = acc.userId, refreshToken = acc.refreshToken)
            }.onSuccess {
                message = "已新建文件夹「$trimmed」"
                isSearching = false
                searchKeyword = ""
                loadDir(currentDirFid)
            }.onFailure {
                message = "新建失败：${it.message}"
            }
            operating = false
        }
    }

    fun renameFile(file: ShareFile, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == file.fname) return
        viewModelScope.launch {
            operating = true
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.renameFile(acc.accessToken, driveId, file.fid, trimmed, acc.userId, acc.refreshToken)
            }.onSuccess {
                message = "已重命名为「$trimmed」"
                refreshAfterMutation()
            }.onFailure {
                message = "重命名失败：${it.message}"
            }
            operating = false
        }
    }

    fun moveFiles(targets: List<ShareFile>, toDirFid: String) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            operating = true
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.moveFiles(acc.accessToken, driveId, targets.map { it.fid }, toDirFid, acc.userId, acc.refreshToken)
            }.onSuccess {
                message = "已移动 ${targets.size} 项"
                refreshAfterMutation()
            }.onFailure {
                message = "移动失败：${it.message}"
            }
            operating = false
        }
    }

    fun deleteFiles(targets: List<ShareFile>) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            operating = true
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.trashFiles(acc.accessToken, driveId, targets.map { it.fid }, acc.userId, acc.refreshToken)
            }.onSuccess {
                message = "已移入回收站 ${targets.size} 项"
                refreshAfterMutation()
                loadQuota()
            }.onFailure {
                message = "删除失败：${it.message}"
            }
            operating = false
        }
    }

    fun createShare(targets: List<ShareFile>, title: String, expiredType: Int, passcode: String) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            operating = true
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.createShareLink(
                    accessToken = acc.accessToken,
                    driveId = driveId,
                    fileIds = targets.map { it.fid },
                    title = title,
                    expiredType = expiredType,
                    passcode = passcode,
                    userId = acc.userId,
                    refreshToken = acc.refreshToken
                )
            }.onSuccess { info ->
                shareResult = info
            }.onFailure {
                message = "创建分享失败：${it.message}"
            }
            operating = false
        }
    }

    /** 下载个人盘中的单个文件。 */
    fun downloadFile(file: ShareFile, saveDirOverride: String = "") {
        if (file.isdir) {
            downloadItems(listOf(file), saveDirOverride)
            return
        }
        viewModelScope.launch {
            operating = true
            accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                api.getPersonalDownloadLink(acc.accessToken, driveId, file, acc.userId, acc.refreshToken)
            }.onSuccess { link ->
                downloadManager.enqueue(
                    url = link.downloadUrl,
                    fileName = file.fname,
                    size = link.size.takeIf { it > 0L } ?: file.fsize,
                    headers = downloadHeaders(link.referer),
                    platform = DownloadPlatform.ALIPAN,
                    saveDir = saveDirOverride
                )
                message = "已加入下载队列：${file.fname}"
            }.onFailure {
                message = "获取下载链接失败：${it.message}"
            }
            operating = false
        }
    }

    /** 批量下载（支持文件与文件夹混合，自动递归展开文件夹）。 */
    fun downloadItems(items: List<ShareFile>, saveDirOverride: String = "") {
        if (items.isEmpty()) return
        viewModelScope.launch {
            operating = true
            val expanded = mutableListOf<ShareFile>()
            val listResult = accountRepository.withFreshAccount { acc ->
                val driveId = resolveDriveId(acc)
                suspend fun collect(list: List<ShareFile>, depth: Int) {
                    if (depth > 8) return
                    for (entry in list) {
                        if (!entry.isdir) {
                            expanded.add(entry)
                        } else {
                            val children = api.listPersonalFiles(
                                acc.accessToken, driveId, entry.fid, acc.userId, acc.refreshToken
                            )
                            collect(children, depth + 1)
                        }
                    }
                }
                collect(items, 0)
            }
            if (listResult.isFailure) {
                message = "展开目录失败：${listResult.exceptionOrNull()?.message}"
                operating = false
                return@launch
            }
            if (expanded.isEmpty()) {
                message = "所选目录中没有可下载的文件"
                operating = false
                return@launch
            }
            val ok = AtomicInteger(0)
            val fail = AtomicInteger(0)
            val gate = Semaphore(3)
            coroutineScope {
                expanded.map { file ->
                    async {
                        gate.withPermit {
                            accountRepository.withFreshAccount { acc ->
                                val driveId = resolveDriveId(acc)
                                api.getPersonalDownloadLink(acc.accessToken, driveId, file, acc.userId, acc.refreshToken)
                            }.onSuccess { link ->
                                downloadManager.enqueue(
                                    url = link.downloadUrl,
                                    fileName = file.fname,
                                    size = link.size.takeIf { it > 0L } ?: file.fsize,
                                    headers = downloadHeaders(link.referer),
                                    platform = DownloadPlatform.ALIPAN,
                                    saveDir = saveDirOverride
                                )
                                ok.incrementAndGet()
                            }.onFailure { err ->
                                Log.w("AlipanCloud", "下载取链失败 ${file.fname}: ${err.message}")
                                fail.incrementAndGet()
                            }
                        }
                    }
                }.awaitAll()
            }
            val okCount = ok.get()
            val failCount = fail.get()
            message = when {
                failCount == 0 -> "已加入 $okCount 个下载任务"
                okCount == 0 -> "全部 $failCount 个文件获取下载链接失败"
                else -> "已加入 $okCount 个任务，$failCount 个失败"
            }
            operating = false
        }
    }

    /** 列出指定个人盘目录下的子文件夹（供移动/转存目录选择器使用）。 */
    suspend fun listFoldersOf(parentFid: String): Result<List<ShareFile>> =
        accountRepository.withFreshAccount { acc ->
            val driveId = resolveDriveId(acc)
            api.listPersonalFiles(acc.accessToken, driveId, parentFid, acc.userId, acc.refreshToken)
                .filter { it.isdir }
        }

    /** 在个人盘指定目录下新建子文件夹（供转存目录选择器内联新建使用）。 */
    suspend fun createFolderUnder(parentFid: String, name: String): Result<String> =
        accountRepository.withFreshAccount { acc ->
            val driveId = resolveDriveId(acc)
            api.createFolder(acc.accessToken, driveId, parentFid, name, userId = acc.userId, refreshToken = acc.refreshToken)
        }

    /** 将分享文件批量转存到个人云盘指定目录（供 [AlipanSaveSheet] 调用）。 */
    suspend fun saveFromShare(
        session: ShareSession,
        files: List<ShareFile>,
        toDirFid: String
    ): Result<Int> =
        resolveRepository.saveFilesToDrive(session, files.map { it.fid }, toDirFid).map { it.size }

    private fun refreshAfterMutation() {
        if (isSearching && searchKeyword.isNotBlank()) {
            search(searchKeyword)
        } else {
            loadDir(currentDirFid)
        }
    }

    class Factory(
        private val api: AlipanApi,
        private val accountRepository: AlipanAccountRepository,
        private val resolveRepository: AlipanResolveRepository,
        private val downloadManager: DownloadManager
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T =
            AlipanCloudViewModel(api, accountRepository, resolveRepository, downloadManager) as T
    }
}
