package com.yunx.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.ui.BackHandler
import com.yunx.app.ui.SnackbarController
import com.yunx.app.ui.components.FadeAlertDialog
import com.yunx.app.ui.items.MultiSelectAction
import com.yunx.app.ui.items.MultiSelectBar
import com.yunx.app.ui.resolve.BackToParentItem
import com.yunx.app.ui.resolve.CrumbBar
import com.yunx.app.ui.resolve.DownloadLinkDialog
import com.yunx.app.ui.resolve.ShareFileRow
import com.yunx.app.ui.theme.animateItemIfAllowed
import com.yunx.app.ui.viewmodel.PikPakCloudUiState
import com.yunx.app.ui.viewmodel.PikPakCloudViewModel

/**
 * PikPak 个人云盘浏览页：查看/下载/删除转存文件（含「来自共享」）、新建文件夹、多选批量下载/删除。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PikPakCloudScreen(
    viewModel: PikPakCloudViewModel,
    onExit: () -> Unit,
    onDownloadStarted: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val listState = rememberLazyListState()
    var showCreateDir by remember { mutableStateOf(false) }
    var newDirName by remember { mutableStateOf("") }
    var confirmDeleteFiles by remember { mutableStateOf<List<ShareFile>?>(null) }

    LaunchedEffect(viewModel.cloudMessage) {
        viewModel.cloudMessage?.let {
            SnackbarController.show(it)
            viewModel.consumeMessage()
        }
    }

    LaunchedEffect(viewModel.downloadTriggered) {
        if (viewModel.downloadTriggered > 0) onDownloadStarted()
    }

    BackHandler(enabled = true) {
        when {
            viewModel.multiSelectMode -> viewModel.exitMultiSelect()
            !viewModel.navigateUp() -> onExit()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 顶部工具栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (viewModel.multiSelectMode) {
                    val files = (uiState as? PikPakCloudUiState.Loaded)?.files.orEmpty()
                    IconButton(onClick = { viewModel.exitMultiSelect() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "取消多选")
                    }
                    Text(
                        text = "已选 ${viewModel.selected.size} 项",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { viewModel.toggleSelectAll(files) }) {
                        Text(if (files.isNotEmpty() && viewModel.selected.size == files.size) "取消全选" else "全选")
                    }
                } else {
                    IconButton(onClick = { if (!viewModel.navigateUp()) onExit() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "PikPak 云盘",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val loaded = uiState as? PikPakCloudUiState.Loaded
                        if (loaded != null) {
                            Text(
                                text = "共 ${loaded.files.size} 项",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    val loadedFiles = (uiState as? PikPakCloudUiState.Loaded)?.files.orEmpty()
                    if (loadedFiles.isNotEmpty()) {
                        TextButton(onClick = { viewModel.enterMultiSelect(null) }) {
                            Text("多选")
                        }
                    }
                    IconButton(onClick = { newDirName = ""; showCreateDir = true }) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = "新建文件夹")
                    }
                    IconButton(onClick = { viewModel.refresh() }, enabled = !viewModel.refreshing) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "刷新")
                    }
                }
            }

            // 内容区
            when (val state = uiState) {
                is PikPakCloudUiState.Loading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                is PikPakCloudUiState.Error -> {
                    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = state.message,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { viewModel.refresh() }) { Text("重试") }
                        }
                    }
                }
                is PikPakCloudUiState.Loaded -> {
                    if (!viewModel.multiSelectMode) {
                        CrumbBar(
                            rootTitle = "根目录",
                            pathNames = state.pathNames,
                            onNavigate = { viewModel.jumpToDepth(it) }
                        )
                    }
                    if (state.files.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "此目录为空",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 16.dp, end = 16.dp, top = 8.dp,
                                bottom = if (viewModel.multiSelectMode) 96.dp else 16.dp
                            ),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (state.pathNames.isNotEmpty() && !viewModel.multiSelectMode) {
                                item(key = "back_parent") {
                                    BackToParentItem(onClick = { viewModel.navigateUp() })
                                }
                            }
                            items(state.files, key = { it.fid }) { file ->
                                ShareFileRow(
                                    file = file,
                                    modifier = animateItemIfAllowed(),
                                    onClick = {
                                        if (viewModel.multiSelectMode) {
                                            viewModel.toggleSelect(file)
                                        } else if (file.isdir) {
                                            viewModel.openFolder(file)
                                        } else {
                                            viewModel.fetchDownloadLink(file)
                                        }
                                    },
                                    onSave = null,
                                    onContextMenu = if (!viewModel.multiSelectMode) {
                                        { viewModel.enterMultiSelect(file) }
                                    } else {
                                        null
                                    },
                                    selected = viewModel.selected.contains(file),
                                    showCheckbox = viewModel.multiSelectMode
                                )
                            }
                        }
                    }
                }
            }
        }

        // 多选底部操作栏
        AnimatedVisibility(
            visible = viewModel.multiSelectMode,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            MultiSelectBar(
                count = viewModel.selected.size,
                actions = listOf(
                    MultiSelectAction(
                        label = "批量下载",
                        icon = Icons.Outlined.Download,
                        tint = MaterialTheme.colorScheme.primary,
                        onClick = { viewModel.downloadSelected() }
                    ),
                    MultiSelectAction(
                        label = "移入回收站",
                        icon = Icons.Outlined.Delete,
                        tint = MaterialTheme.colorScheme.error,
                        onClick = { confirmDeleteFiles = viewModel.selected.toList() }
                    )
                )
            )
        }
    }

    // 处理中弹窗
    FadeAlertDialog(
        visible = viewModel.isOperating,
        onDismissRequest = {},
        title = { Text("请稍候") },
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("正在处理请求…")
            }
        },
        confirmButton = {}
    )

    // 获取到下载直链弹窗
    viewModel.downloadLink?.let { link ->
        DownloadLinkDialog(
            link = link,
            onDismiss = { viewModel.dismissDownloadLink() },
            onDownload = { viewModel.confirmDownload(link) }
        )
    }

    // 新建文件夹弹窗
    FadeAlertDialog(
        visible = showCreateDir,
        onDismissRequest = { showCreateDir = false },
        title = { Text("新建文件夹") },
        text = {
            OutlinedTextField(
                value = newDirName,
                onValueChange = { newDirName = it },
                label = { Text("文件夹名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    viewModel.createFolder(newDirName)
                    showCreateDir = false
                },
                enabled = newDirName.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = { showCreateDir = false }) { Text("取消") }
        }
    )

    // 确认删除弹窗
    FadeAlertDialog(
        visible = confirmDeleteFiles != null,
        onDismissRequest = { confirmDeleteFiles = null },
        title = { Text("移入回收站") },
        text = { Text("确定要将选中的 ${confirmDeleteFiles?.size ?: 0} 项移入 PikPak 回收站吗？") },
        confirmButton = {
            Button(onClick = {
                confirmDeleteFiles?.let { viewModel.deleteFiles(it) }
                confirmDeleteFiles = null
            }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = { confirmDeleteFiles = null }) { Text("取消") }
        }
    )
}
