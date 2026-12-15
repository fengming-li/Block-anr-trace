package com.anr.trace

import androidx.annotation.Keep

/** 系统当前 ANR 摘要；longMsg 可能含系统负载/CPU 统计，但不是完整 ART 线程 trace。 */
@Keep
data class SystemAnrInfo(
    val status: String,
    val captureWallTime: Long,
    val captureUptime: Long,
    val pid: Int,
    val processName: String? = null,
    val uid: Int? = null,
    val condition: Int? = null,
    val tag: String? = null,
    val shortMsg: String? = null,
    val longMsg: String? = null,
    val error: String? = null,
    val source: String = "ActivityManager.getProcessesInErrorState",
) {
    val available: Boolean get() = status == "AVAILABLE"
}
