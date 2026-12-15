/*
 * Minimal SIGQUIT bridge inspired by Tencent Matrix SignalAnrTracer (BSD-3-Clause).
 * This implementation intentionally excludes xhook, trace-file interception and native backtrace.
 * The signal handler only writes a fixed-size record to a non-blocking pipe.
 */

#include <jni.h>

#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

namespace {

// Kotlin 包名迁移时，FindClass 和下方 JNI 导出符号必须同步，否则 native 桥会静默降级。
constexpr char kBridgeClass[] = "com/anr/trace/SignalAnrBridge";
constexpr char kSignalCatcherName[] = "Signal Catcher";
constexpr size_t kAltStackSize = 64 * 1024;

constexpr jint kInstalled = 0;
constexpr jint kAlreadyInstalled = 1;
constexpr jint kSignalCatcherNotFound = -1;
constexpr jint kPipeCreateFailed = -2;
constexpr jint kWorkerCreateFailed = -3;
constexpr jint kAltStackFailed = -4;
constexpr jint kSigactionFailed = -5;
constexpr jint kSignalUnblockFailed = -6;

struct SignalRecord {
    int32_t signal_number;
    int32_t signal_code;
    int32_t sender_pid;
    int32_t sender_uid;
    int32_t receiver_tid;
    int64_t monotonic_millis;
};

static_assert(sizeof(SignalRecord) <= PIPE_BUF, "SignalRecord must fit in an atomic pipe write");

JavaVM* g_vm = nullptr;
jclass g_bridge_class = nullptr;
jmethodID g_on_sigquit = nullptr;

pthread_mutex_t g_install_mutex = PTHREAD_MUTEX_INITIALIZER;
pthread_t g_worker{};
std::atomic<bool> g_worker_running{false};
bool g_worker_created = false;
bool g_installed = false;

int g_pipe_read = -1;
// Android 的 sig_atomic_t 本身就是 int，保留信号安全类型即可，无需在 fd API 调用处重复转换。
volatile sig_atomic_t g_pipe_write = -1;
volatile sig_atomic_t g_handler_enabled = 0;

struct sigaction g_old_sigquit_action{};
sigset_t g_old_install_thread_mask{};
bool g_mask_saved = false;

stack_t g_old_alt_stack{};
void* g_owned_alt_stack = nullptr;
bool g_alt_stack_changed = false;

/**
 * 返回signal_catcher线程的pid，用来后续的quit信号转发。
 * @return
 */
int find_signal_catcher_tid() {
    char task_dir_path[64];
    snprintf(task_dir_path, sizeof(task_dir_path), "/proc/%d/task", getpid());
    DIR* task_dir = opendir(task_dir_path);
    if (task_dir == nullptr) return -1;

    int result = -1;
    dirent* entry = nullptr;
    while ((entry = readdir(task_dir)) != nullptr) {
        char* end = nullptr;
        const long tid_long = strtol(entry->d_name, &end, 10);
        if (end == entry->d_name || *end != '\0' || tid_long <= 0) continue;

        char comm_path[96];
        snprintf(
            comm_path,
            sizeof(comm_path),
            "/proc/%d/task/%ld/comm",
            getpid(),
            tid_long
        );
        const int fd = open(comm_path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;

        char name[64]{};
        const ssize_t count = read(fd, name, sizeof(name) - 1);
        close(fd);
        if (count <= 0) continue;
        name[count] = '\0';
        char* newline = strchr(name, '\n');
        if (newline != nullptr) *newline = '\0';

        if (strcmp(name, kSignalCatcherName) == 0) {
            result = static_cast<int>(tid_long);
            break;
        }
    }
    closedir(task_dir);
    return result;
}

/**
 * 收到signal信号是要转发出去，不然应用不会进行anr-dump的.
 * @return
 */
bool forward_to_signal_catcher() {
    int tid = find_signal_catcher_tid();
    if (tid <= 0) return false;
    if (syscall(SYS_tgkill, getpid(), tid, SIGQUIT) == 0) return true;

    // Signal Catcher 极少数情况下会重建；重新扫描一次再转发。
    if (errno == ESRCH) {
        tid = find_signal_catcher_tid();
        return tid > 0 && syscall(SYS_tgkill, getpid(), tid, SIGQUIT) == 0;
    }
    return false;
}

/**
 * 告诉java
 * @param record
 * @param forwarded
 */
void notify_java(const SignalRecord& record, bool forwarded) {
    if (g_vm == nullptr || g_bridge_class == nullptr || g_on_sigquit == nullptr) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    const jint env_status = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (env_status == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (env_status != JNI_OK) {
        return;
    }

    env->CallStaticVoidMethod(
        g_bridge_class,
        g_on_sigquit,
        record.sender_pid,
        record.sender_uid,
        record.signal_code,
        record.receiver_tid,
        record.monotonic_millis,
        static_cast<jboolean>(forwarded)
    );
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (attached) {
        g_vm->DetachCurrentThread();
    }
}

void* worker_main(void*) {
    // Worker 必须保持 SIGQUIT blocked，确保进程信号只投递到安装线程的 handler。
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGQUIT);
    pthread_sigmask(SIG_BLOCK, &set, nullptr);

    while (g_worker_running.load(std::memory_order_acquire)) {
        SignalRecord record{};
        const ssize_t count = read(g_pipe_read, &record, sizeof(record));
        if (count == static_cast<ssize_t>(sizeof(record))) {
            if (record.signal_number != SIGQUIT) continue;
            // 先转发给 ART，避免 Java 判定或调度延迟系统 trace。
            const bool forwarded = forward_to_signal_catcher();
            notify_java(record, forwarded);
            continue;
        }
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) break;
    }
    return nullptr;
}

void sigquit_handler(int signal_number, siginfo_t* info, void*) {
    const int saved_errno = errno;
    const int write_fd = g_pipe_write;
    if (g_handler_enabled != 0 && write_fd >= 0) {
        timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        SignalRecord record{
            signal_number,
            info != nullptr ? info->si_code : 0,
            info != nullptr ? info->si_pid : 0,
            info != nullptr ? static_cast<int32_t>(info->si_uid) : 0,
            // handler 中只采集接收 TID；名字解析和日志留给 worker，避免不安全的 JNI/日志调用。
            gettid(),
            // LL 字面量确保秒数在乘法前按 64 位提升，兼容 32 位 ABI。
            ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL,
        };
        // write 是 async-signal-safe；pipe 满时允许丢弃候选，不能在 handler 内阻塞。
        const ssize_t ignored = write(write_fd, &record, sizeof(record));
        (void) ignored;
    }
    errno = saved_errno;
}

bool install_alt_stack() {
    if (sigaltstack(nullptr, &g_old_alt_stack) != 0) return false;
    if ((g_old_alt_stack.ss_flags & SS_DISABLE) == 0 &&
        g_old_alt_stack.ss_sp != nullptr &&
        g_old_alt_stack.ss_size >= kAltStackSize) {
        return true;
    }

    g_owned_alt_stack = calloc(1, kAltStackSize);
    if (g_owned_alt_stack == nullptr) return false;
    stack_t new_stack{};
    new_stack.ss_sp = g_owned_alt_stack;
    new_stack.ss_size = kAltStackSize;
    if (sigaltstack(&new_stack, nullptr) != 0) {
        free(g_owned_alt_stack);
        g_owned_alt_stack = nullptr;
        return false;
    }
    g_alt_stack_changed = true;
    return true;
}

void restore_alt_stack() {
    if (!g_alt_stack_changed) return;
    sigaltstack(&g_old_alt_stack, nullptr);
    free(g_owned_alt_stack);
    g_owned_alt_stack = nullptr;
    g_alt_stack_changed = false;
}

void stop_worker() {
    if (!g_worker_created) return;
    g_worker_running.store(false, std::memory_order_release);
    const int write_fd = g_pipe_write;
    g_pipe_write = -1;
    if (write_fd >= 0) close(write_fd); // 唤醒 blocking read，使 worker 退出。
    pthread_join(g_worker, nullptr);
    g_worker_created = false;
    if (g_pipe_read >= 0) {
        close(g_pipe_read);
        g_pipe_read = -1;
    }
}

void restore_sigquit_handler_if_owned() {
    struct sigaction current{};
    if (sigaction(SIGQUIT, nullptr, &current) != 0) return;
    const bool ours = (current.sa_flags & SA_SIGINFO) != 0 &&
        current.sa_sigaction == sigquit_handler;
    if (ours) {
        sigaction(SIGQUIT, &g_old_sigquit_action, nullptr);
    }
}

void uninstall_locked() {
    if (!g_installed) return;
    g_handler_enabled = 0;
    restore_sigquit_handler_if_owned();
    if (g_mask_saved) {
        pthread_sigmask(SIG_SETMASK, &g_old_install_thread_mask, nullptr);
        g_mask_saved = false;
    }
    stop_worker();
    restore_alt_stack();
    g_installed = false;
}

} // namespace

