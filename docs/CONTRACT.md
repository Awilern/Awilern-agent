# 接口契约（并行开发基准）

> 本文件是所有模块的唯一事实来源。**签名一旦写定不得擅自更改**；确实需要改，先通知 Lead。

- 根包：`com.awilern.chat`
- Kotlin 2.1.0 / Compose BOM 2025.01.00 / minSdk 24 / compileSdk 35
- 依赖注入：手写 `AppGraph`，**不使用 Hilt / KSP**（规避底座的注解处理器升级风险）
- 协程：只允许使用 `suspend` + `Flow`；IO 一律 `Dispatchers.IO`
- 序列化：`kotlinx.serialization`，全部模型加 `@Serializable`

---

## 1. 通用约定

### 1.1 时间
所有时间戳用 `Long`，单位毫秒（`System.currentTimeMillis()`）。

### 1.2 ID
`java.util.UUID.randomUUID().toString()`。

### 1.3 日志
统一用 `com.awilern.chat.Logx`（见 1.4），**禁止打印任何凭据**。发布构建下 `Logx.d` 为空操作。

### 1.4 工具（Lead 提供，`ui` 与 `data` 都可依赖）

```kotlin
// com.awilern.chat.Logx
object Logx {
    var enabled: Boolean = BuildConfig.DEBUG
    fun d(tag: String, msg: String)            // 仅 enabled 时打印
    fun w(tag: String, msg: String, t: Throwable? = null)
    /** 把可能含凭据的字符串脱敏：保留前 4 位，其余打码 */
    fun redact(s: String?): String
}
```

---

## 2. 数据模型 `data/chat/ChatModels.kt`

```kotlin
package com.awilern.chat.data.chat

import kotlinx.serialization.Serializable

@Serializable
enum class Role { SYSTEM, USER, ASSISTANT;
    companion object {
        fun fromWire(value: String): Role = when (value.lowercase()) {
            "system" -> SYSTEM
            "assistant" -> ASSISTANT
            else -> USER
        }
    }
    val wire: String get() = name.lowercase()
}

@Serializable
data class ChatMessage(
    val id: String,
    val role: Role,
    val content: String,
    val createdAt: Long,
    /** 推理模型（deepseek-reasoner 等）返回的思考过程，可空 */
    val reasoning: String? = null,
    /** 非空表示这条助手消息是失败占位，UI 显示错误与「重新生成」 */
    val error: String? = null,
)

@Serializable
data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 流式事件。ChatStreamClient.stream() 只发这三种。 */
sealed interface StreamEvent {
    /** 增量文本；reasoning 非空表示这是思考过程的增量 */
    data class Delta(val text: String, val reasoning: String? = null) : StreamEvent
    /** 正常结束 */
    data class Done(val promptTokens: Int? = null, val completionTokens: Int? = null) : StreamEvent
    /** 失败；message 必须是给用户看的中文可读文案 */
    data class Failure(val message: String, val retryable: Boolean = false) : StreamEvent
}
```

---

## 3. 设置 `data/prefs/SettingsStore.kt`

```kotlin
package com.awilern.chat.data.prefs

import kotlinx.coroutines.flow.Flow

@kotlinx.serialization.Serializable
data class AppSettings(
    /** 完整根地址，含版本路径，如 https://api.openai.com/v1 */
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini",
    val connectTimeoutMs: Long = 30_000,
    /** 流式读取超时，默认 5 分钟 */
    val readTimeoutMs: Long = 300_000,
    /** 0 = 不限总时长（流式推荐值） */
    val totalTimeoutMs: Long = 0,
    val watermarkEnabled: Boolean = true,
    /** system 拼接后的字符上限，超出截断 */
    val systemPromptMaxChars: Int = 8000,
)

interface SettingsStore {
    val settings: Flow<AppSettings>
    /** 解密后的明文 API Key，未设置为 null */
    val apiKey: Flow<String?>

    suspend fun current(): AppSettings
    suspend fun currentApiKey(): String?

    /** 原子读改写；实现内部必须加锁 */
    suspend fun update(transform: (AppSettings) -> AppSettings)

    /** 传 null 或空串表示清除 */
    suspend fun saveApiKey(key: String?)
}

/** DataStore 实现。apiKey 经 SecretBox 加密后存 Preferences，明文永不下盘。 */
class DataStoreSettingsStore(
    context: android.content.Context,
    private val secretBox: com.awilern.chat.data.security.SecretBox,
) : SettingsStore
```

