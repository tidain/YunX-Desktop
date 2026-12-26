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
                val root = FilePreferences(null, "", dir, "", user)
                PortablePrefsMigrator.migrateIfNeeded(dir, root)
                root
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

    init {
        loadFromDisk()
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
        synchronized(this) {
            props.setProperty(key, value)
            saveToDisk()
        }
    }

    override fun getSpi(key: String): String? = synchronized(this) { props.getProperty(key) }

    override fun removeSpi(key: String) {
        synchronized(this) {
            props.remove(key)
            saveToDisk()
        }
    }

    override fun removeNodeSpi() {
        runCatching { file.delete() }
    }

    override fun keysSpi(): Array<String> = synchronized(this) { props.stringPropertyNames().toTypedArray() }

    override fun childrenNamesSpi(): Array<String> {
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

    override fun childSpi(name: String): AbstractPreferences =
        FilePreferences(this, name, dir, if (path.isEmpty()) name else "$path/$name", user)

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
 */
internal object PortablePrefsMigrator {
    fun migrateIfNeeded(dir: File, targetRoot: Preferences) {
        val marker = File(dir, ".registry-migrated")
        if (marker.exists()) return
        runCatching {
            if (hasLegacyRegistryNode()) {
                val cls = Class.forName("java.util.prefs.WindowsPreferences")
                val method = cls.getDeclaredMethod("getUserRoot")
                method.isAccessible = true
                val oldRoot = method.invoke(null) as? Preferences
                if (oldRoot != null && "yunx" in oldRoot.childrenNames()) {
                    copyTree(oldRoot.node("yunx"), targetRoot.node("yunx"), 0)
                    runCatching { targetRoot.flush() }
                }
            }
        }
        runCatching {
            dir.mkdirs()
            marker.writeText("migrated")
        }
    }

    /**
     * 先只读探测旧注册表节点是否存在（JNA，不写注册表）。
     *
     * ★ 不能直接调 `WindowsPreferences.getUserRoot()`：新电脑上 `HKCU\Software\JavaSoft\Prefs`
     *   不存在时，它会在初始化时反复尝试「重建」该注册表节点并狂打 WARNING（实测上千行日志、耗数秒），
     *   等于便携版首次启动又去碰注册表（#78 明确要彻底不依赖注册表）。
     */
    private fun hasLegacyRegistryNode(): Boolean = runCatching {
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return false
        com.sun.jna.platform.win32.Advapi32Util.registryKeyExists(
            com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER,
            "Software\\JavaSoft\\Prefs\\yunx"
        )
    }.getOrDefault(false)

    private fun copyTree(src: Preferences, dst: Preferences, depth: Int) {
        if (depth > 8) return
        runCatching {
            src.keys().forEach { key -> src.get(key, null)?.let { dst.put(key, it) } }
            src.childrenNames().forEach { child -> copyTree(src.node(child), dst.node(child), depth + 1) }
        }
    }
}
