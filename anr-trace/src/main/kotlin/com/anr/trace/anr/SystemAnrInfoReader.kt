package com.anr.trace.anr

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import com.anr.trace.SystemAnrInfo

//read-获取系统cpu负载信息。
internal object SystemAnrInfoReader {
    fun read(context: Context): SystemAnrInfo {
        val base = SystemAnrInfo("PENDING", System.currentTimeMillis(), SystemClock.uptimeMillis(), Process.myPid())
        return try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return base.copy(status = "ERROR", error = "ActivityManager unavailable")
            val info = manager.processesInErrorState?.firstOrNull {
                it.pid == base.pid && it.condition == ActivityManager.ProcessErrorStateInfo.NOT_RESPONDING
            } ?: return base
            // 保留系统报告原文，不能只转成 Boolean 后丢掉原因、负载及 CPU 信息。
            base.copy(status = "AVAILABLE", processName = info.processName, uid = info.uid,
                condition = info.condition, tag = info.tag, shortMsg = info.shortMsg, longMsg = info.longMsg)
        } catch (error: Exception) {
            base.copy(status = "ERROR", error = error.javaClass.simpleName)
        }
    }
}
