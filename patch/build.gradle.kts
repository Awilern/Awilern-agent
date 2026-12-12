// ============================================================================
// 根 build.gradle.kts —— 可整块替换（交付物 ⑤）
// ============================================================================
// 用法：放到底座工程根目录，覆盖原 build.gradle（Groovy）。
// 原文件里的 `buildscript { dependencies { classpath 'com.google.gms:google-services' } }`
// 必须删掉——那是 Firebase 用的，本 App 不需要。
// ============================================================================

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// 清空构建产物用；日常不用
tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
