package com.anr.trace.demo

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 每次点击建立一次连接，结束、连接失败或页面销毁时解绑。 */
internal class BinderWaitScenario(
    private val context: Context,
    private val onFinished: (Int) -> Unit,
) : ServiceConnection {
    private val main = Handler(Looper.getMainLooper())
    private val connectionTimeout = Runnable { finish(R.string.binder_unavailable) }
    private var registered = false

    fun start() {
        val intent = Intent(context, BinderWaitService::class.java)
        val accepted = context.bindService(intent, this, Context.BIND_AUTO_CREATE)
        registered = true
        if (accepted) main.postDelayed(connectionTimeout, 5_000L) else finish(R.string.binder_unavailable)
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!registered) return
        main.removeCallbacks(connectionTimeout)
        val service = IWaitService.Stub.asInterface(binder)
        main.post { if (registered) finish(waitForRemoteReply(service)) }
    }

    private fun waitForRemoteReply(service: IWaitService): Int {
        val callback = object : IUiAckCallback.Stub() {
            override fun awaitMainThreadAck(): Boolean {
                val ack = CountDownLatch(1)
                Log.i(DEMO_LOG_TAG, "客户端 ${Thread.currentThread().name} 等待主线程确认")
                main.post { ack.countDown() }
                return ack.await(BINDER_WAIT_SECONDS.toLong(), TimeUnit.SECONDS)
            }
        }
        return try {
            Log.i(DEMO_LOG_TAG, "客户端主线程同步等待远端 Binder 返回")
            if (service.requestClientAck(callback)) R.string.binder_ack_received else R.string.binder_wait_done
        } catch (error: Exception) {
            Log.w(DEMO_LOG_TAG, "Binder 调用失败", error)
            R.string.binder_unavailable
        }
    }

    override fun onNullBinding(name: ComponentName) = finish(R.string.binder_unavailable)
    override fun onBindingDied(name: ComponentName) = finish(R.string.binder_unavailable)
    override fun onServiceDisconnected(name: ComponentName) = finish(R.string.binder_unavailable)

    private fun finish(result: Int) {
        if (!registered) return
        close()
        onFinished(result)
    }

    fun close() {
        main.removeCallbacks(connectionTimeout)
        if (registered) {
            registered = false
            context.unbindService(this)
        }
    }
}
