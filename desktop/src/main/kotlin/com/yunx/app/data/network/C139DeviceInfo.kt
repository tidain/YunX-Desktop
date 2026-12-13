package com.yunx.app.data.network

import com.yunx.app.AppContext
import java.awt.Toolkit
import java.util.Locale
import java.util.UUID

/**
 * 139 个人云盘口令 XML 接口使用的运行时设备信息（桌面版）。
 *
 * **不要在常量里写死厂商、型号、分辨率或设备 ID**：这些字段既因机器而异，也可能暴露
 * 协作者/抓包者的真实设备。桌面端没有 Android 的 Context，改为从 JVM 系统属性与屏幕
 * 取厂商、型号、系统版本、分辨率与语言；设备 ID 使用本机首次运行时随机生成并持久化的值
 * （与 [Pan123DeviceId] 同一套 [AppContext.miscPrefs] 思路），不读取任何硬件标识。
 *
 * 该动态生成只用于口令 XML 请求；原有的普通分享/个人盘固定设备头
 * （[C139Constants.SHARE_X_DEVICEINFO] 等）保持原样，避免改变线上协议行为。
 *
 * 关于 `android <版本>`：口令端点是 App 专用协议，`x-DeviceInfo` / `x-yun-user-agent`
 * 的字段格式固定含 `android <系统版本>`，这里填宿主系统版本（如 Windows 10.0.22631）。
 * 服务端只按字段位取值，不校验它与 UA 是否同源（已实测）。
 */
data class C139DeviceInfo(
    val appVersion: String,
    val manufacturer: String,
    val model: String,
    val deviceId: String,
    val osVersion: String,
    val screen: String,
    val language: String,
    val channel: String,
    val mmSource: String
) {
    /** 口令 XML 接口的 `x-DeviceInfo` / `x-yun-client-info` 共用的 App 格式。 */
    fun appDeviceInfo(): String =
        "1|127.0.0.1|1|$appVersion|$manufacturer|$model|$deviceId|" +
            "02-00-00-00-00-00|android $osVersion|$screen|$language||||$mmSource|0|"

    /** 口令 XML 接口的 `x-yun-user-agent`。 */
    fun appUserAgent(): String = "android|$model|android $osVersion|mCloud$appVersion-$mmSource"

    companion object {
        private const val KEY_DEVICE_ID = "c139_installation_id"
        private const val FALLBACK_ID = "00000000000000000000000000000000"
        private val HEX32 = Regex("^[0-9a-f]{32}$")

        @Volatile
        private var cachedDeviceId: String? = null

        /** 从系统属性、屏幕与本地安装 ID 生成请求头信息。 */
        fun from(): C139DeviceInfo = C139DeviceInfo(
            appVersion = C139Constants.SHARE_CODE_APP_VERSION,
            manufacturer = sanitizeField(
                System.getProperty("os.name").orEmpty().ifBlank { "Desktop" }
            ),
            model = sanitizeField(
                "Desktop-" + System.getProperty("os.arch").orEmpty().ifBlank { "x64" }
            ),
            deviceId = installationId(),
            osVersion = sanitizeField(
                System.getProperty("os.version").orEmpty().ifBlank { "Unknown" }
            ),
            screen = screenSize(),
            language = sanitizeField(Locale.getDefault().language.ifBlank { "zh" }),
            channel = C139Constants.SHARE_CODE_APP_CHANNEL,
            mmSource = C139Constants.SHARE_CODE_MM_SOURCE
        )

        /** 仅供未注入 provider 的测试/异常路径；不会读取或伪造真实设备信息。 */
        fun fallback(): C139DeviceInfo = C139DeviceInfo(
            appVersion = C139Constants.SHARE_CODE_APP_VERSION,
            manufacturer = "Desktop",
            model = "Desktop",
            deviceId = FALLBACK_ID,
            osVersion = "Unknown",
            screen = "0X0",
            language = "zh",
            channel = C139Constants.SHARE_CODE_APP_CHANNEL,
            mmSource = C139Constants.SHARE_CODE_MM_SOURCE
        )

        /** 本机安装 ID：首次调用生成 32 位十六进制并落盘，此后跨启动复用 */
        private fun installationId(): String {
            cachedDeviceId?.let { return it }
            synchronized(this) {
                cachedDeviceId?.let { return it }
                val prefs = AppContext.miscPrefs
                val saved = prefs.get(KEY_DEVICE_ID, null)?.takeIf { HEX32.matches(it) }
                if (saved != null) {
                    cachedDeviceId = saved
                    return saved
                }
                val generated = UUID.randomUUID().toString().replace("-", "")
                prefs.put(KEY_DEVICE_ID, generated)
                cachedDeviceId = generated
                return generated
            }
        }

        /** 主屏分辨率；无图形环境（无头服务器 / 测试）时回退 0X0，不抛异常 */
        private fun screenSize(): String = runCatching {
            val size = Toolkit.getDefaultToolkit().screenSize
            "${size.width}X${size.height}"
        }.getOrDefault("0X0")

        private fun sanitizeField(value: String): String =
            value.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim()
    }
}
