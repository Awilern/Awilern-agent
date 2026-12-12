// ============================================================================
// settings.gradle.kts —— 可整块替换（交付物 ⑤）
// ============================================================================
// 用法：放到底座工程根目录，覆盖原 settings.gradle。
//
// 关键改动：
//   1. pluginManagement 与 dependencyResolutionManagement 都加了国内镜像，
//      否则在国内网络下拉依赖会非常慢甚至超时
//   2. 删掉 jitpack / google-services，减少同步失败点
//   3. 只保留 :app 一个模块（底座是多模块的话，这里统一收成单模块）
// ============================================================================

pluginManagement {
    repositories {
        // 国内镜像优先，失败自动回落官方仓库
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}

rootProject.name = "AwilernChat"
include(":app")
