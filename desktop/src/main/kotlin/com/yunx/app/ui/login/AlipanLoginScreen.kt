package com.yunx.app.ui.login

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.ui.BackHandler
import com.yunx.app.ui.SnackbarController
import com.yunx.app.ui.jcef.JcefHolder
import com.yunx.app.ui.viewmodel.AlipanAccountViewModel
import com.yunx.app.util.DesktopActions
import com.yunx.app.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.callback.CefCookieVisitor
import org.cef.misc.BoolRef
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities

private const val ALIPAN_LOGIN_TAG = "AlipanLogin"
private const val ALIPAN_BRIDGE_COOKIE = "yunx_alipan_token"
private const val ALIPAN_POLL_INTERVAL_MS = 1800L
private const val ALIPAN_COOKIE_SETTLE_MS = 350L
private const val ALIPAN_SAME_RETRY_MS = 15_000L

private val ALIPAN_COOKIE_BRIDGE_JS = """
(function(){
  try {
    var raw = localStorage.getItem('token');
    if (!raw) return;
    var obj = JSON.parse(raw);
    if (!obj || (!obj.refresh_token && !obj.access_token)) return;
    var slim = JSON.stringify({
      refresh_token: obj.refresh_token || '',
      access_token: obj.access_token || '',
      user_id: obj.user_id || '',
      nick_name: obj.nick_name || obj.user_name || '',
      default_drive_id: obj.default_drive_id || '',
      resource_drive_id: obj.resource_drive_id || ''
    });
    document.cookie = '$ALIPAN_BRIDGE_COOKIE=' + encodeURIComponent(slim) + '; path=/; max-age=120; SameSite=Lax';
  } catch(e) {}
})();
""".trimIndent()

private val ALIPAN_CLEAR_SESSION_JS = """
(function(){
  try {
    localStorage.removeItem('token');
    document.cookie = '$ALIPAN_BRIDGE_COOKIE=; path=/; max-age=0';
  } catch(e) {}
})();
""".trimIndent()

/**
 * 阿里云盘登录页（对齐迅雷网页登录样式）：
 * - 内置 JCEF 浏览器打开阿里云盘官方网页（支持扫码 / 手机验证码 / 账号密码登录），
 *   登录成功后通过 Cookie 桥自动读取 `localStorage.token` 并验证入库；
 * - 同时提供「粘贴 Token」浮层，支持直接粘贴 `refresh_token` / `access_token` / 浏览器 `token` JSON 登录。
 */
