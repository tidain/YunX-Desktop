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
 * 偏好存储：把 `java.util.prefs` 从 Windows 注册表改写到本地文件（所有版本统一，#78）。
 *
 * ★ 为什么需要：Windows 上 `Preferences.userRoot()` 落在 `HKCU\Software\JavaSoft\Prefs\yunx\*`，
 *   把便携包放到 U 盘 / 换一台电脑后注册表里没有任何设置：下载内核变回默认、储存目录与主题等
 *   全部丢失；安装版换 Windows 用户也会丢。
 * ★ 启用方式：启动器始终通过 `-Djava.util.prefs.PreferencesFactory=…` 启用本工厂；
 *   便携版额外传 `-Dyunx.prefs.dir=<root>/data/prefs`；安装版/开发运行走默认
 *   `<数据根目录>/prefs`（`%USERPROFILE%\.yunx-desktop\prefs`，可用 `YUNX_DESKTOP_DATA_DIR` 覆盖）。
 *
 * 存储布局：每个偏好节点一个 `.properties` 文件（节点路径 URL 编码，如 `yunx/settings` →
 * `yunx%2Fsettings.properties`）；写入直接落盘（设置项很少，换来拔 U 盘/断电不丢最后改动）。
 * 首次启用时把旧注册表里的 `yunx` 节点树迁移过来（JNA 只读；首次启动迁移并提示重启，
 * 第二次启动校验完整性后再删除注册表条目）。
 */
class FilePreferencesFactory : PreferencesFactory {

    override fun userRoot(): Preferences = rootFor(userDir(), user = true)

    override fun systemRoot(): Preferences = rootFor(File(userDir(), "system"), user = false)

    private fun userDir(): File {
        val configured = System.getProperty("yunx.prefs.dir")?.takeIf { it.isNotBlank() }
        val dir = if (configured != null) File(configured) else defaultBaseDir()
        runCatching { dir.mkdirs() }
        return dir
    }

