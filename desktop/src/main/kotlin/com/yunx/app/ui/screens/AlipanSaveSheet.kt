package com.yunx.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareSession
import com.yunx.app.ui.SnackbarController
import com.yunx.app.ui.components.FadeAlertDialog
import com.yunx.app.ui.resolve.CrumbBar
import com.yunx.app.ui.viewmodel.AlipanCloudViewModel
import kotlinx.coroutines.launch

/** 阿里云盘分享转存弹窗：选择目标目录（支持新建文件夹），批量转存所选分享文件。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlipanSaveSheet(
    session: ShareSession,
    files: List<ShareFile>,
    cloudViewModel: AlipanCloudViewModel,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var dirStack by remember { mutableStateOf(listOf(AlipanConstants.ROOT_PARENT_ID to "阿里云盘")) }
    var folders by remember { mutableStateOf<List<ShareFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var creatingFolder by remember { mutableStateOf(false) }

    val currentFid = dirStack.last().first

    fun reloadFolders(fid: String) {
        scope.launch {
            loading = true
            error = null
            cloudViewModel.listFoldersOf(fid)
                .onSuccess { folders = it }
                .onFailure { error = it.message ?: "加载目录失败" }
            loading = false
        }
    }

    LaunchedEffect(currentFid) {
        reloadFolders(currentFid)
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 32.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("转存到阿里云盘", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "共 ${files.size} 项 · 选择目标文件夹",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = {
                        newFolderName = ""
                        showNewFolder = true
                    },
                    enabled = !saving
                ) {
                    Icon(Icons.Outlined.CreateNewFolder, contentDescription = "新建文件夹")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            CrumbBar(
                rootTitle = "阿里云盘",
                pathNames = dirStack.drop(1).map { it.second },
                onNavigate = { level ->
                    dirStack = dirStack.take(level + 1)
                }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 320.dp)
            ) {
                when {
                    loading -> {
                        Box(modifier = Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    }
                    error != null -> {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(error!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            Spacer(modifier = Modifier.height(8.dp))
                            TextButton(onClick = { reloadFolders(currentFid) }) { Text("重试") }
                        }
                    }
                    folders.isEmpty() -> {
                        Box(modifier = Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                            Text("当前目录下暂无子文件夹", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    else -> {
                        LazyColumn(modifier = Modifier.fillMaxWidth()) {
                            items(folders, key = { it.fid }) { folder ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !saving) {
                                            dirStack = dirStack + (folder.fid to folder.fname)
                                        }
                                        .padding(vertical = 12.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Outlined.Folder,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = folder.fname,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        Icons.Outlined.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !saving,
                    modifier = Modifier.weight(1f)
                ) { Text("取消") }
                Button(
                    onClick = {
                        scope.launch {
                            saving = true
                            cloudViewModel.saveFromShare(session, files, currentFid)
                                .onSuccess { saved ->
                                    SnackbarController.show("已转存 $saved 项到「${dirStack.last().second}」")
                                    onDismiss()
                                }
                                .onFailure { err ->
                                    error = err.message ?: "转存失败"
                                }
                            saving = false
                        }
                    },
                    enabled = !saving && !loading,
                    modifier = Modifier.weight(2f)
                ) {
                    if (saving) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Outlined.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("保存到此处")
                    }
                }
            }
        }
    }

    FadeAlertDialog(
        visible = showNewFolder,
        onDismissRequest = { if (!creatingFolder) showNewFolder = false },
            title = { Text("新建文件夹") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("文件夹名称") },
                    singleLine = true,
                    enabled = !creatingFolder,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newFolderName.trim()
                        if (trimmed.isEmpty()) return@TextButton
                        scope.launch {
                            creatingFolder = true
                            cloudViewModel.createFolderUnder(currentFid, trimmed)
                                .onSuccess {
                                    showNewFolder = false
                                    reloadFolders(currentFid)
                                }
                                .onFailure { err ->
                                    SnackbarController.show("新建失败：${err.message}")
                                }
                            creatingFolder = false
                        }
                    },
                    enabled = !creatingFolder && newFolderName.isNotBlank()
                ) { Text("创建") }
            },
        dismissButton = {
            TextButton(
                onClick = { showNewFolder = false },
                enabled = !creatingFolder
            ) { Text("取消") }
        }
    )
}