---

## 4. 加密 `data/security/SecretBox.kt`

```kotlin
package com.awilern.chat.data.security

interface SecretBox {
    /** 返回 "v1|<base64(iv)>|<base64(ciphertext)>"；加密失败抛 SecretBoxException */
    fun encrypt(plain: String): String
    /** 解密失败（含密钥被系统失效）返回 null，绝不抛异常 */
    fun decrypt(cipher: String?): String?
}

class SecretBoxException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * AndroidKeyStore + AES/GCM/NoPadding + 256 位密钥。
 * 密钥别名固定 awilern_secret_v1，setUserAuthenticationRequired(false)，
 * setRandomizedEncryptionRequired(true)（因此每次 IV 必须从 cipher.iv 取）。
 */
class AndroidSecretBox(context: android.content.Context) : SecretBox
```

---

## 5. SSE 解析 `data/chat/SseParser.kt`

纯函数，**无 Android 依赖，必须可跑 JVM 单测**。

```kotlin
package com.awilern.chat.data.chat

object SseParser {
    sealed interface Chunk {
        data class Text(val text: String, val reasoning: String? = null) : Chunk
        data object Done : Chunk
        data class ErrorBody(val message: String) : Chunk
        data object Ignored : Chunk
    }

    /**
     * 处理一行（已去掉行尾 \r\n / \n）。
     * - 空行 → Ignored
     * - "data: [DONE]" → Done
     * - "data: {...}" → 交给 extractDelta
     * - 其它（含 "event:"、"id:"、": ping" 注释行）→ Ignored
     */
    fun parseLine(line: String): Chunk

    /** 解析 data 后的 JSON 字符串 */
    fun extractDelta(json: String): Chunk

    /**
     * 非流式兜底：从完整 response JSON 取 choices[0].message.content。
     * 取不到返回 null。
     */
    fun extractFullResponse(json: String): String?
}
```

必须兼容：
1. `delta.content` 为字符串
2. `delta.content` 为数组（`[{type:"text",text:"..."}]`）
3. `delta.reasoning_content` / `delta.reasoning`（DeepSeek / 部分中转）
4. `{"error":{"message":"..."}}` 与 `{"error":"..."}`
5. choices 为空数组（首包/心跳）

---

## 6. 请求组装 `data/chat/ChatRequestBuilder.kt`

纯函数，可单测。

```kotlin
package com.awilern.chat.data.chat

object ChatRequestBuilder {
    /**
     * 拼接启用中的模板：
     * - 逐条 trim，丢弃空白项
     * - 用 "\n\n" 连接
     * - 总长超过 maxChars 时从尾部截断，并追加 "\n\n…（system prompt 已截断）"
     * - 结果为空返回 null
     * - maxChars <= 0 视为不限制
     */
    fun buildSystemBlock(prompts: List<String>, maxChars: Int): String?

    /**
     * 组装最终消息列表：
     * - systemBlock 非空时，在最前面插入一条 role=SYSTEM 的消息（id 用 "sys-<时间戳>"）
     * - 其后原样拼接 history
     * - **注入的 system 不参与持久化**，由调用方保证 history 里不含 SYSTEM
     */
    fun build(
        systemBlock: String?,
        history: List<ChatMessage>,
        now: Long = System.currentTimeMillis(),
    ): List<ChatMessage>
}
```

---

## 7. 流式客户端 `data/chat/ChatStreamClient.kt`

