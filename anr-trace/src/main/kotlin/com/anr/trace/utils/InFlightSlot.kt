package com.anr.trace.utils

import java.util.concurrent.atomic.AtomicReference

/** 单槽持有判定令牌或采集请求；按身份释放，避免旧轮次清除新请求。 */
internal class InFlightSlot<T : Any> {
    private val active = AtomicReference<T?>()
    val current: T? get() = active.get()

    fun trySet(value: T): Boolean = active.compareAndSet(null, value)

    fun clear(expected: T): Boolean = active.compareAndSet(expected, null)

    fun clear() {
        active.set(null)
    }
}