/**
 *  安装关键信号.
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_anr_trace_SignalAnrBridge_nativeInstall(JNIEnv*, jobject) {
    pthread_mutex_lock(&g_install_mutex);
    if (g_installed) {
        pthread_mutex_unlock(&g_install_mutex);
        return kAlreadyInstalled;
    }

    // 若 ART Signal Catcher 不存在，拒绝安装，避免截获后无法恢复系统 trace 链路。
    if (find_signal_catcher_tid() <= 0) {
        pthread_mutex_unlock(&g_install_mutex);
        return kSignalCatcherNotFound;
    }

    int pipe_fds[2];
    if (pipe2(pipe_fds, O_CLOEXEC) != 0) {
        pthread_mutex_unlock(&g_install_mutex);
        return kPipeCreateFailed;
    }
    g_pipe_read = pipe_fds[0];
    g_pipe_write = pipe_fds[1];
    const int flags = fcntl(g_pipe_write, F_GETFL, 0);
    if (flags < 0 || fcntl(g_pipe_write, F_SETFL, flags | O_NONBLOCK) != 0) {
        close(g_pipe_read);
        close(g_pipe_write);
        g_pipe_read = -1;
        g_pipe_write = -1;
        pthread_mutex_unlock(&g_install_mutex);
        return kPipeCreateFailed;
    }

    // 创建 worker 前先 block SIGQUIT，使 worker 继承 blocked mask。
    sigset_t sigquit_set;
    sigemptyset(&sigquit_set);
    sigaddset(&sigquit_set, SIGQUIT);
    if (pthread_sigmask(SIG_BLOCK, &sigquit_set, &g_old_install_thread_mask) != 0) {
        close(g_pipe_read);
        close(g_pipe_write);
        g_pipe_read = -1;
        g_pipe_write = -1;
        pthread_mutex_unlock(&g_install_mutex);
        return kSignalUnblockFailed;
    }
    g_mask_saved = true;

    g_worker_running.store(true, std::memory_order_release);
    if (pthread_create(&g_worker, nullptr, worker_main, nullptr) != 0) {
        g_worker_running.store(false, std::memory_order_release);
        pthread_sigmask(SIG_SETMASK, &g_old_install_thread_mask, nullptr);
        g_mask_saved = false;
        close(g_pipe_read);
        close(g_pipe_write);
        g_pipe_read = -1;
        g_pipe_write = -1;
        pthread_mutex_unlock(&g_install_mutex);
        return kWorkerCreateFailed;
    }
    g_worker_created = true;

    if (!install_alt_stack()) {
        stop_worker();
        pthread_sigmask(SIG_SETMASK, &g_old_install_thread_mask, nullptr);
        g_mask_saved = false;
        pthread_mutex_unlock(&g_install_mutex);
        return kAltStackFailed;
    }

    if (sigaction(SIGQUIT, nullptr, &g_old_sigquit_action) != 0) {
        stop_worker();
        restore_alt_stack();
        pthread_sigmask(SIG_SETMASK, &g_old_install_thread_mask, nullptr);
        g_mask_saved = false;
        pthread_mutex_unlock(&g_install_mutex);
        return kSigactionFailed;
    }

    struct sigaction action{};
    sigemptyset(&action.sa_mask);
    action.sa_sigaction = sigquit_handler;
    action.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART;
    if (sigaction(SIGQUIT, &action, nullptr) != 0) {
        stop_worker();
        restore_alt_stack();
        pthread_sigmask(SIG_SETMASK, &g_old_install_thread_mask, nullptr);
        g_mask_saved = false;
        pthread_mutex_unlock(&g_install_mutex);
        return kSigactionFailed;
    }

    // 只在安装线程（应为主线程）解除 SIGQUIT block，保证进程信号进入我们的 handler。
    sigset_t active_mask = g_old_install_thread_mask;
    sigdelset(&active_mask, SIGQUIT);
    if (pthread_sigmask(SIG_SETMASK, &active_mask, nullptr) != 0) {
        sigaction(SIGQUIT, &g_old_sigquit_action, nullptr);
        stop_worker();
        restore_alt_stack();
        pthread_sigmask(SIG_SETMASK, &g_old_install_thread_mask, nullptr);
        g_mask_saved = false;
        pthread_mutex_unlock(&g_install_mutex);
        return kSignalUnblockFailed;
    }

    g_handler_enabled = 1;
    g_installed = true;
    pthread_mutex_unlock(&g_install_mutex);
    return kInstalled;
}

extern "C" JNIEXPORT void JNICALL
Java_com_anr_trace_SignalAnrBridge_nativeUninstall(JNIEnv*, jobject) {
    pthread_mutex_lock(&g_install_mutex);
    uninstall_locked();
    pthread_mutex_unlock(&g_install_mutex);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;

    jclass local_class = env->FindClass(kBridgeClass);
    if (local_class == nullptr) return JNI_ERR;
    g_bridge_class = static_cast<jclass>(env->NewGlobalRef(local_class));
    env->DeleteLocalRef(local_class);
    if (g_bridge_class == nullptr) return JNI_ERR;

    g_on_sigquit = env->GetStaticMethodID(g_bridge_class, "onNativeSigQuit", "(IIIIJZ)V");
    if (g_on_sigquit == nullptr) return JNI_ERR;
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void*) {
    pthread_mutex_lock(&g_install_mutex);
    uninstall_locked();
    pthread_mutex_unlock(&g_install_mutex);

    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK &&
        g_bridge_class != nullptr) {
        env->DeleteGlobalRef(g_bridge_class);
    }
    g_bridge_class = nullptr;
    g_on_sigquit = nullptr;
    g_vm = nullptr;
}
