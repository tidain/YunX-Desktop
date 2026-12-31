package com.yunx.app.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.yunx.app.data.download.DownloadManager
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.PikPakApi
import com.yunx.app.data.network.PikPakConstants
import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.repository.PikPakAccountRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

/** PikPak 个人云盘浏览 UI 状态（根目录 dirId = ""） */
sealed interface PikPakCloudUiState {
    data object Loading : PikPakCloudUiState
    data class Loaded(
        val files: List<ShareFile>,
        val pathNames: List<String>,
        val dirId: String
    ) : PikPakCloudUiState
    data class Error(val message: String) : PikPakCloudUiState
}

/**
 * PikPak 个人云盘浏览 ViewModel：
 * 目录浏览 / 面包屑 / 刷新 / 单文件下载 / 多选批量下载 / 新建文件夹 / 删除（移入回收站）。
 */
class PikPakCloudViewModel(
    private val api: PikPakApi,
    private val accountRepository: PikPakAccountRepository,
    private val downloadManager: DownloadManager,
    private val loginState: Flow<Boolean>
) : ViewModel() {

    private val _uiState = MutableStateFlow<PikPakCloudUiState>(PikPakCloudUiState.Loading)
    val uiState: StateFlow<PikPakCloudUiState> = _uiState.asStateFlow()

    var refreshing by mutableStateOf(false)
        private set
    var isOperating by mutableStateOf(false)
        private set
    var cloudMessage by mutableStateOf<String?>(null)
        private set
    var downloadLink by mutableStateOf<DownloadLink?>(null)
        private set
    var downloadTriggered by mutableStateOf(0)
        private set
    var multiSelectMode by mutableStateOf(false)
        private set
    private val _selected = mutableStateListOf<ShareFile>()
    val selected: List<ShareFile> get() = _selected

    private val dirStack = ArrayDeque<String>()
    private val nameStack = ArrayDeque<String>()

    init {
        loadRoot()
        viewModelScope.launch {
            loginState
                .drop(1)
                .distinctUntilChanged()
                .collect { loggedIn -> if (loggedIn) loadRoot() }
        }
    }

    fun consumeMessage() { cloudMessage = null }

    fun dismissDownloadLink() { downloadLink = null }

    fun loadRoot() {
        dirStack.clear()
        nameStack.clear()
        dirStack.addLast("")
        exitMultiSelect()
        loadCurrent(showLoading = true)
    }

    fun refresh() {
        if (refreshing) return
        loadCurrent(showLoading = false)
    }

    fun openFolder(folder: ShareFile) {
        if (!folder.isdir) return
        dirStack.addLast(folder.fid)
        nameStack.addLast(folder.fname)
        exitMultiSelect()
        loadCurrent(showLoading = true)
    }

    fun navigateUp(): Boolean {
        if (dirStack.size <= 1) return false
        dirStack.removeLast()
        if (nameStack.isNotEmpty()) nameStack.removeLast()
        exitMultiSelect()
        loadCurrent(showLoading = true)
        return true
    }

    fun jumpToDepth(depth: Int) {
        val targetSize = (depth + 1).coerceIn(1, dirStack.size)
        while (dirStack.size > targetSize) {
            dirStack.removeLast()
            if (nameStack.isNotEmpty()) nameStack.removeLast()
        }
        exitMultiSelect()
        loadCurrent(showLoading = true)
    }

    fun enterMultiSelect(file: ShareFile? = null) {
        multiSelectMode = true
        _selected.clear()
        if (file != null) _selected.add(file)
    }

    fun exitMultiSelect() {
        multiSelectMode = false
        _selected.clear()
    }

    fun toggleSelect(file: ShareFile) {
        if (!_selected.remove(file)) _selected.add(file)
    }

    fun toggleSelectAll(files: List<ShareFile>) {
        if (_selected.size == files.size) {
            _selected.clear()
        } else {
            _selected.clear()
            _selected.addAll(files)
        }
    }

    fun fetchDownloadLink(file: ShareFile) {
        if (file.isdir || isOperating) return
        viewModelScope.launch {
            isOperating = true
            try {
                val (token, dev) = requireCredentials() ?: return@launch
                downloadLink = api.getDownloadLink(token, dev, file.fid, file.fname)
            } catch (e: Exception) {
                cloudMessage = e.message ?: "获取下载链接失败"
            } finally {
                isOperating = false
            }
        }
    }

    fun confirmDownload(link: DownloadLink) {
        downloadLink = null
        viewModelScope.launch {
            downloadManager.enqueue(
                url = link.downloadUrl,
                fileName = link.filename,
                size = link.size,
                headers = mapOf("User-Agent" to PikPakConstants.WEB_UA),
                platform = DownloadPlatform.PIKPAK
            )
            downloadTriggered++
            cloudMessage = "已加入下载队列：${link.filename}"
        }
    }

    fun downloadSelected() {
        val files = _selected.filter { !it.isdir }
        if (files.isEmpty()) {
            cloudMessage = "请选择要下载的文件（不支持直接批量勾选文件夹）"
            return
        }
        exitMultiSelect()
        viewModelScope.launch {
            isOperating = true
            try {
                val (token, dev) = requireCredentials() ?: return@launch
                var ok = 0
                for (f in files) {
                    runCatching {
                        val link = api.getDownloadLink(token, dev, f.fid, f.fname)
                        downloadManager.enqueue(
                            url = link.downloadUrl,
                            fileName = link.filename,
                            size = link.size,
                            headers = mapOf("User-Agent" to PikPakConstants.WEB_UA),
                            platform = DownloadPlatform.PIKPAK
                        )
                        ok++
                    }
                }
                if (ok > 0) downloadTriggered++
                cloudMessage = "已加入下载队列 $ok/${files.size} 个文件"
            } finally {
                isOperating = false
            }
        }
    }

    fun createFolder(name: String) {
        val clean = name.trim()
        if (clean.isBlank() || isOperating) return
        viewModelScope.launch {
            isOperating = true
            try {
                val (token, dev) = requireCredentials() ?: return@launch
                val parentId = dirStack.lastOrNull().orEmpty()
                api.createDir(token, dev, parentId, clean)
                cloudMessage = "已新建文件夹：$clean"
                loadCurrent(showLoading = false)
            } catch (e: Exception) {
                cloudMessage = e.message ?: "新建文件夹失败"
            } finally {
                isOperating = false
            }
        }
    }

    fun deleteFiles(files: List<ShareFile>) {
        if (files.isEmpty() || isOperating) return
        exitMultiSelect()
        viewModelScope.launch {
            isOperating = true
            try {
                val (token, dev) = requireCredentials() ?: return@launch
                api.deleteFiles(token, dev, files.map { it.fid }, permanent = false)
                cloudMessage = "已移入回收站（${files.size} 项）"
                loadCurrent(showLoading = false)
            } catch (e: Exception) {
                cloudMessage = e.message ?: "删除失败"
            } finally {
                isOperating = false
            }
        }
    }

    private fun loadCurrent(showLoading: Boolean) {
        val currentDir = dirStack.lastOrNull().orEmpty()
        val pathNames = nameStack.toList()
        viewModelScope.launch {
            if (showLoading) _uiState.value = PikPakCloudUiState.Loading else refreshing = true
            try {
                val (token, dev) = requireCredentials() ?: run {
                    _uiState.value = PikPakCloudUiState.Error("请先登录 PikPak 云盘")
                    return@launch
                }
                val all = mutableListOf<ShareFile>()
                val seen = mutableSetOf<String>()
                var pageToken = ""
                var pages = 0
                do {
                    val page = api.listFiles(token, dev, currentDir, pageToken)
                    page.files.forEach { if (seen.add(it.fid)) all.add(it) }
                    pageToken = page.nextPageToken
                    pages++
                } while (pageToken.isNotBlank() && pages < 500)
                // 文件夹排前
                val sorted = all.sortedWith(compareByDescending<ShareFile> { it.isdir }.thenBy { it.fname.lowercase() })
                _uiState.value = PikPakCloudUiState.Loaded(sorted, pathNames, currentDir)
            } catch (e: Exception) {
                _uiState.value = PikPakCloudUiState.Error(e.message ?: "加载 PikPak 云盘目录失败")
            } finally {
                refreshing = false
            }
        }
    }

    private suspend fun requireCredentials(): Pair<String, String>? {
        val token = accountRepository.ensureAccessToken() ?: run {
            cloudMessage = "请先登录 PikPak 云盘"
            return null
        }
        val dev = accountRepository.cachedDeviceId().orEmpty()
        return token to dev
    }

    class Factory(
        private val api: PikPakApi,
        private val accountRepository: PikPakAccountRepository,
        private val downloadManager: DownloadManager,
        private val loginState: Flow<Boolean>
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T {
            require(modelClass == PikPakCloudViewModel::class)
            return PikPakCloudViewModel(api, accountRepository, downloadManager, loginState) as T
        }
    }
}
