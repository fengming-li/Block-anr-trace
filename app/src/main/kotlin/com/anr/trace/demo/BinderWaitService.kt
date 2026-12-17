package com.anr.trace.demo

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal const val BINDER_WAIT_SECONDS = 9
internal const val DEMO_LOG_TAG = "AnrTraceDemo"

class BinderWaitService : Service() {
    private val service = object : IWaitService.Stub() {
        override fun requestClientAck(callback: IUiAckCallback): Boolean {
            // 换一个线程发同步回调，避免嵌套 Binder 事务重入正在等返回的客户端主线程。
            val reply = FutureTask {
                Log.i(DEMO_LOG_TAG, "远端工作线程发起同步回调")
                callback.awaitMainThreadAck()
            }
            Thread(reply, "demo-remote-callback").start()
            return try {
                reply.get(BINDER_WAIT_SECONDS + 4L, TimeUnit.SECONDS)
            } catch (error: Exception) {
                reply.cancel(true)
                throw IllegalStateException("远端未收到客户端回调结果", error)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = service
}
