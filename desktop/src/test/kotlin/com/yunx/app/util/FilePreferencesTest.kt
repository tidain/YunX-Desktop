package com.yunx.app.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FilePreferencesTest {

    private val dir: File = Files.createTempDirectory("yunx-prefs-test").toFile()
    private val oldPrefsDir: String? = System.getProperty("yunx.prefs.dir")
    private val oldMigrate: String? = System.getProperty("yunx.prefs.migrate")

    init {
        // 单测不触碰本机真实注册表
        System.setProperty("yunx.prefs.migrate", "0")
    }

    @After
    fun cleanup() {
        if (oldPrefsDir == null) System.clearProperty("yunx.prefs.dir")
        else System.setProperty("yunx.prefs.dir", oldPrefsDir)
        if (oldMigrate == null) System.clearProperty("yunx.prefs.migrate")
        else System.setProperty("yunx.prefs.migrate", oldMigrate)
        dir.deleteRecursively()
    }

    @Test
    fun writesAndReadsNestedNodesInFiles() {
        System.setProperty("yunx.prefs.dir", dir.absolutePath)
        val factory = FilePreferencesFactory()
        val root = factory.userRoot()
        val settings = root.node("yunx/settings")
        settings.put("dark_mode", "2")
        settings.putInt("max_concurrent_uploads", 5)
        settings.putBoolean("download_debug", true)

        assertEquals("2", settings.get("dark_mode", null))
        assertEquals(5, settings.getInt("max_concurrent_uploads", 0))
        assertTrue(settings.getBoolean("download_debug", false))

        val file = File(dir, "yunx%2Fsettings.properties")
        assertTrue("节点应落盘为 properties 文件", file.isFile)
        assertTrue(file.readText().contains("dark_mode=2"))

        // 同一目录再次获取返回同一实例（节点缓存一致），子节点可按文件枚举
        assertSame(settings, factory.userRoot().node("yunx/settings"))
        assertTrue(root.node("yunx").childrenNames().contains("settings"))

        settings.remove("dark_mode")
        assertNull(settings.get("dark_mode", null))
        settings.removeNode()
        assertFalse(root.node("yunx").nodeExists("settings"))
    }

    @Test
    fun decodesLegacyRegistryJavaPreferencesEncoding() {
        // JDK WindowsPreferences.toJavaValueString：大写字母带 / 前缀、\ 表示 /、// 表示 \、/uXXXX 表示 Unicode 码元
        assertEquals("ABCabc012", PortablePrefsMigrator.decodeJavaPrefsText("/A/B/Cabc012"))
        assertEquals("https://v4.gh-proxy.org/", PortablePrefsMigrator.decodeJavaPrefsText("https:\\\\v4.gh-proxy.org\\"))
        assertEquals("中文", PortablePrefsMigrator.decodeJavaPrefsText("/u4e2d/u6587"))
        assertEquals("a\\b", PortablePrefsMigrator.decodeJavaPrefsText("a//b"))
    }

    @Test
    fun systemRootIsSeparateFromUserRoot() {
        System.setProperty("yunx.prefs.dir", dir.absolutePath)
        val factory = FilePreferencesFactory()
        factory.userRoot().put("shared_key", "user-value")
        factory.systemRoot().put("shared_key", "system-value")
        assertEquals("user-value", factory.userRoot().get("shared_key", null))
        assertEquals("system-value", factory.systemRoot().get("shared_key", null))
    }
}
