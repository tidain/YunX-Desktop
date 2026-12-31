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
import androidx.compose.material.icons.outlined.Wifi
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
import com.yunx.app.data.network.PikPakWebCredential
import com.yunx.app.ui.BackHandler
import com.yunx.app.ui.SnackbarController
import com.yunx.app.ui.jcef.JcefHolder
import com.yunx.app.ui.viewmodel.PikPakAccountViewModel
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
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.SwingUtilities

private const val TAG = "YunX-PikPakWebLogin"
private const val POLL_INTERVAL_MS = 2_000L
private const val COOKIE_SETTLE_MS = 400L
private const val SAME_CREDENTIAL_RETRY_MS = 10_000L

/**
 * PikPak 网页登录页（与 [XunleiWebLoginScreen] 一致的 JCEF 内嵌浏览器登录体验）：
 * - 在内嵌 Chromium 中打开 mypikpak.com 登录页，扫码/邮箱/谷歌/验证码全部由官网处理；
 * - 轮询注入 JS Cookie 桥，自动读取 localStorage 中的 credentials 与 deviceid 并校验落库；
 * - 底部提供「手动粘贴登录凭据」兜底（支持整段 JSON 或裸 refresh_token）。
 */
@Composable
fun PikPakLoginScreen(
    viewModel: PikPakAccountViewModel,
    onBack: () -> Unit,
    onSaved: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val ready = JcefHolder.browserReady
    var saving by remember { mutableStateOf(false) }
    var pasteDialog by remember { mutableStateOf(false) }
    var pasteInput by remember { mutableStateOf("") }
    var savingManual by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { JcefHolder.initInBackground() }

    val app = if (ready) JcefHolder.app() else null
    val browserHolder = remember(ready) {
        if (app == null) null
        else runCatching {
            val client: CefClient = app.createClient()
            val browser: CefBrowser = client.createBrowser(PikPakWebCredential.LOGIN_URL, false, false)
            PikPakBrowserHolder(client, browser)
        }.onFailure { Log.e(TAG, "create browser failed", it) }.getOrNull()
    }

    DisposableEffect(browserHolder) {
        onDispose {
            runCatching { browserHolder?.browser?.close(true) }
            runCatching { browserHolder?.client?.dispose() }
        }
    }

    LaunchedEffect(browserHolder) {
        val holder = browserHolder ?: return@LaunchedEffect
        if (!viewModel.isAddingAccount) return@LaunchedEffect
        delay(800)
        runCatching {
            SwingUtilities.invokeLater {
                runCatching {
                    holder.browser.executeJavaScript(
                        PikPakWebCredential.CLEAR_SESSION_SCRIPT,
                        PikPakWebCredential.LOGIN_URL,
                        0
                    )
                }
            }
        }
        delay(300)
        runCatching { SwingUtilities.invokeLater { runCatching { holder.browser.reload() } } }
    }

    // 轮询 Cookie 桥自动识别登录态
    LaunchedEffect(browserHolder) {
        val holder = browserHolder ?: return@LaunchedEffect
        var lastFailed = ""
        var lastFailedTs = 0L
        while (true) {
            delay(POLL_INTERVAL_MS)
            if (saving) continue
            runCatching {
                SwingUtilities.invokeLater {
                    holder.browser.executeJavaScript(
                        PikPakWebCredential.COOKIE_BRIDGE_SCRIPT,
                        PikPakWebCredential.LOGIN_URL,
                        0
                    )
                }
            }
            delay(COOKIE_SETTLE_MS)
            val currentUrl = runCatching { holder.browser.url }.getOrNull()
            if (!PikPakWebCredential.isTrustedUrl(currentUrl)) continue
            val raw = withContext(Dispatchers.IO) { collectPikPakWebCredential() }
            if (raw.isNullOrBlank() || PikPakWebCredential.parse(raw) == null) continue
            val now = System.currentTimeMillis()
            if (raw == lastFailed && now - lastFailedTs < SAME_CREDENTIAL_RETRY_MS) continue
            saving = true
            val saved = try {
                viewModel.saveWebCredential(raw)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            } finally {
                saving = false
            }
            if (saved) {
                SnackbarController.show("PikPak 登录成功")
                onSaved()
                break
            } else {
                Log.w(TAG, "PikPak 网页凭据校验未通过，稍后重试")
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
                    Text(text = "PikPak 网页登录", style = MaterialTheme.typography.titleMedium)
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (saving) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在校验登录态…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    } else {
                        Icon(Icons.Outlined.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = if (browserHolder == null) {
                                "内嵌浏览器初始化中…（访问受限时请开启系统代理）"
                            } else {
                                "请在下方网页中登录 PikPak，登录成功后自动识别"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (browserHolder != null) {
                    SwingPanel(
                        factory = {
                            object : JPanel(BorderLayout()) {
                                override fun doLayout() {
                                    super.doLayout()
                                    val canvas = browserHolder.browser.uiComponent
                                    if (canvas.width != width || canvas.height != height ||
                                        canvas.x != 0 || canvas.y != 0
                                    ) {
                                        canvas.setBounds(0, 0, width, height)
                                    }
                                }
                            }.apply {
                                background = java.awt.Color.WHITE
                                add(browserHolder.browser.uiComponent, BorderLayout.CENTER)
                                addComponentListener(object : java.awt.event.ComponentAdapter() {
                                    override fun componentResized(e: java.awt.event.ComponentEvent) {
                                        browserHolder.browser.uiComponent.setBounds(0, 0, width, height)
                                    }
                                })
                                SwingUtilities.invokeLater { validate() }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        background = Color.White
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("内嵌浏览器不可用，请使用下方「手动粘贴登录凭据」", style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }

            OutlinedButton(
                onClick = { pasteDialog = true },
                enabled = !saving && !savingManual,
                modifier = Modifier.fillMaxWidth().padding(12.dp)
            ) {
                Icon(Icons.Outlined.ContentPaste, contentDescription = null)
                Spacer(modifier = Modifier.size(6.dp))
                Text("手动粘贴登录凭据")
            }
        }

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
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .widthIn(min = 280.dp, max = 560.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {}
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Icon(Icons.Outlined.ContentPaste, contentDescription = null)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("手动粘贴登录凭据", style = MaterialTheme.typography.titleLarge)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "在浏览器登录 mypikpak.com 后，粘贴 localStorage 中 credentials 的整段 JSON 或裸 refresh_token：",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = pasteInput,
                            onValueChange = { pasteInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("粘贴 credentials JSON 或 refresh_token…") },
                            minLines = 4,
                            maxLines = 8
                        )
                        TextButton(onClick = {
                            val text = DesktopActions.readClipboard().orEmpty()
                            if (text.isNotBlank()) pasteInput = text else SnackbarController.show("剪贴板为空")
                        }) { Text("从剪贴板粘贴") }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = { if (!savingManual) pasteDialog = false },
                                enabled = !savingManual
                            ) { Text("取消") }
                            Spacer(modifier = Modifier.size(8.dp))
                            Button(
                                enabled = pasteInput.isNotBlank() && !savingManual,
                                onClick = {
                                    scope.launch {
                                        savingManual = true
                                        try {
                                            val saved = viewModel.saveWebCredential(pasteInput.trim())
                                            if (saved) {
                                                SnackbarController.show("PikPak 登录成功")
                                                pasteDialog = false
                                                onSaved()
                                            } else {
                                                SnackbarController.show("凭据无效或已过期，请确认代理已开启及内容完整")
                                            }
                                        } finally {
                                            savingManual = false
                                        }
                                    }
                                }
                            ) {
                                if (savingManual) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Text("保存")
                            }
                        }
                    }
                }
            }
        }
    }
}

private class PikPakBrowserHolder(val client: CefClient, val browser: CefBrowser)

private fun collectPikPakWebCredential(): String? {
    return runCatching {
        val manager = CefCookieManager.getGlobalManager()
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        manager.visitAllCookies(object : CefCookieVisitor {
            override fun visit(cookie: CefCookie, count: Int, total: Int, delete: BoolRef): Boolean {
                val domain = cookie.domain ?: ""
                val name = cookie.name ?: ""
                if ((domain.contains("mypikpak.com") || domain.contains("pikpak.io")) &&
                    (name.startsWith(PikPakWebCredential.CRED_COOKIE_PREFIX) ||
                        name == PikPakWebCredential.CRED_COOKIE_COUNT)
                ) {
                    map[name] = cookie.value ?: ""
                }
                return true
            }
        })
        Thread.sleep(300)
        val count = map[PikPakWebCredential.CRED_COOKIE_COUNT]?.trim()?.toIntOrNull()
        if (count == null || count <= 0 || count > 64) {
            null
        } else {
            val parts = (0 until count).map { map["${PikPakWebCredential.CRED_COOKIE_PREFIX}$it"] }
            if (parts.any { it == null }) null
            else java.net.URLDecoder.decode(parts.joinToString(""), "UTF-8")
        }
    }.getOrNull()
}
