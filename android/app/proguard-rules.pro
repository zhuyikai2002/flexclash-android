# ─────────────────────────────────────────────────────────────
# Mihomo 内核（gomobile bind）保护规则
#
# 核心风险：gomobile 通过 JNI 的 RegisterNatives 按「类名 + 方法名」静态绑定，
# 一旦 R8 重命名或裁剪 Mobile 的 native 方法，运行时会抛 UnsatisfiedLinkError。
# 因此必须显式 keep 整个 gomobile 运行时与生成的绑定类。
# ─────────────────────────────────────────────────────────────

# gomobile 生成的 Java 绑定类（含 native 方法，JNI 按名字查找）
-keep class com.flexclash.core.mobile.** { *; }

# gomobile 运行时（Seq / Universe / 代理对象机制，依赖反射与 JNI）
-keep class go.** { *; }

# 通用兜底：任何含 native 方法的类都不得被重命名
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 生成的代理类由 gomobile 通过反射构造，需保留构造器
-keepclassmembers class * implements com.flexclash.core.mobile.** {
    <init>(...);
}

# ────────────────────────────────────────���────────────────────
# 应用自身
# ─────────────────────────────────────────────────────────────

# CoreBridge 是 L3 跨语言门面，由 CoreService / Compose 通过状态流驱动。
# 虽然当前无反射调用，但保留其公开 API 可防止后续 R8 裁剪引发难排查的 NoSuchMethodError。
-keep class com.flexclash.android.core.CoreBridge { *; }
-keep class com.flexclash.android.core.CoreState { *; }
-keep class com.flexclash.android.core.LogLine { *; }
-keep class com.flexclash.android.core.CoreStatus { *; }

# 前台服务由系统按 Manifest 声明实例化
-keep class com.flexclash.android.core.CoreService { *; }

# VpnService 同理由系统实例化，且 protect() 通过 gomobile 代理被 Go 侧反射调用
-keep class com.flexclash.android.vpn.FlexVpnService { *; }

# 行号与源文件信息在 release 崩溃栈中有价值
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile