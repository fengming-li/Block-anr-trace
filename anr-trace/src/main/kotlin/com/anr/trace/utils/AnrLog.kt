package com.anr.trace.utils

import android.util.Log

/**
 * 库内统一日志出口。
 *
 * 统一使用 verbose 级别与固定 tag：监控库属于旁路能力，其自身日志不应污染线上主日志，
 * 同时固定 tag 便于按关键字检索采集是否生效。
 */
internal object AnrLog {

    private const val TAG = "AnrMonitor"

    fun v(message: String) {
        Log.v(TAG, message)
    }
}