@Composable
fun AlipanLoginScreen(
    viewModel: AlipanAccountViewModel,
    onSaved: () -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val ready = JcefHolder.browserReady
    var saving by remember { mutableStateOf(false) }
    var pasteDialog by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf("") }
    var manualError by remember { mutableStateOf<String?>(null) }
    var savingManual by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { JcefHolder.initInBackground() }

    val app = if (ready) JcefHolder.app() else null
    val browserHolder = remember(ready) {
        if (app == null) null
        else runCatching {
            val client: CefClient = app.createClient()
            val browser: CefBrowser = client.createBrowser(AlipanConstants.WEB_LOGIN_URL, false, false)
            AlipanBrowserHolder(client, browser)
        }.onFailure { Log.e(ALIPAN_LOGIN_TAG, "内置浏览器初始化失败", it) }.getOrNull()
    }

    DisposableEffect(browserHolder) {
        onDispose {
            runCatching { browserHolder?.browser?.close(true) }
            runCatching { browserHolder?.client?.dispose() }
        }
    }

    // 添加多账号时清除浏览器旧 localStorage 凭据再刷新，防止自动登回旧账号
    LaunchedEffect(browserHolder) {
        val holder = browserHolder ?: return@LaunchedEffect
        if (!viewModel.isAddingAccount) return@LaunchedEffect
        delay(800)
        runCatching {
            SwingUtilities.invokeLater {
                runCatching {
                    holder.browser.executeJavaScript(ALIPAN_CLEAR_SESSION_JS, AlipanConstants.WEB_LOGIN_URL, 0)
                }
            }
        }
        delay(300)
        runCatching { SwingUtilities.invokeLater { runCatching { holder.browser.reload() } } }
    }

    // 自动轮询：注入桥接脚本 → 读回 Cookie → 校验落库
    LaunchedEffect(browserHolder) {
        val holder = browserHolder ?: return@LaunchedEffect
        var lastFailed = ""
        var lastFailedTs = 0L
        while (true) {
            delay(ALIPAN_POLL_INTERVAL_MS)
            if (saving || pasteDialog) continue
            val currentUrl = runCatching { holder.browser.url }.getOrNull()
            if (!isTrustedAlipanUrl(currentUrl)) continue
            runCatching {
                SwingUtilities.invokeLater {
                    runCatching {
                        holder.browser.executeJavaScript(ALIPAN_COOKIE_BRIDGE_JS, AlipanConstants.WEB_LOGIN_URL, 0)
                    }
                }
            }
            delay(ALIPAN_COOKIE_SETTLE_MS)
            val raw = withContext(Dispatchers.IO) { collectAlipanBridgeToken() }
            if (raw.isNullOrBlank()) continue
            val now = System.currentTimeMillis()
            if (raw == lastFailed && now - lastFailedTs < ALIPAN_SAME_RETRY_MS) continue
            saving = true
            val ok = try {
                viewModel.saveCredential(raw)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                saving = false
            }
            if (ok) {
                SnackbarController.show("阿里云盘登录成功")
                onSaved()
                break
            } else {
                lastFailed = raw
                lastFailedTs = System.currentTimeMillis()
            }
        }
    }

    BackHandler(enabled = !saving && !savingManual) { onBack() }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { if (!saving && !savingManual && !pasteDialog) onBack() },
                        enabled = !saving && !savingManual && !pasteDialog
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                    Text(
                        text = "阿里云盘登录",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            manualError = null
                            pasteDialog = true
                        },
                        enabled = !saving
                    ) {
                        Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("粘贴 Token")
                    }
                }
            }

            Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (saving) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在校验阿里云盘登录态…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    } else {
                        Text(
                            text = "在下方阿里云盘网页完成扫码或账号登录，登录成功后将自动识别并保存；也可点击右上角「粘贴 Token」直接导入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    browserHolder != null -> {
                        if (!pasteDialog) {
                            SwingPanel(
                                factory = { browserHolder.browser.uiComponent },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                    ready -> {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text("内置浏览器启动失败，请使用 Token 导入登录", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(onClick = { pasteDialog = true }) {
                                Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.size(8.dp))
                                Text("粘贴 Token 登录")
                            }
                        }
                    }
                    else -> {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator()
                            Spacer(modifier = Modifier.height(12.dp))
                            Text("正在初始化内置浏览器…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(modifier = Modifier.height(12.dp))
                            OutlinedButton(onClick = { pasteDialog = true }) { Text("或直接粘贴 Token 登录") }
                        }
                    }
                }
            }
        }

        // 手动导入 Token 浮层
        AnimatedVisibility(
            visible = pasteDialog,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.5f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { if (!savingManual) pasteDialog = false },
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .padding(24.dp)
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .clickable(enabled = false) {}
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Text("粘贴阿里云盘 Token", style = MaterialTheme.typography.titleMedium)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "支持直接粘贴 refresh_token（32 位以上字符串）、access_token，或阿里云盘网页控制台 localStorage.getItem('token') 的完整 JSON。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        OutlinedTextField(
                            value = manualInput,
                            onValueChange = { manualInput = it; manualError = null },
                            label = { Text("Refresh Token / token JSON") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !savingManual
                        )
                        if (manualError != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(manualError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val clip = DesktopActions.readClipboard().orEmpty()
                                    if (clip.isNotBlank()) {
                                        manualInput = clip
                                        manualError = null
                                    }
                                },
                                enabled = !savingManual
                            ) {
                                Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.size(4.dp))
                                Text("粘贴剪贴板")
                            }
                            TextButton(
                                onClick = { pasteDialog = false },
                                enabled = !savingManual
                            ) { Text("取消") }
                            Button(
                                onClick = {
                                    if (manualInput.isBlank()) {
                                        manualError = "请输入 Token 或 JSON"
                                        return@Button
                                    }
                                    scope.launch {
                                        savingManual = true
                                        manualError = null
                                        val ok = viewModel.saveCredential(manualInput)
                                        savingManual = false
                                        if (ok) {
                                            pasteDialog = false
                                            SnackbarController.show("阿里云盘登录成功")
                                            onSaved()
                                        } else {
                                            manualError = viewModel.errorMsg ?: "校验失败，请检查 Token 是否有效"
                                        }
                                    }
                                },
                                enabled = !savingManual
                            ) {
                                if (savingManual) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Text("验证并登录")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private class AlipanBrowserHolder(val client: CefClient, val browser: CefBrowser)

private fun isTrustedAlipanUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    val host = uri.host?.lowercase() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) &&
        (host == "alipan.com" || host.endsWith(".alipan.com") ||
            host == "aliyundrive.com" || host.endsWith(".aliyundrive.com"))
}

private fun collectAlipanBridgeToken(): String? = runCatching {
    val manager = CefCookieManager.getGlobalManager()
    val captured = ConcurrentHashMap<String, String>()
    manager.visitAllCookies(object : CefCookieVisitor {
        override fun visit(cookie: CefCookie, count: Int, total: Int, delete: BoolRef): Boolean {
            val domain = cookie.domain ?: ""
            val name = cookie.name ?: ""
            if ((domain.contains("alipan.com") || domain.contains("aliyundrive.com")) &&
                name == ALIPAN_BRIDGE_COOKIE && !cookie.value.isNullOrBlank()
            ) {
                captured[name] = cookie.value
            }
            return true
        }
    })
    Thread.sleep(300)
    captured[ALIPAN_BRIDGE_COOKIE]?.let { URLDecoder.decode(it, "UTF-8") }
}.getOrNull()
