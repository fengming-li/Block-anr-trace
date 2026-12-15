# JNI 通过固定类名和 @JvmStatic 方法回调，保留桥接类及 native 方法。
-keep class com.anr.trace.SignalAnrBridge { *; }

# Core 事件模型通过 Gson 反射落盘，保留显式 @Keep 类型的字段结构。
-keep @androidx.annotation.Keep class com.anr.trace.** { *; }

# 外部报告读取工具可能按类名和方法名反射枚举文件，混淆后也要保留入口。
-keep,allowoptimization class com.anr.trace.AnrMonitor {
    public static java.util.List pendingEventFiles();
}
