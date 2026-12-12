# ============================================================================
# proguard-rules.pro —— 发布构建混淆规则（交付物 ⑤）
# ============================================================================
# 用法：放到底座工程 app/ 目录。
#
# 为什么需要这些规则：
#   1. kotlinx.serialization 靠生成的序列化器工作，混淆会把类名改掉，
#      导致 @Serializable 的数据类反序列化失败（表现为「数据全丢」）
#   2. OkHttp 内部用了反射与可选依赖，需要保留
#   3. 混淆日志里不要留下端点地址
# ============================================================================

# ---------------------------------------------------------------------------
# 1. 保留数据模型（序列化用）
# ---------------------------------------------------------------------------
# 本 App 所有 @Serializable 类都在 com.awilern.chat.data 与 auth 下
-keep class com.awilern.chat.data.** { *; }
-keep class com.awilern.chat.auth.** { *; }
-keepclassmembers class com.awilern.chat.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.awilern.chat.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# kotlinx.serialization 运行时
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.awilern.chat.**$$serializer { *; }

# ---------------------------------------------------------------------------
# 2. OkHttp / Okio
# ---------------------------------------------------------------------------
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
# OkHttp 的可选平台实现（在 Android 上走不到，但混淆期需要知道）
-keepnames class okhttp3.internal.platform.Platform
-keepclassmembers class okhttp3.internal.platform.** { *; }
# 保留 TLS 相关，避免某些 ROM 上 SSL 初始化失败
-keep class org.conscrypt.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**

# ---------------------------------------------------------------------------
# 3. 协程
# ---------------------------------------------------------------------------
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# ---------------------------------------------------------------------------
# 4. 保留行号（崩溃栈可读），但抹掉源文件名
# ---------------------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---------------------------------------------------------------------------
# 5. 不要在混淆产物里留下调试信息
# ---------------------------------------------------------------------------
# 移除所有 android.util.Log 调用（发布构建的 Logx 已经在代码里关了，这是双保险）
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
    public static *** i(...);
}

# ---------------------------------------------------------------------------
# 6. 反射用到的类（Compose 与 ViewModel 工厂）
# ---------------------------------------------------------------------------
-keep class androidx.lifecycle.ViewModel { *; }
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
