package com.yunx.app.util

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.prefs.AbstractPreferences
import java.util.prefs.Preferences
import java.util.prefs.PreferencesFactory

/**
 * 便携版偏好存储：把 `java.util.prefs` 从 Windows 注册表改写到程序目录下的文件（#78）。
 *
 * ★ 为什么需要：Windows 上 `Preferences.userRoot()` 落在 `HKCU\Software\JavaSoft\Prefs\yunx\*`，
 *   把便携包放到 U 盘 / 换一台电脑后注册表里没有任何设置：下载内核变回默认、储存目录与主题等
 *   全部丢失。便携版由启动器通过 `-Djava.util.prefs.PreferencesFactory=…` 与
 *   `-Dyunx.prefs.dir=<root>/data/prefs` 启用本工厂，安装版/开发运行不设置，继续走注册表。
 *
 * 存储布局：每个偏好节点一个 `.properties` 文件（节点路径 URL 编码，如 `yunx/settings` →
 * `yunx%2Fsettings.properties`）；写入直接落盘（设置项很少，换来拔 U 盘/断电不丢最后改动）。
 * 首次启用时把旧注册表里的 `yunx` 节点树迁移过来（需要启动器传 `--add-opens`，失败则安静跳过）。
 */
class FilePreferencesFactory : PreferencesFactory {

    override fun userRoot(): Preferences = rootFor(userDir(), user = true)

    override fun systemRoot(): Preferences = rootFor(File(userDir(), "system"), user = false)

    private fun userDir(): File {
        val configured = System.getProperty("yunx.prefs.dir")?.takeIf { it.isNotBlank() }
        val dir = if (configured != null) File(configured)
        else File(System.getProperty("user.home", "."), ".yunx-desktop/prefs")
        runCatching { dir.mkdirs() }
        return dir
    }

    companion object {
        private val roots = ConcurrentHashMap<String, Preferences>()

        private fun rootFor(dir: File, user: Boolean): Preferences {
            val key = (if (user) "user:" else "system:") +
                runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            return roots.getOrPut(key) {
                // 迁移不在工厂方法里做：此时 Preferences 类仍处于静态初始化中，
                // 反射 WindowsPreferences 会因类初始化递归失败。留到首次 node 访问时再迁（见 ensureRootMigrated）。
                FilePreferences(null, "", dir, "", user)
            }
        }
    }
}

