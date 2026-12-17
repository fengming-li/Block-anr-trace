package com.anr.trace.demo

import android.os.Handler
import android.os.SystemClock

internal object MessageFlood {
    const val COUNT = 100
    const val WORK_MS = 100L

    fun start(main: Handler, onProgress: (Int) -> Unit) {
        // 全部立即入队，每条任务有自己的 Looper 分发边界。
        repeat(COUNT) { index ->
            main.post {
                SystemClock.sleep(WORK_MS)
                onProgress(index + 1)
            }
        }
    }
}
