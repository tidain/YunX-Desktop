package com.yunx.app.data.update

import com.yunx.app.data.db.DownloadTaskEntity
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateDownloadsTest {
    @get:Rule val folder = TemporaryFolder()

    private val url = "https://github.com/tidain/YunX-Desktop/releases/download/v1.3.5/setup.exe"
    private val task = DownloadTaskEntity(url = url, fileName = "setup.exe")

    @Test
    fun pendingDownloadingAndPausedTasksAreReusedAcrossMirrors() = runBlocking {
        for (status in listOf(DownloadTaskEntity.STATUS_PENDING, DownloadTaskEntity.STATUS_DOWNLOADING,
            DownloadTaskEntity.STATUS_PAUSED)) {
            val downloads = UpdateDownloads { listOf(task.copy(url = "https://mirror.example/gh/$url", status = status)) }
            assertFalse(downloads.enqueueIfAbsent(url) { error("不应重复入队") })
        }
    }

    @Test
    fun completedTaskOnlyBlocksWhileFileExists() = runBlocking {
        val file = folder.newFile(task.fileName)
        val completed = task.copy(status = DownloadTaskEntity.STATUS_COMPLETED, savePath = file.absolutePath)
        val downloads = UpdateDownloads { listOf(completed) }
        assertFalse(downloads.enqueueIfAbsent(url) { error("已有安装包") })
        assertTrue(file.delete())
        assertTrue(downloads.enqueueIfAbsent(url) {})
    }

    @Test
    fun failedTasksOtherVersionsAndPortablePackagesDoNotBlock() = runBlocking {
        val downloads = UpdateDownloads {
            listOf(
                task.copy(status = DownloadTaskEntity.STATUS_FAILED),
                task.copy(url = url.replace("1.3.5", "1.3.4")),
                task.copy(url = url.replace("setup.exe", "portable.zip"))
            )
        }
        assertTrue(downloads.enqueueIfAbsent(url) {})
    }

    @Test
    fun concurrentClicksOnlyEnqueueOnceAndRemovalAllowsRetry() = runBlocking {
        val tasks = mutableListOf<DownloadTaskEntity>()
        val downloads = UpdateDownloads { tasks.toList() }
        coroutineScope {
            repeat(5) {
                launch {
                    downloads.enqueueIfAbsent(url) {
                        yield()
                        tasks.add(task)
                    }
                }
            }
        }
        assertEquals(listOf(task), tasks)
        tasks.clear()
        assertTrue(downloads.enqueueIfAbsent(url) { tasks.add(task) })
        assertEquals(listOf(task), tasks)
    }
}
