package com.yunx.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.data.network.model.ShareExpire
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.ui.BackHandler
import com.yunx.app.ui.SnackbarController
import com.yunx.app.ui.components.FadeAlertDialog
import com.yunx.app.ui.components.ScrollToTopButton
import com.yunx.app.ui.components.rememberDownloadDirPicker
import com.yunx.app.ui.items.MultiSelectAction
import com.yunx.app.ui.items.MultiSelectBar
import com.yunx.app.ui.resolve.BackToParentItem
import com.yunx.app.ui.resolve.CrumbBar
import com.yunx.app.ui.resolve.ShareFileRow
import com.yunx.app.ui.theme.animateItemIfAllowed
import com.yunx.app.ui.viewmodel.AlipanCloudViewModel
import kotlinx.coroutines.launch

private val alipanExpireOptions = listOf(
    "永久有效" to ShareExpire.FOREVER,
    "1 天" to ShareExpire.ONE_DAY,
    "7 天" to ShareExpire.SEVEN_DAYS,
    "30 天" to ShareExpire.THIRTY_DAYS
)

/**
 * 阿里云盘个人云盘浏览与管理页：
 * 支持资源库/备份盘切换、搜索、容量进度条、面包屑导航、多选批量下载/移动/分享/删除、
 * 新建文件夹、重命名与一键创建分享链接。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlipanCloudScreen(
    viewModel: AlipanCloudViewModel,
    onBack: () -> Unit,
    onDownloadStarted: () -> Unit = {},
    scrollBehavior: TopAppBarScrollBehavior? = null,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val pickDownloadDir = rememberDownloadDirPicker()
    var multiSelectMode by remember { mutableStateOf(false) }
    var selectedFids by remember { mutableStateOf<Set<String>>(emptySet()) }
    var searchInput by remember { mutableStateOf("") }
    var showSearchBar by remember { mutableStateOf(false) }
    var actionFile by remember { mutableStateOf<ShareFile?>(null) }
    var showCreateFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<ShareFile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var moveTargets by remember { mutableStateOf<List<ShareFile>?>(null) }
    var deleteTargets by remember { mutableStateOf<List<ShareFile>?>(null) }
    var shareTargets by remember { mutableStateOf<List<ShareFile>?>(null) }

    LaunchedEffect(Unit) {
        viewModel.loadInitial()
    }

    LaunchedEffect(viewModel.message) {
        viewModel.message?.let {
            SnackbarController.show(it)
            viewModel.consumeMessage()
        }
    }

    val selectedFiles = remember(viewModel.files, selectedFids) {
        viewModel.files.filter { it.fid in selectedFids }
    }

    fun exitMultiSelect() {
        multiSelectMode = false
        selectedFids = emptySet()
    }

    BackHandler {
        when {
            multiSelectMode -> exitMultiSelect()
            viewModel.navigateUp() -> {}
            else -> onBack()
        }
    }

    val listMod = if (scrollBehavior != null) {
        Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection)
    } else {
        Modifier.fillMaxSize()
    }

    Box(modifier = modifier.fillMaxSize()) {
        when {
            viewModel.error != null && viewModel.files.isEmpty() && !viewModel.loading -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = viewModel.error!!,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { if (!viewModel.navigateUp()) onBack() }) { Text("返回") }
                        TextButton(onClick = { viewModel.loadInitial() }) { Text("重试") }
                    }
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    modifier = listMod,
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 16.dp,
                        bottom = if (multiSelectMode) 96.dp else 16.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 页头区域：对齐全站云盘页风格（无额外深色栏，直接融入主页面并联动 scrollBehavior）
                    item {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (multiSelectMode) {
                                    IconButton(onClick = { exitMultiSelect() }) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "取消选择")
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "已选 ${selectedFiles.size} 项",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = if (selectedFiles.size == viewModel.files.size && viewModel.files.isNotEmpty()) "已全选" else "点击选择更多文件",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = {
                                        selectedFids = if (selectedFids.size == viewModel.files.size) emptySet()
                                        else viewModel.files.map { it.fid }.toSet()
                                    }) {
                                        Text(if (selectedFids.size == viewModel.files.size && viewModel.files.isNotEmpty()) "取消全选" else "全选")
                                    }
                                } else {
                                    IconButton(onClick = { if (!viewModel.navigateUp()) onBack() }) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "阿里云盘",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val quotaText = viewModel.quota?.takeIf { it.total > 0L }?.let {
                                            " · ${formatAlipanBytes(it.used)} / ${formatAlipanBytes(it.total)}"
                                        }.orEmpty()
                                        Text(
                                            text = if (viewModel.loading && viewModel.files.isEmpty()) "正在加载…$quotaText"
                                            else "共 ${viewModel.files.size} 项$quotaText",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    AlipanCloudViewModel.DriveSpace.entries.forEach { space ->
                                        FilterChip(
                                            selected = viewModel.driveSpace == space,
                                            onClick = { viewModel.switchDriveSpace(space) },
                                            label = { Text(space.label, style = MaterialTheme.typography.labelSmall) },
                                            modifier = Modifier.padding(end = 4.dp)
                                        )
                                    }
                                    IconButton(onClick = {
                                        showSearchBar = !showSearchBar
                                        if (!showSearchBar && viewModel.isSearching) viewModel.exitSearch()
                                    }) {
                                        Icon(
                                            imageVector = if (showSearchBar) Icons.Outlined.Close else Icons.Outlined.Search,
                                            contentDescription = "搜索"
                                        )
                                    }
                                    IconButton(onClick = { newFolderName = ""; showCreateFolder = true }) {
                                        Icon(
                                            imageVector = Icons.Outlined.CreateNewFolder,
                                            contentDescription = "新建文件夹",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    IconButton(onClick = { multiSelectMode = true; selectedFids = emptySet() }) {
                                        Icon(Icons.Outlined.CheckCircle, contentDescription = "多选")
                                    }
                                    IconButton(onClick = { viewModel.loadInitial() }) {
                                        Icon(Icons.Outlined.Refresh, contentDescription = "刷新")
                                    }
                                }
                            }
                            if (!multiSelectMode && showSearchBar) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = searchInput,
                                    onValueChange = { searchInput = it },
                                    placeholder = { Text("搜索阿里云盘文件名…") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { viewModel.search(searchInput) }),
                                    trailingIcon = {
                                        Row {
                                            if (searchInput.isNotEmpty()) {
                                                IconButton(onClick = {
                                                    searchInput = ""
                                                    if (viewModel.isSearching) viewModel.exitSearch()
                                                }) {
                                                    Icon(Icons.Outlined.Close, contentDescription = "清除")
                                                }
                                            }
                                            IconButton(onClick = { viewModel.search(searchInput) }) {
                                                Icon(Icons.Outlined.Search, contentDescription = "搜索")
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (!multiSelectMode && !viewModel.isSearching) {
                                CrumbBar(
                                    rootTitle = "阿里云盘（${viewModel.driveSpace.label}）",
                                    pathNames = viewModel.breadcrumbs.drop(1).map { it.name },
                                    onNavigate = { viewModel.navigateToBreadcrumb(it) }
                                )
                            }
                        }
                    }

                    if (viewModel.isSearching) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "搜索「${viewModel.searchKeyword}」共 ${viewModel.files.size} 项",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { searchInput = ""; viewModel.exitSearch() }) { Text("返回目录") }
                            }
                        }
                    }

                    if (!viewModel.isSearching && viewModel.breadcrumbs.size > 1) {
                        item { BackToParentItem(onClick = { viewModel.navigateUp() }) }
                    }

                    if (viewModel.loading && viewModel.files.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        }
                    } else if (viewModel.files.isEmpty()) {
                        item {
                            Text(
                                text = if (viewModel.isSearching) "未找到匹配文件" else "此目录为空",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    items(viewModel.files, key = { it.fid.ifEmpty { it.fname } }) { file ->
                        ShareFileRow(
                            file = file,
                            modifier = animateItemIfAllowed(),
                            onClick = {
                                if (multiSelectMode) {
                                    selectedFids = if (file.fid in selectedFids) selectedFids - file.fid else selectedFids + file.fid
                                } else if (file.isdir) {
                                    viewModel.enterDir(file)
                                } else {
                                    actionFile = file
                                }
                            },
                            onMore = if (!multiSelectMode) { { actionFile = file } } else null,
                            onContextMenu = if (!multiSelectMode) { { actionFile = file } } else null,
                            selected = file.fid in selectedFids,
                            showCheckbox = multiSelectMode
                        )
                    }
                }

                ScrollToTopButton(
                    listState = listState,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = if (multiSelectMode) 104.dp else 16.dp)
                )

                androidx.compose.animation.AnimatedVisibility(
                    visible = multiSelectMode,
                    enter = slideInVertically(tween(220)) { it } + fadeIn(tween(220)),
                    exit = slideOutVertically(tween(180)) { it } + fadeOut(tween(180)),
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    MultiSelectBar(
                        count = selectedFiles.size,
                        busy = viewModel.operating,
                        actions = listOf(
                            MultiSelectAction("下载", Icons.Outlined.Download, MaterialTheme.colorScheme.primary) {
                                viewModel.downloadItems(selectedFiles)
                                exitMultiSelect()
                                onDownloadStarted()
                            },
                            MultiSelectAction("分享", Icons.Outlined.Share, MaterialTheme.colorScheme.primary) {
                                shareTargets = selectedFiles
                                exitMultiSelect()
                            },
                            MultiSelectAction("移动", Icons.Outlined.DriveFileMove, MaterialTheme.colorScheme.primary) {
                                moveTargets = selectedFiles
                                exitMultiSelect()
                            },
                            MultiSelectAction("删除", Icons.Outlined.Delete, MaterialTheme.colorScheme.error) {
                                deleteTargets = selectedFiles
                                exitMultiSelect()
                            }
                        )
                    )
                }
            }
        }
    }

    // 单项操作菜单
    actionFile?.let { file ->
        AlipanFileActionSheet(
            file = file,
            onDownload = {
                actionFile = null
                viewModel.downloadFile(file)
                onDownloadStarted()
            },
            onDownloadTo = {
                pickDownloadDir { dir ->
                    actionFile = null
                    viewModel.downloadFile(file, dir)
                    onDownloadStarted()
                }
            },
            onShare = {
                actionFile = null
                shareTargets = listOf(file)
            },
            onRename = {
                actionFile = null
                renameTarget = file
                renameText = file.fname
            },
            onMove = {
                actionFile = null
                moveTargets = listOf(file)
            },
            onDelete = {
                actionFile = null
                deleteTargets = listOf(file)
            },
            onDismiss = { actionFile = null }
        )
    }

    // 新建文件夹弹窗
    FadeAlertDialog(
        visible = showCreateFolder,
        onDismissRequest = { showCreateFolder = false },
        title = { Text("新建文件夹") },
        text = {
            OutlinedTextField(
                value = newFolderName,
                onValueChange = { newFolderName = it },
                label = { Text("文件夹名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    viewModel.createFolder(newFolderName)
                    showCreateFolder = false
                },
                enabled = newFolderName.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = { TextButton(onClick = { showCreateFolder = false }) { Text("取消") } }
    )

    // 重命名弹窗
    FadeAlertDialog(
        visible = renameTarget != null,
        onDismissRequest = { renameTarget = null },
        title = { Text("重命名") },
        text = {
            OutlinedTextField(
                value = renameText,
                onValueChange = { renameText = it },
                label = { Text("新名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    renameTarget?.let { viewModel.renameFile(it, renameText) }
                    renameTarget = null
                },
                enabled = renameText.isNotBlank()
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } }
    )

    // 删除确认弹窗
    FadeAlertDialog(
        visible = deleteTargets != null,
        onDismissRequest = { deleteTargets = null },
        title = { Text("移入回收站") },
        text = {
            val targets = deleteTargets.orEmpty()
            Text(
                if (targets.size == 1) "确定将「${targets.first().fname}」移入阿里云盘回收站吗？"
                else "确定将选中的 ${targets.size} 项移入阿里云盘回收站吗？"
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    deleteTargets?.let { viewModel.deleteFiles(it) }
                    deleteTargets = null
                }
            ) { Text("移入回收站", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { deleteTargets = null }) { Text("取消") } }
    )

    // 移动目标目录选择弹窗
    moveTargets?.let { targets ->
        AlipanMoveSheet(
            targets = targets,
            viewModel = viewModel,
            onConfirm = { toDirFid ->
                viewModel.moveFiles(targets, toDirFid)
                moveTargets = null
            },
            onDismiss = { moveTargets = null }
        )
    }

    // 创建分享选项弹窗
    shareTargets?.let { targets ->
        AlipanShareSheet(
            targets = targets,
            onCreate = { expiredType, pwd ->
                val title = if (targets.size == 1) targets.first().fname else "${targets.first().fname} 等 ${targets.size} 项"
                viewModel.createShare(targets, title, expiredType, pwd)
                shareTargets = null
            },
            onDismiss = { shareTargets = null }
        )
    }

    // 分享创建结果弹窗
    viewModel.shareResult?.let { info ->
        ShareResultDialog(info = info, onDismiss = { viewModel.dismissShareResult() })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlipanFileActionSheet(
    file: ShareFile,
    onDownload: () -> Unit,
    onDownloadTo: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                text = file.fname,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionMenuRow(Icons.Outlined.Download, if (file.isdir) "下载整个文件夹" else "下载", onClick = onDownload)
            ActionMenuRow(Icons.Outlined.FolderOpen, if (file.isdir) "下载文件夹到…" else "下载到…", onClick = onDownloadTo)
            ActionMenuRow(Icons.Outlined.Share, "创建分享链接", onClick = onShare)
            ActionMenuRow(Icons.Outlined.Edit, "重命名", onClick = onRename)
            ActionMenuRow(Icons.Outlined.DriveFileMove, "移动到…", onClick = onMove)
            ActionMenuRow(Icons.Outlined.Delete, "移入回收站", destructive = true, onClick = onDelete)
        }
    }
}

@Composable
private fun ActionMenuRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    destructive: Boolean = false,
    onClick: () -> Unit
) {
    val tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = tint)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlipanMoveSheet(
    targets: List<ShareFile>,
    viewModel: AlipanCloudViewModel,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val excluded = remember(targets) { targets.map { it.fid }.toSet() }
    var dirStack by remember { mutableStateOf(listOf(AlipanConstants.ROOT_PARENT_ID to "阿里云盘")) }
    var folders by remember { mutableStateOf<List<ShareFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    val currentFid = dirStack.last().first

    LaunchedEffect(currentFid) {
        loading = true
        viewModel.listFoldersOf(currentFid).onSuccess { list ->
            folders = list.filter { it.fid !in excluded }
        }
        loading = false
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 32.dp)) {
            Text("移动 ${targets.size} 项到…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(8.dp))
            CrumbBar(
                rootTitle = "阿里云盘",
                pathNames = dirStack.drop(1).map { it.second },
                onNavigate = { dirStack = dirStack.take(it + 1) }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 300.dp)) {
                if (loading) {
                    Box(modifier = Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    }
                } else if (folders.isEmpty()) {
                    Box(modifier = Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                        Text("暂无子文件夹", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        items(folders, key = { it.fid }) { folder ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { dirStack = dirStack + (folder.fid to folder.fname) }
                                    .padding(vertical = 12.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Outlined.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(folder.fname, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(onClick = { scope.launch { onConfirm(currentFid) } }, modifier = Modifier.weight(2f)) {
                    Text("移动到此处")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlipanShareSheet(
    targets: List<ShareFile>,
    onCreate: (expiredType: Int, passcode: String) -> Unit,
    onDismiss: () -> Unit
) {
    var withPassword by remember { mutableStateOf(false) }
    var passcode by remember { mutableStateOf("") }
    var expiredType by remember { mutableStateOf(alipanExpireOptions.first().second) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 32.dp)) {
            Text("分享文件", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                if (targets.size == 1) "分享「${targets.first().fname}」" else "分享已选 ${targets.size} 项",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text("提取码", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !withPassword,
                    onClick = { withPassword = false },
                    label = { Text("无提取码") },
                    colors = FilterChipDefaults.filterChipColors()
                )
                FilterChip(
                    selected = withPassword,
                    onClick = {
                        withPassword = true
                        if (passcode.isBlank()) passcode = randomAlipanPasscode()
                    },
                    label = { Text("设置提取码") },
                    colors = FilterChipDefaults.filterChipColors()
                )
            }
            if (withPassword) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = passcode,
                    onValueChange = { passcode = it.take(4).filter(Char::isLetterOrDigit) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("4 位提取码") },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            Text("有效期", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                alipanExpireOptions.forEach { (name, value) ->
                    FilterChip(
                        selected = expiredType == value,
                        onClick = { expiredType = value },
                        label = { Text(name) },
                        colors = FilterChipDefaults.filterChipColors()
                    )
                }
            }
            Spacer(modifier = Modifier.height(20.dp))
            Button(
                onClick = { onCreate(expiredType, if (withPassword) passcode else "") },
                enabled = !withPassword || passcode.length == 4,
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("创建分享")
            }
        }
    }
}

private fun randomAlipanPasscode(): String {
    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
    return (1..4).map { chars.random() }.joinToString("")
}

private fun formatAlipanBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    return when {
        bytes >= tb -> "%.2f TB".format(bytes / tb)
        bytes >= gb -> "%.2f GB".format(bytes / gb)
        bytes >= mb -> "%.1f MB".format(bytes / mb)
        bytes >= kb -> "%.0f KB".format(bytes / kb)
        else -> "$bytes B"
    }
}
