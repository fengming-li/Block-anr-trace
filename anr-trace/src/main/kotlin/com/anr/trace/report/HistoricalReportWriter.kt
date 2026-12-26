package com.anr.trace.report

import com.anr.trace.anr.HistoricalAnrReport
import com.anr.trace.asReport
import com.anr.trace.utils.getDefaultGson
import com.anr.trace.utils.toJson
import java.io.File
import java.io.FileOutputStream

internal object HistoricalReportWriter {
    fun write(directory: File, report: HistoricalAnrReport): File {
        check(directory.isDirectory || directory.mkdirs())
        val payload = report.asReport()
        val file = payload.fileIn(directory)
        // 去重偏好写入失败时仍会重试；系统可能已回收原文，不能用空/错误结果覆盖已落盘现场。
        if (!report.trace.isFinal) {
            if (file.isFile) return file
            legacyFile(directory, report.eventId).takeIf { it.isFile }?.let { return it }
        }
        val pending = File(directory, "${file.name}.pending")
        try {
            FileOutputStream(pending).use { output ->
                val writer = output.bufferedWriter(Charsets.UTF_8)
                // 直接流式序列化，避免再生成一份包含整个 trace 的 JSON 字符串。
                getDefaultGson(false).toJson(payload, writer)
                writer.flush()
                output.fd.sync()
            }
            // 在同一目录原子发布，上传枚举只看 .json，不暴露半写文件。
            check(pending.renameTo(file)) { "Cannot publish historical ANR report" }
            // 升级前留下的同一份退出报告，只在新原文成功落盘后替换。
            if (report.trace.isFinal) legacyFile(directory, report.eventId).delete()
            // 原文迟到后可能从未关联升级为已关联。成功发布新文件后再移除本次退出旧的占位文件。
            if (report.eventId != report.exitId && report.trace.isFinal) {
                payload.fileIn(directory, report.exitId).delete()
                legacyFile(directory, report.exitId).delete()
            }
            return file
        } finally {
            pending.delete()
        }
    }

    private fun legacyFile(directory: File, id: String) = File(directory, "ANR-EXIT-SystemInfo-$id.json")
}