    /** 安装版/开发运行默认偏好像素目录：<数据根目录>/prefs（与 AppContext.dataDir 同源） */
    private fun defaultBaseDir(): File {
        val dataRoot = System.getenv("YUNX_DESKTOP_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(System.getProperty("user.home", "."), ".yunx-desktop")
        return File(dataRoot, "prefs")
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
    private const val MARKER_DONE = ".registry-migrated"
    private const val MARKER_PENDING = ".registry-restart-pending"
    private const val MANIFEST_FILE = ".registry-migration-manifest"

    /** JDK `java.util.prefs.Base64.intToAltBase64`（用于含非 ASCII 字符的节点/键名） */
    private const val ALT_B64 = "!\"#\$%&'(),-.:;<>@[]^_`{|}~abcdefghijklmnopqrstuvwxyz0123456789+?"

    /**
     * 第一次启动完成迁移后置 true：界面提示用户重启软件。
     * 第二次启动会校验本地文件中的数据完整性，校验通过才删除旧注册表条目。
     */
    @Volatile
    var restartRequiredForMigration: Boolean = false
        private set

    private class MigratedEntry(val nodePath: String, val key: String, val value: String)

    private fun migrationDisabled(): Boolean = System.getProperty("yunx.prefs.migrate") == "0"

    /** 迁移/校验期间构造的临时 FilePreferences 根会再次触发本方法：用线程内重入保护直接跳过。 */
    private val inProgress = ThreadLocal.withInitial { false }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private fun isLegacyRegistryPresent(): Boolean =
        runCatching {
            com.sun.jna.platform.win32.Advapi32Util.registryKeyExists(
                com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, REG_ROOT
            )
        }.getOrDefault(false)

    fun migrateIfNeeded(dir: File, targetRoot: Preferences) {
        if (migrationDisabled() || inProgress.get()) return
        inProgress.set(true)
        try {
            migrateIfNeededInternal(dir, targetRoot)
        } finally {
            inProgress.set(false)
        }
    }

    private fun migrateIfNeededInternal(dir: File, targetRoot: Preferences) {
        val doneMarker = File(dir, MARKER_DONE)
        if (doneMarker.exists()) return
        val pendingMarker = File(dir, MARKER_PENDING)
        val manifestFile = File(dir, MANIFEST_FILE)

        if (pendingMarker.exists()) {
            // 第二次启动：先逐项校验文件里的迁移结果（读盘重算），可用才删除旧注册表条目
            runCatching { finishPendingMigration(dir, pendingMarker, manifestFile, doneMarker) }
            return
        }

        // 第一次启动：只复制到本地文件并写清单 + 待重启标记；注册表先保留（等第二次启动校验后再删）
        runCatching {
            if (!isWindows() || !isLegacyRegistryPresent()) {
                dir.mkdirs()
                doneMarker.writeText("none")
                return@runCatching
            }
            val entries = mutableListOf<MigratedEntry>()
            collectRegistryEntries(REG_ROOT, "yunx", entries, 0)
            entries.forEach { e -> targetRoot.node(e.nodePath).put(e.key, e.value) }
            runCatching { targetRoot.flush() }
            if (!writeManifest(manifestFile, entries) || !verifyMigratedData(dir, manifestFile)) {
                runCatching { manifestFile.delete() }
                return@runCatching
            }
            pendingMarker.writeText(entries.size.toString())
            restartRequiredForMigration = true
        }.onFailure {
            // 迁移中途失败：不写待重启标记/清单，注册表原样保留，下次启动重新迁移
            runCatching { manifestFile.delete(); pendingMarker.delete() }
        }
    }

    private fun finishPendingMigration(
        dir: File,
        pendingMarker: File,
        manifestFile: File,
        doneMarker: File
    ) {
        // 完整性校验：清单里每条 (节点, 键, 值) 都必须能从落盘的 .properties 重新读出一致结果
        if (!verifyMigratedData(dir, manifestFile)) return
        if (isLegacyRegistryPresent()) deleteRegistryTree(REG_ROOT)
        if (isLegacyRegistryPresent()) return   // 删除失败：保留 pending，下次启动再试
        pendingMarker.delete()
        manifestFile.delete()
        dir.mkdirs()
        doneMarker.writeText("migrated")
    }

    /** 递归只读收集注册表节点树（JNA），不修改注册表。 */
    private fun collectRegistryEntries(
        regPath: String,
        nodePath: String,
        out: MutableList<MigratedEntry>,
        depth: Int
    ) {
        if (depth > 8) return
        com.sun.jna.platform.win32.Advapi32Util
            .registryGetValues(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, regPath)
            .forEach { (rawName, rawValue) ->
                if (rawName.isNotEmpty() && rawValue != null) {
                    out += MigratedEntry(
                        nodePath,
                        decodeJavaPrefsText(rawName),
                        decodeJavaPrefsText(rawValue.toString())
                    )
                }
            }
        com.sun.jna.platform.win32.Advapi32Util
            .registryGetKeys(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, regPath)
            .forEach { rawSub ->
                val childName = decodeJavaPrefsName(rawSub)
                if (childName.isNotEmpty()) {
                    collectRegistryEntries("$regPath\\$rawSub", "$nodePath/$childName", out, depth + 1)
                }
            }
    }

    /** 清单格式：每行 base64(节点路径) TAB base64(键) TAB base64(值)，顺序固定便于比较。 */
    private fun writeManifest(file: File, entries: List<MigratedEntry>): Boolean = runCatching {
        val enc = java.util.Base64.getEncoder()
        val text = buildString {
            entries.sortedWith(compareBy({ it.nodePath }, { it.key })).forEach { e ->
                append(enc.encodeToString(e.nodePath.toByteArray(Charsets.UTF_8))).append('\t')
                append(enc.encodeToString(e.key.toByteArray(Charsets.UTF_8))).append('\t')
                append(enc.encodeToString(e.value.toByteArray(Charsets.UTF_8))).append('\n')
            }
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
        file.isFile
    }.getOrDefault(false)

    private fun readManifest(file: File): List<MigratedEntry>? {
        if (!file.isFile) return null
        return runCatching {
            val dec = java.util.Base64.getDecoder()
            file.readLines().filter { it.isNotBlank() }.map { line ->
                val parts = line.split('\t')
                require(parts.size == 3)
                MigratedEntry(
                    String(dec.decode(parts[0]), Charsets.UTF_8),
                    String(dec.decode(parts[1]), Charsets.UTF_8),
                    String(dec.decode(parts[2]), Charsets.UTF_8)
                )
            }
        }.getOrNull()
    }

    /** 从磁盘重新构造一份文件偏好，逐条核对清单数据是否完整可读（不依赖内存缓存）。 */
    private fun verifyMigratedData(dir: File, manifestFile: File): Boolean {
        val entries = readManifest(manifestFile) ?: return false
        if (entries.isEmpty()) {
            // 空注册表节点也可能迁移 0 条；此时至少确认能正常打开根与 yunx 节点
            return runCatching {
                val fresh = FilePreferences(null, "", dir, "", user = true)
                fresh.node("yunx").childrenNames()
                true
            }.getOrDefault(false)
        }
        return runCatching {
            val fresh = FilePreferences(null, "", dir, "", user = true)
            entries.all { e ->
                val actual = fresh.node(e.nodePath).get(e.key, null)
                actual == e.value
            }
        }.getOrDefault(false)
    }

    /** 自底向上删除注册表节点树（Windows 的 RegDeleteKey 要求先删空子键）。 */
    private fun deleteRegistryTree(regPath: String) {
        com.sun.jna.platform.win32.Advapi32Util
            .registryGetKeys(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, regPath)
            .forEach { sub -> deleteRegistryTree("$regPath\\$sub") }
        com.sun.jna.platform.win32.Advapi32Util
            .registryDeleteKey(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, regPath)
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
