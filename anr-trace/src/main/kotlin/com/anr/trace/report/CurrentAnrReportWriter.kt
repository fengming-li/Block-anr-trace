package com.anr.trace.report

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState
import com.anr.trace.SingleEventReport
import com.anr.trace.asReport
import com.anr.trace.utils.getDefaultGson
import com.anr.trace.utils.toJson
import java.io.File
import java.io.FileOutputStream

internal object CurrentAnrReportWriter {
    fun write(directory: File, event: AnrEvent): File {
        require(event.state == AnrState.ANR)
        return event.asReport().writeAtomically(directory)
    }
}

/** 临时文件写完后原子发布，读取方只会看到完整报告。 */
internal fun SingleEventReport.writeAtomically(directory: File): File {
    check(directory.isDirectory || directory.mkdirs())
    val file = fileIn(directory)
    val pending = File(directory, "${file.name}.pending")
    try {
        FileOutputStream(pending).use { output ->
            val writer = output.bufferedWriter(Charsets.UTF_8)
            getDefaultGson(false).toJson(this, writer)
            writer.flush()
            output.fd.sync()
        }
        check(pending.renameTo(file)) { "Cannot publish ${file.name}" }
        return file
    } finally {
        pending.delete()
    }
}
