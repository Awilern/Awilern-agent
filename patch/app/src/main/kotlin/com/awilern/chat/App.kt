package com.awilern.chat

import android.app.Application

/**
 * 应用入口。
 *
 * 设计意图与顺序：
 * 1. **先 `Config.init(this)`**：它内部持有 Application Context，用于读
 *    `res/values/app_config.xml` 里的端点、群号等配置。后面构造 [AppGraph] 时
 *    会立刻读这些值，所以这一步必须最先做，否则 `Config` 里 `lateinit` 会炸。
 * 2. **再装配 [AppGraph]**：一次性把所有仓库、密钥箱、网络客户端建好。
 *    之后任何界面用 `AppGraph.instance` 即可，保证全 App 只有一份，
 *    不会出现「设置页改了但聊天页还是旧值」。
 *
 * Application.onCreate 一定早于任何 Activity，所以 UI 层可以放心假设两者都已就绪。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        Config.init(this)
        AppGraph.install(this)
    }
}
