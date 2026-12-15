package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState
import com.anr.trace.asReport
import com.anr.trace.utils.getDefaultGson
import com.anr.trace.utils.toJson
import java.io.File
import java.io.FileOutputStream

internal object CurrentAnrReportWriter {
    fun write(directory: File, event: AnrEvent): File {
        require(event.state == AnrState.ANR)
        check(directory.isDirectory || directory.mkdirs())
        val payload = event.asReport()
        val file = payload.fileIn(directory)
        val pending = File(directory, "${file.name}.pending")
        try {
            FileOutputStream(pending).use { output ->
                val writer = output.bufferedWriter(Charsets.UTF_8)
                getDefaultGson(false).toJson(payload, writer)
                writer.flush()
                output.fd.sync()
            }
            // 同一 eventId 的系统摘要可能迟到，原子替换可防止上传读取到半份 JSON。
            check(pending.renameTo(file)) { "Cannot publish current ANR report" }
            return file
        } finally {
            pending.delete()
        }
    }
}