/** 文件实现的偏好节点（只保留本项目用到的 node/key 树，不实现系统级同步）。 */
internal class FilePreferences(
    parent: FilePreferences?,
    name: String,
    private val dir: File,
    private val path: String,
    private val user: Boolean
) : AbstractPreferences(parent, name) {

    private val file = File(dir, fileName(path))
    private val props = Properties()
    /** 仅根节点使用：首次访问时把旧注册表设置迁移到文件（只做一次） */
    @Volatile
    private var rootMigrationChecked = false

    init {
        loadFromDisk()
    }

    /**
     * 根节点首次被 `.node(...)` / 读写时触发一次旧注册表迁移。
     *
     * ★ 不能放在 [FilePreferencesFactory.userRoot] 里：那一刻 `java.util.prefs.Preferences`
     *   还在静态初始化，反射加载 `WindowsPreferences` 会因类初始化递归拿不到 root、迁移静默失败。
     */
    private fun ensureRootMigrated() {
        if (path.isNotEmpty() || rootMigrationChecked) return
        rootMigrationChecked = true
        PortablePrefsMigrator.migrateIfNeeded(dir, this)
    }

    @Synchronized
    private fun loadFromDisk() {
        runCatching {
            props.clear()
            if (file.isFile) file.inputStream().use { props.load(it) }
        }
    }

    @Synchronized
    private fun saveToDisk() {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.outputStream().use { props.store(it, "YunX portable preferences") }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    override fun putSpi(key: String, value: String) {
        ensureRootMigrated()
        synchronized(this) {
            props.setProperty(key, value)
            saveToDisk()
        }
    }

    override fun getSpi(key: String): String? {
        ensureRootMigrated()
        return synchronized(this) { props.getProperty(key) }
    }

    override fun removeSpi(key: String) {
        synchronized(this) {
            props.remove(key)
            saveToDisk()
        }
    }

    override fun removeNodeSpi() {
        runCatching { file.delete() }
    }

    override fun keysSpi(): Array<String> {
        ensureRootMigrated()
        return synchronized(this) { props.stringPropertyNames().toTypedArray() }
    }

    override fun childrenNamesSpi(): Array<String> {
        ensureRootMigrated()
        val prefix = if (path.isEmpty()) "" else "$path/"
        val names = LinkedHashSet<String>()
        dir.listFiles()?.forEach { f ->
            if (!f.name.endsWith(".properties") || f.name == ROOT_FILE) return@forEach
            val decoded = decodeNodePath(f.name.removeSuffix(".properties")) ?: return@forEach
            when {
                prefix.isEmpty() -> names += decoded.substringBefore('/')
                decoded.startsWith(prefix) -> {
                    val rest = decoded.removePrefix(prefix)
                    if (rest.isNotEmpty()) names += rest.substringBefore('/')
                }
            }
        }
        return names.toTypedArray()
    }

    override fun childSpi(name: String): AbstractPreferences {
        ensureRootMigrated()
        return FilePreferences(this, name, dir, if (path.isEmpty()) name else "$path/$name", user)
    }

    override fun flushSpi() = saveToDisk()

    override fun syncSpi() = loadFromDisk()

    override fun isUserNode(): Boolean = user

    companion object {
        private const val ROOT_FILE = "root.properties"

        private fun fileName(path: String): String =
            if (path.isEmpty()) ROOT_FILE
            else URLEncoder.encode(path, "UTF-8").replace("+", "%20") + ".properties"

        private fun decodeNodePath(encoded: String): String? =
            runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
    }
}

/**
 * 旧便携版把设置存在注册表；切到文件偏好后首次启动把 `HKCU\Software\JavaSoft\Prefs\yunx` 整棵迁移过来。
 * 只迁一次（写 `.registry-migrated` 标记）；新电脑上注册表为空，迁移为空操作。
 *
 * ★ 用 JNA **只读**读取注册表，不反射 `WindowsPreferences`：
 *   - 自定义 PreferencesFactory 下 `WindowsPreferences.isUserNode()` 为 false，子节点会去开 HKLM 直接报错；
 *   - 即使能开，也会在 `Preferences` 类初始化期间触发它「重建」注册表节点的副作用。
 *   这里按 JDK `WindowsPreferences.toJavaValueString / toJavaName` 的编码规则自行解码。
 */
internal object PortablePrefsMigrator {
    private const val REG_ROOT = "Software\\JavaSoft\\Prefs\\yunx"

    /** JDK `java.util.prefs.Base64.intToAltBase64`（用于含非 ASCII 字符的节点/键名） */
    private const val ALT_B64 = "!\"#\$%&'(),-.:;<>@[]^_`{|}~abcdefghijklmnopqrstuvwxyz0123456789+?"

    fun migrateIfNeeded(dir: File, targetRoot: Preferences) {
        val marker = File(dir, ".registry-migrated")
        if (marker.exists()) return
        runCatching {
            if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return@runCatching
            if (!com.sun.jna.platform.win32.Advapi32Util.registryKeyExists(
                    com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, REG_ROOT
                )
            ) {
                return@runCatching
            }
            copyRegistryTree(REG_ROOT, targetRoot.node("yunx"), 0)
            runCatching { targetRoot.flush() }
        }
        runCatching {
            dir.mkdirs()
            marker.writeText("migrated")
        }
    }

    private fun copyRegistryTree(regPath: String, dst: Preferences, depth: Int) {
        if (depth > 8) return
        runCatching {
            com.sun.jna.platform.win32.Advapi32Util
                .registryGetValues(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, regPath)
                .forEach { (rawName, rawValue) ->
                    if (rawName.isNotEmpty() && rawValue != null) {
                        dst.put(decodeJavaPrefsText(rawName), decodeJavaPrefsText(rawValue.toString()))
                    }
                }
        }
        runCatching {
            com.sun.jna.platform.win32.Advapi32Util
                .registryGetKeys(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, regPath)
                .forEach { rawSub ->
                    val childName = decodeJavaPrefsName(rawSub)
                    if (childName.isNotEmpty()) {
                        copyRegistryTree("$regPath\\$rawSub", dst.node(childName), depth + 1)
                    }
                }
        }
    }

    /** 节点/键名解码：`/!` 开头为 altBase64（UTF-16BE），其余同值编码规则。 */
    internal fun decodeJavaPrefsName(raw: String): String =
        if (raw.startsWith("/!")) decodeAltBase64(raw.substring(2)) else decodeJavaPrefsText(raw)

    /** 值解码：`\`→`/`，`/` 后接大写字母表示该字母，`//`→`\`，`/uXXXX` 为 Unicode 码元。 */
    internal fun decodeJavaPrefsText(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            var ch = raw[i]
            if (ch == '/') {
                val next = if (i + 1 < raw.length) raw[i + 1] else ' '
                if (next == 'u') {
                    if (i + 6 > raw.length) break
                    val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                    if (code == null) {
                        i++
                        continue
                    }
                    ch = code.toChar()
                    i += 5
                } else if (next in 'A'..'Z') {
                    ch = next
                    i++
                } else if (next == '/') {
                    ch = '\\'
                    i++
                }
            } else if (ch == '\\') {
                ch = '/'
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun decodeAltBase64(s: String): String {
        val clean = s.trimEnd('=')
        val bytes = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val idx = ALT_B64.indexOf(c)
            if (idx < 0) return s
            buffer = (buffer shl 6) or idx
            bits += 6
            if (bits >= 8) {
                bits -= 8
                bytes.write((buffer ushr bits) and 0xFF)
            }
        }
        val data = bytes.toByteArray()
        val sb = StringBuilder(data.size / 2)
        var i = 0
        while (i + 1 < data.size) {
            sb.append((((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)).toChar())
            i += 2
        }
        return sb.toString()
    }
}
