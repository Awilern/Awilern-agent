package com.awilern.chat

import android.content.Context
import com.awilern.chat.auth.DefaultDshAuthManager
import com.awilern.chat.auth.DshAuthConfig
import com.awilern.chat.auth.DshAuthManager
import com.awilern.chat.data.chat.ChatStreamClient
import com.awilern.chat.data.chat.ConversationStore
import com.awilern.chat.data.chat.FileConversationStore
import com.awilern.chat.data.prefs.DataStoreSettingsStore
import com.awilern.chat.data.prefs.SettingsStore
import com.awilern.chat.data.prompt.FilePromptRepository
import com.awilern.chat.data.prompt.PromptRepository
import com.awilern.chat.data.security.AndroidSecretBox
import com.awilern.chat.data.security.SecretBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * 手写依赖注入容器（契约 13.2）。
 *
 * 设计意图：
 * - 工程里没有 Hilt / KSP（规避底座的注解处理器升级风险），所有单例在这里一次性装配。
 * - 字段类型全部是 CONTRACT.md 里声明的**接口**，实现类只在构造处出现一次；
 *   这样 UI 层永远只依赖接口，换实现不用改任何界面代码。
 * - [appScope] 是应用级作用域（SupervisorJob + IO）：登录续期、回调处理这类
 *   不该跟着某个页面一起死掉的活都挂在这里。
 * - 只在 [App] 里创建一次；之后全 App 通过 [instance] 取。
 *
 * 配置读取一律走 [Config]（契约第 12 节），本文件不再自己读资源，
 * 避免出现两套配置真相。
 */
class AppGraph(context: Context) {

    /** 只用 Application Context，避免单例意外持有 Activity 造成泄漏。 */
    private val appContext: Context = context.applicationContext

    /** 密钥箱：AndroidKeyStore 里的 AES/GCM 主密钥，负责 API Key 与登录令牌的落盘加密。 */
    val secretBox: SecretBox = AndroidSecretBox(appContext)

    /** 设置（含加密后的 API Key）。DataStore 实现，读改写内部加锁。 */
    val settings: SettingsStore = DataStoreSettingsStore(appContext, secretBox)

    /** 提示词模板，存单个 JSON 文件。 */
    val promptRepository: PromptRepository =
        FilePromptRepository(File(appContext.filesDir, "prompts.json"))

    /** 会话与消息，存目录（index.json + messages/<id>.json）。 */
    val conversationStore: ConversationStore =
        FileConversationStore(File(appContext.filesDir, "conversations"))

    /** SSE 流式客户端，无状态，可复用。 */
    val chatStreamClient: ChatStreamClient = ChatStreamClient()

    /** 应用级协程作用域：SupervisorJob 保证一个子任务失败不会拖垮其它子任务。 */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * DSH 登录管理器。
     *
     * 这里给它一个独立的 OkHttpClient：登录用的超时比聊天短得多
     * （聊天要长连接读流，登录只是一次普通请求），混用会让登录卡在 5 分钟。
     */
    val authManager: DshAuthManager = DefaultDshAuthManager(
        config = DshAuthConfig(
            authorizeUrl = Config.dshAuthorizeUrl,
            tokenUrl = Config.dshTokenUrl,
            clientId = Config.dshClientId,
            redirectUri = Config.dshRedirectUri,
            scope = Config.dshScope,
            directTokenCallback = Config.dshDirectTokenCallback,
        ),
        settings = settings,
        secretBox = secretBox,
        http = ChatStreamClient.defaultClient(
            connectMs = 20_000L,
            readMs = 30_000L,
            callMs = 60_000L,
        ),
        scope = appScope,
    )

    init {
        // 启动即恢复登录态：读密文令牌、判断是否过期、需要的话安排静默续期。
        // 放在 IO 作用域里跑，绝不能在主线程做解密与磁盘读。
        appScope.launch {
            runCatching { authManager.init() }
                .onFailure { Logx.w(TAG, "恢复登录态失败", it) }
        }
    }

    companion object {
        private const val TAG = "AppGraph"

        /**
         * 全局唯一实例。由 [App] 在 onCreate 里 [install]。
         *
         * 声明成可变 `lateinit var`（与契约 13.2 一致）而不是只读属性：
         * 测试里可能需要替换成假容器，只读属性会把这条路堵死。
         */
        lateinit var instance: AppGraph

        /**
         * 幂等安装：重复调用（例如 Activity 被系统重建）不会造出第二套容器，
         * 否则会同时存在两个 CoroutineScope、两个 DataStore 实例，互相覆盖数据。
         */
        fun install(context: Context): AppGraph {
            if (!::instance.isInitialized) {
                instance = AppGraph(context)
            }
            return instance
        }
    }
}