```kotlin
package com.awilern.chat.data.chat

data class ChatRequest(
    val baseUrl: String,
    /** null 或空串 → 不带 Authorization（本地 Ollama/LM Studio 用） */
    val apiKey: String?,
    val model: String,
    /** 已含注入的 system 消息 */
    val messages: List<ChatMessage>,
    val connectTimeoutMs: Long,
    val readTimeoutMs: Long,
    /** 0 = 不设 callTimeout */
    val totalTimeoutMs: Long,
)

class ChatStreamClient(
    private val clientFactory: (connectMs: Long, readMs: Long, callMs: Long) -> okhttp3.OkHttpClient = ::defaultClient,
) {
    /**
     * 热流。取消收集协程必须 cancel 底层 Call。
     * 只发 Delta* / Done / Failure，正常结束（含 [DONE]）后 close。
     */
    fun stream(request: ChatRequest): kotlinx.coroutines.flow.Flow<StreamEvent>

    companion object {
        val DEFAULT_BASE_URL: String
        /** 去首尾空白、去尾部 "/"；若末尾没有 /v1 这类版本段则补 "/v1"；非法返回 null */
        fun normalizeBaseUrl(raw: String): String?
        /** 「<root>/chat/completions」 */
        fun chatCompletionsUrl(normalizedBaseUrl: String): String
        fun defaultClient(connectMs: Long, readMs: Long, callMs: Long): okhttp3.OkHttpClient
    }
}
```

实现要求：
- `MediaType "application/json; charset=utf-8"`，请求体用 `kotlinx.serialization` 或手写 `JSONObject`（**不要引 Gson**，底座已删）
- Header：`Authorization: Bearer <key>`（key 非空时）、`Accept: text/event-stream`、`Content-Type: application/json`
- 请求体字段：`model`、`messages[{role,content}]`、`stream=true`、`stream_options:{include_usage:true}`
- 响应非 200：读 body 前 500 字，转中文可读文案（401 → 密钥无效；404 → 地址或模型不对；429 → 限流；5xx → 服务端错误）
- 逐行读 `response.body!!.source()`，遇到 `[DONE]` 发 Done 并 close
- 网络异常 → `Failure("网络错误：<简短原因>", retryable = true)`

---

## 8. 会话存储 `data/chat/ConversationStore.kt`

```kotlin
package com.awilern.chat.data.chat

import kotlinx.coroutines.flow.Flow

data class ConversationSnapshot(
    val conversation: Conversation,
    val messages: List<ChatMessage>,
)

interface ConversationStore {
    /** 按 updatedAt 倒序 */
    fun conversations(): Flow<List<Conversation>>

    suspend fun create(title: String = "新对话"): Conversation
    suspend fun rename(id: String, title: String)
    suspend fun delete(id: String)

    suspend fun load(id: String): List<ChatMessage>
    suspend fun append(id: String, message: ChatMessage)
    /** 流式结束时覆盖最后一条（助手占位 → 完整文本） */
    suspend fun replaceLast(id: String, message: ChatMessage)

    suspend fun snapshot(id: String): ConversationSnapshot?
    /** 用首条用户消息生成标题：取前 20 字，去换行 */
    suspend fun autoTitle(id: String, firstUserText: String)
}

/**
 * 文件实现：
 * - <dir>/index.json  → @Serializable List<Conversation>
 * - <dir>/messages/<id>.json → @Serializable List<ChatMessage>
 * - 全部写入走「写临时文件 → rename」原子替换；内部 Mutex 串行化
 * - 会话上限 200，超出删 updatedAt 最旧的（连同消息文件）
 */
class FileConversationStore(private val dir: java.io.File) : ConversationStore
```

---

## 9. 提示词 `data/prompt/PromptRepository.kt`

```kotlin
package com.awilern.chat.data.prompt

import kotlinx.coroutines.flow.Flow

@kotlinx.serialization.Serializable
data class PromptTemplate(
    val id: String,
    val name: String,
    val content: String,
    val enabled: Boolean = false,
    val order: Int = 0,
    val updatedAt: Long = 0L,
)

interface PromptRepository {
    /** 按 order 升序，order 相同按 updatedAt 升序 */
    fun templates(): Flow<List<PromptTemplate>>

    /** 启用中的正文，按 order 升序，空白项已过滤 */
    suspend fun enabledContents(): List<String>

    /** id 为空串表示新增（实现内部补 id 与时间） */
    suspend fun upsert(template: PromptTemplate)
    suspend fun delete(id: String)
    suspend fun setEnabled(id: String, enabled: Boolean)
    /** 按给定 id 顺序重写 order = 0,1,2... */
    suspend fun reorder(ids: List<String>)
}

/** <file> 存 @Serializable List<PromptTemplate>，原子写 + Mutex */
class FilePromptRepository(private val file: java.io.File) : PromptRepository
```

