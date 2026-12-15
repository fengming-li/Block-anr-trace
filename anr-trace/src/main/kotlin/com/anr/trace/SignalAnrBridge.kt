package com.anr.trace

import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.Keep
import com.anr.trace.utils.AnrLog
import java.io.File

/** SIGQUIT 的稳定字段；回调发生在 native 预创建 worker 线程。 */
@Keep
data class SigQuitEvent(
    val senderPid: Int,
    val senderUid: Int,
    val signalCode: Int,
    val receivedUptimeMillis: Long,
    val forwardedToSignalCatcher: Boolean,
)

/** Minimal SIGQUIT bridge，不包含 Matrix 的 xhook trace 抄取和 native backtrace。 */
@Keep
object SignalAnrBridge {

    enum class InstallStatus {
        INSTALLED,
        ALREADY_INSTALLED,
        LIBRARY_LOAD_FAILED,
        SIGNAL_CATCHER_NOT_FOUND,
        PIPE_CREATE_FAILED,
        WORKER_CREATE_FAILED,
        ALT_STACK_FAILED,
        SIGACTION_FAILED,
        SIGNAL_UNBLOCK_FAILED,
        INSTALL_THREAD_INVALID,
        UNKNOWN_FAILED,
    }

    fun interface Listener {
        fun onSigQuit(event: SigQuitEvent)
    }


    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var installed: Boolean = false

    private val libraryLoaded: Boolean = runCatching {
        // 与 CMake 的 anr-trace 目标保持一致，避免改名后找不到共享库而失去 SIGQUIT 采集。
        System.loadLibrary("anr-trace")
        true
    }.getOrDefault(false)

    @Synchronized
    fun install(listener: Listener): InstallStatus {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return InstallStatus.INSTALL_THREAD_INVALID
        }
        this.listener = listener
        if (installed) return InstallStatus.ALREADY_INSTALLED
        if (!libraryLoaded) return InstallStatus.LIBRARY_LOAD_FAILED

        val status = nativeInstall().toInstallStatus()
        installed = status == InstallStatus.INSTALLED || status == InstallStatus.ALREADY_INSTALLED
        if (!installed) {
            this.listener = null
        }
        return status
    }

    fun uninstall() {
        listener = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            uninstallOnMainThread()
        } else {
            // signal mask 与 alternate stack 都是线程私有状态，必须回到安装线程恢复。
            mainHandler.post(::uninstallOnMainThread)
        }
    }

    @Synchronized
    private fun uninstallOnMainThread() {
        if (!installed || !libraryLoaded) return
        nativeUninstall()
        installed = false
    }

    fun isInstalled(): Boolean = installed

    /** 由 native worker 调用；接收线程诊断和事件转交都留在 worker，避免依赖主线程恢复。 */
    @Keep
    @JvmStatic
    private fun onNativeSigQuit(
        senderPid: Int,
        senderUid: Int,
        signalCode: Int,
        receiverTid: Int,
        receivedUptimeMillis: Long,
        forwarded: Boolean,
    ) {
        logSignalReceiverThread(receiverTid)
        listener?.onSigQuit(
            SigQuitEvent(
                senderPid = senderPid,
                senderUid = senderUid,
                signalCode = signalCode,
                receivedUptimeMillis = receivedUptimeMillis,
                forwardedToSignalCatcher = forwarded,
            )
        )
    }

    /**
     * 它和信号处理是不同的线程.
     * receiverTid: 信号接收线程
     * workerTid：信号消费线程.
     */
    private fun logSignalReceiverThread(receiverTid: Int) {
        // 当前回调在线程 worker 上，必须使用 handler 传来的 TID；诊断失败不能阻断原信号通知。
        runCatching {
            val isMainThread = receiverTid == Process.myPid()
            val receiverName = if (isMainThread) {
                Looper.getMainLooper().thread.name
            } else {
                runCatching { File("/proc/self/task/$receiverTid/comm").readText().trim() }
                    .getOrDefault("unknown").ifEmpty { "unknown" }
            }
            AnrLog.v("AnrSignalThread receiverTid=$receiverTid receiverName=$receiverName " +
                "isMainThread=$isMainThread workerTid=${Process.myTid()}")
        }
    }

    private external fun nativeInstall(): Int
    private external fun nativeUninstall()

    private fun Int.toInstallStatus(): InstallStatus = when (this) {
        0 -> InstallStatus.INSTALLED
        1 -> InstallStatus.ALREADY_INSTALLED
        -1 -> InstallStatus.SIGNAL_CATCHER_NOT_FOUND
        -2 -> InstallStatus.PIPE_CREATE_FAILED
        -3 -> InstallStatus.WORKER_CREATE_FAILED
        -4 -> InstallStatus.ALT_STACK_FAILED
        -5 -> InstallStatus.SIGACTION_FAILED
        -6 -> InstallStatus.SIGNAL_UNBLOCK_FAILED
        else -> InstallStatus.UNKNOWN_FAILED
    }
}
