package com.anr.trace.demo

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Process
import com.anr.trace.AnrMonitor

class DemoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            getSystemService(ActivityManager::class.java).runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }?.processName
        }
        if (processName == applicationInfo.processName) AnrMonitor.init(this)
    }
}