---

## 10. PKCE `auth/Pkce.kt`

纯函数，可单测（RFC 7636 附录 B 向量）。

```kotlin
package com.awilern.chat.auth

object Pkce {
    /** 64 字符，字符集 A-Z a-z 0-9 - . _ ~（RFC 7636 unreserved） */
    fun generateVerifier(): String
    /** BASE64URL 无填充的 SHA-256(verifier) */
    fun challenge(verifier: String): String
    /** 32 字符随机 state */
    fun randomState(): String
    /** 常量时间比较，配合 state 校验防时序侧信道；任一为 null/空返回 false */
    fun constantTimeEquals(a: String?, b: String?): Boolean
}
```

---

## 11. 登录 `auth/DshAuthModels.kt` + `auth/DshAuthManager.kt`

```kotlin
package com.awilern.chat.auth

data class DshAccount(
    val id: String? = null,
    val name: String? = null,
    val email: String? = null,
) {
    /** name → email → id → "已登录 DSH" 的兜底链 */
    val displayName: String get()
    /** 头像占位用的首字符，大写 */
    val initial: String get()
    fun toJson(): String
    companion object { fun fromJson(raw: String?): DshAccount? }
}

sealed interface DshAuthState {
    data object LoggedOut : DshAuthState
    data object LoggingIn : DshAuthState
    data class LoggedIn(val account: DshAccount, val expiresAt: Long?) : DshAuthState
    data class Error(val message: String) : DshAuthState
}

data class DshAuthConfig(
    val authorizeUrl: String,
    val tokenUrl: String,
    val clientId: String,
    val redirectUri: String,
    val scope: String = "openid profile",
    /**
     * true  = 回调直接带 access_token（中转页 / 自建服务），不需要 token 端点
     * false = 标准 OAuth2 授权码 + PKCE，用 code 换 token
     */
    val directTokenCallback: Boolean = true,
)

interface DshAuthManager {
    val state: kotlinx.coroutines.flow.StateFlow<DshAuthState>

    /** App 启动时调用：读密文恢复登录态，并安排续期 */
    suspend fun init()

    /** 生成 PKCE 与 state 并暂存（10 分钟 TTL），返回要交给浏览器打开的 URL */
    suspend fun buildAuthorizeUrl(): String

    /**
     * 处理回调。
     * @return true 表示已消费（URL 属于本 App 且处理完毕），false 表示不归本模块管
     */
    suspend fun handleCallback(uri: android.net.Uri): Boolean

    /** 清除令牌与暂存参数，状态回 LoggedOut */
    suspend fun logout()

    /** 有效令牌；过期则尝试 refresh，失败返回 null 并转 LoggedOut */
    suspend fun freshAccessToken(): String?
}

/** 依赖 SettingsStore 与 SecretBox 的具体实现 */
class DefaultDshAuthManager(
    private val config: DshAuthConfig,
    private val settings: com.awilern.chat.data.prefs.SettingsStore,
    private val secretBox: com.awilern.chat.data.security.SecretBox,
    private val http: okhttp3.OkHttpClient,
    private val scope: kotlinx.coroutines.CoroutineScope,
) : DshAuthManager
```

`handleCallback` 的校验顺序（**必须按此顺序**）：

1. `uri.scheme` 与 `uri.host` 与 `redirectUri` 一致，否则返回 false
2. 取 `state`，与暂存的比较（`Pkce.constantTimeEquals`），不一致 → `Error("回调校验失败（state 不匹配）")`，**不换令牌**
3. 暂存未过期（TTL 10 分钟），过期 → `Error("登录已超时，请重试")`
4. `error` 参数存在：`access_denied` → `LoggedOut`；其它 → `Error("<error_description 或 error>")`
5. `directTokenCallback = true`：直接取 `access_token`；否则取 `code` 后 POST `tokenUrl`
6. 成功 → 解析账号信息（从 token 响应或 URL 参数里的 `account`/`name`/`email`）→ 密文落盘 → `LoggedIn`

