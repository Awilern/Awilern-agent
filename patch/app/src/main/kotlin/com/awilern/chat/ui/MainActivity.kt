package com.awilern.chat.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.awilern.chat.AppGraph
import com.awilern.chat.Logx
import com.awilern.chat.ui.theme.AwilernTheme
import kotlinx.coroutines.launch

/**
 * 唯一的 Activity。
 *
 * 布局意图：整棵树交给 Compose（[AwilernApp]），这里只负责三件事：
 * 1. 装配主题与全屏边到边（各页面自己用 `statusBarsPadding` / `imePadding` 避让）；
 * 2. 接收并分发登录回调；
 * 3. 冷启动时补处理「本次启动就是被回调拉起的」这一种情况。
 *
 * 关键交互（深链回调）：
 * - Manifest 里是 `launchMode="singleTask"`，浏览器回调时系统复用已有实例并走 [onNewIntent]，
 *   不会在后台再堆一个 Activity，也不会把聊天页顶掉。
 * - **onCreate 与 onNewIntent 都必须调 `authManager.handleCallback`**：
 *   App 被回调冷启动时只有 onCreate 拿得到 URL；App 已在后台时只有 onNewIntent 拿得到。
 *   漏掉任一条都会出现「登录完回到 App 还是未登录」。
 * - 回调处理挂在 [AppGraph.appScope] 而不是 Activity 自己的作用域上：
 *   用户点完浏览器可能立刻切走、Activity 被回收，但令牌该落盘还得落盘。
 *   `handleCallback` 内部自己做 IO 切换，不会阻塞主线程。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // 冷启动场景：被浏览器以 dshagent:// 直接拉起时，URL 在启动 Intent 里。
        consumeAuthCallback(intent)

        setContent {
            AwilernTheme {
                AwilernApp()
            }
        }
    }

    /**
     * 热启动场景：App 已在后台，浏览器回调复用本实例。
     * 必须 super 之后再处理，否则新 Intent 还没生效。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 让 getIntent() 也返回最新值，避免后续重建时读到旧 URL。
        setIntent(intent)
        consumeAuthCallback(intent)
    }

    /**
     * 把 Intent 里的 data 交给登录管理器。
     *
     * 设计意图：这里**不做任何 URL 校验**——是否属于本 App、state 是否匹配、是否过期，
     * 全部由 `DshAuthManager.handleCallback` 负责（契约第 11 节规定了校验顺序）。
     * UI 层再校验一遍只会制造两套真相，将来改 redirectUri 时必然漏改一处。
     * 它返回 false 表示「这条 URL 不归我管」，正常忽略即可。
     */
    private fun consumeAuthCallback(intent: Intent?) {
        if (intent == null) return
        // 只在 ACTION_VIEW 时当作回调，避免分享 / 搜索等 Intent 携带的 data 被误判。
        if (intent.action != Intent.ACTION_VIEW) return
        val uri: Uri = intent.data ?: return

        AppGraph.instance.appScope.launch {
            runCatching {
                val handled = AppGraph.instance.authManager.handleCallback(uri)
                Logx.d(TAG, "auth callback handled=$handled")
            }.onFailure {
                // 登录失败不该让 App 崩：管理器内部已经把可读错误写进 state，界面会显示出来。
                Logx.w(TAG, "auth callback 处理异常", it)
            }
        }
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
