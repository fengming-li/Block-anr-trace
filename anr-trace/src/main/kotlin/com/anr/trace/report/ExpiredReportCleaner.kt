package com.anr.trace.report

import java.io.File

/** 复用存储线程清理报告；提交方不访问目录，不等待扫描，也不等待磁盘删除。 */
internal class ExpiredReportCleaner(
    private val queue: EventStorageQueue,
    private val directory: () -> File,
    private val wallTimeMillis: () -> Long = System::currentTimeMillis,
) {
    fun enqueue(maxAgeMillis: Long): Boolean = runCatching {
        queue.submit {
            // 文件访问失败只放弃本次清理，不能影响后续报告写入。
            runCatching {
                val deadline = wallTimeMillis() - maxAgeMillis
                directory().listFiles()?.forEach { file ->
                    if (file.lastModified() < deadline) file.delete()
                }
            }
        }
    }.getOrDefault(false)
}