---

## 12. 配置常量 `Config.kt`

```kotlin
package com.awilern.chat

/**
 * 唯一填写点聚合。值来源：app/build.gradle.kts 的 buildConfigField，
 * 或 res/values/app_config.xml。禁止在别处硬编码。
 */
object Config {
    // —— DSH 登录（见 docs/03，无官方端点时用中转页方案）——
    val dshAuthorizeUrl: String
    val dshTokenUrl: String
    val dshClientId: String
    val dshRedirectUri: String
    val dshScope: String
    val dshDirectTokenCallback: Boolean

    // —— 社群 ——
    val qqGroupNumber: String
    val tgGroupUrl: String

    // —— 打赏 ——
    val donateTitle: String
    val donateDescription: String
    val donateQrResName: String   // 资源名，如 "donate_qr"
}
```

---

## 13. UI 层契约（`ui` 成员遵守）

### 13.1 路由

```kotlin
object Routes {
    const val CHAT = "chat"                 // 默认页，可带 ?id={conversationId}
    const val PROMPTS = "prompts"
    const val PROMPT_EDIT = "prompt_edit?templateId={templateId}"
    const val SETTINGS = "settings"
    const val COMMUNITY = "community"
    const val DONATE = "donate"
    const val ACCOUNT = "account"
}
```

### 13.2 `AppGraph`

```kotlin
class AppGraph(context: android.content.Context) {
    val secretBox: SecretBox
    val settings: SettingsStore
    val promptRepository: PromptRepository
    val conversationStore: ConversationStore
    val chatStreamClient: ChatStreamClient
    val authManager: DshAuthManager
    val appScope: CoroutineScope   // SupervisorJob + Dispatchers.IO
    companion object { lateinit var instance: AppGraph }
}
```

### 13.3 ViewModel 工厂

每个 ViewModel 用 `viewModel(factory = viewModelFactory { initializer { ... } })` 或 `AndroidViewModel`，**不用 Hilt**。

### 13.4 水印组件

```kotlin
@Composable
fun WatermarkOverlay(
    enabled: Boolean,
    text: String = "Awilern",
    modifier: Modifier = Modifier,
)
```
必须：铺满父容器、`rotate(-30f)` 平铺、透明度 0.08、**不消费任何触摸事件**、`enabled=false` 时早退不绘制。

### 13.5 聊天页行为
- 流式期间列表跟随底部；用户手动上滑后停止跟随，出现「回到底部」按钮
- 输入框 `imePadding()`，发送按钮在流式中变成「停止」
- 失败消息气泡内显示错误文案 + 「重新生成」

---

## 14. 资源约定

| 资源 | 位置 | 说明 |
|---|---|---|
| `app_config.xml` | `res/values/` | 社群、打赏、登录端点的可填写默认值 |
| `donate_qr.xml` | `res/drawable/` | 收款码占位图（矢量，Lead 提供） |
| 字符串 | 直接写在 Compose 代码里 | 单机 App 不做多语言，**不建 strings.xml 依赖** |

---

## 15. 测试要求

`patch/app/src/test/kotlin/com/awilern/chat/` 下必须有：

| 文件 | 覆盖 |
|---|---|
| `SseParserTest.kt` | 字符串/数组 content、reasoning、[DONE]、error 对象、空 choices、未知行 |
| `ChatRequestBuilderTest.kt` | 多模板顺序、空内容过滤、超长截断、maxChars<=0、build 注入位置 |
| `PkceTest.kt` | RFC 7636 附录 B 向量、verifier 字符集与长度、constantTimeEquals |
| `UrlNormalizeTest.kt` | 尾斜杠、缺 /v1、已带版本、非法输入 |
| `DshAccountTest.kt` | displayName 兜底链、toJson/fromJson 往返 |

测试必须只用 JVM 可跑的代码（不引 Android 类）。
