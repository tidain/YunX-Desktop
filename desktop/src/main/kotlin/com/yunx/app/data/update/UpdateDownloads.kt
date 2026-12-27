package com.yunx.app.data.update

import com.yunx.app.data.db.DownloadTaskEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** 仅对应用更新去重，不改变普通下载允许重复添加的行为。 */
internal class UpdateDownloads(private val listTasks: suspend () -> List<DownloadTaskEntity>) {
    private val mutex = Mutex()

    /** 检查和入队必须串行，避免连续点击时两个请求都查不到任务。 */
    suspend fun enqueueIfAbsent(directUrl: String, enqueue: suspend () -> Unit): Boolean = mutex.withLock {
        val exists = withContext(Dispatchers.IO) {
            listTasks().any { task ->
                // 镜像地址为「以 / 结尾的前缀 + GitHub 原始直链」，切换镜像后仍能识别。
                if (task.url != directUrl && !task.url.endsWith("/$directUrl")) return@any false
                when (task.status) {
                    DownloadTaskEntity.STATUS_PENDING,
                    DownloadTaskEntity.STATUS_DOWNLOADING,
                    DownloadTaskEntity.STATUS_PAUSED -> true
                    DownloadTaskEntity.STATUS_COMPLETED -> File(task.savePath).isFile
                    else -> false
                }
            }
        }
        if (exists) return@withLock false
        enqueue()
        true
    }
}
