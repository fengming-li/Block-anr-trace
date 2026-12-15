package com.anr.trace.utils

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** 获取当前进程名，用于多进程隔离。 */
internal object ProcessNameProvider {
    @Volatile
    private var cached: String? = null

    fun current(context: Context): String {
        cached?.let { return it }
        val name = resolve(context)
        cached = name
        return name
    }

    private fun resolve(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { android.app.Application.getProcessName() }
                .getOrNull()
                ?.let { return it }
        }
        runCatching {
            val pid = android.os.Process.myPid()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        }.getOrNull()?.let { return it }
        return context.packageName
    }
}

