// ============================================================================
// ChatStreamClient.kt —— OpenAI 兼容接口的流式客户端
// ============================================================================
// 这个文件干什么：
//   把一次聊天请求发出去，把响应体逐行读出来，通过 [SseParser] 翻译成
//   [StreamEvent] 热流；同时负责地址规范化、请求体组装、HTTP 错误转中文文案。
//
// 为什么这样设计：
//   1. 对外只暴露**一个** `Flow<StreamEvent>`。取消收集协程就必须取消底层
//      OkHttp Call（否则用户点了「停止」，服务端还在计费吐字，连接也泄漏）。
//      这里用 `invokeOnCompletion { call.cancel() }` 把协程生命周期绑到 Call 上。
//   2. 阻塞读流放在 Dispatchers.IO 上（`flowOn`）。OkHttp 的 `source()` 是阻塞
//      API，直接在收集者上下文里读会卡住主线程。
//   3. 请求体手写 `buildJsonObject` 而不是给 ChatRequest 加 @Serializable：
//      发给服务端的字段（role/content）与本地模型字段（id/createdAt）不是一回事，
//      共用序列化器必然要写一堆 @Transient，还容易把本地字段意外发出去。
//      用 kotlinx.serialization 手工构树，字段清单在代码里一眼看全。
//   4. `clientFactory` 作为构造参数注入：单测可以塞一个指向本地 mock 服务、
//      或直接返回固定 OkHttpClient 的工厂，不需要真的联网。
//
// 安全考量：
//   - Authorization 头只在 key 非空时添加，且**任何日志都不打印它**；
//     需要标识时一律走 [com.awilern.chat.Logx.redact]。
//   - 错误文案里对响应体只取前 500 字并去掉换行：部分中转会把请求内容回显
//     在错误里，原样展示给用户既难看也可能带出隐私。
//   - 所有输入先经 [normalizeBaseUrl] 校验 scheme：拒绝 file:/content: 这类
//     scheme，避免用户被诱导把请求（含密钥）发到本地文件或不期望的协议上。
// ============================================================================

package com.awilern.chat.data.chat

import com.awilern.chat.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 一次聊天请求的全部参数。
 *
 * 设计成「值对象」而不是直接读 SettingsStore：这样流式客户端不依赖存储层，
 * 单测能直接构造一个 ChatRequest 跑起来，也方便 UI 传「临时覆盖」的参数
 * （比如设置页的「测试连接」用一个短超时，不想动全局设置）。
 */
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

/**
 * 流式客户端。无状态，可全局复用（AppGraph 里只造一个）。
 *
 * @param clientFactory 造 OkHttpClient 的工厂。默认 [defaultClient]。
 *        注入点存在的原因：测试与「设置页测试连接」需要不同的超时/拦截器。
 */
class ChatStreamClient(
    // 显式写成 lambda，而不是 `::defaultClient`：
    // companion 成员的调用点引用在「主构造器默认值」这个位置解析容易踩坑
    // （早期 Kotlin 版本对这里的作用域处理不一致），显式 lambda 一定能编过。
    private val clientFactory: (connectMs: Long, readMs: Long, callMs: Long) -> OkHttpClient =
        { connectMs, readMs, callMs -> defaultClient(connectMs, readMs, callMs) },
) {

    /**
     * 发起流式请求。
     *
     * 契约：只发 Delta* / Done / Failure，正常结束（含 `[DONE]`）后 close。
     *
     * 实现要点（顺序很重要）：
     * 1. 地址非法 → 立刻发一次 Failure 并结束。不发请求。
     * 2. 建 Call，并把协程 Job 的完成回调绑到 `call.cancel()`。
     * 3. `execute()` 用 try/catch 包住：断网、DNS、超时都走 IOException 分支。
     * 4. `response.use { }` 保证 body 关闭：不关会泄漏连接池份额，
     *    连续几十轮之后 App 就再也发不出请求了。
     * 5. 非 200 → 读前 500 字 → 转中文文案 → Failure(retryable 视状态码而定) → return。
     * 6. 逐行读，`[DONE]` 发 Done 并结束；流自然 EOF 也发 Done（部分服务端不发 [DONE]）。
     * 7. 取消（用户点停止）：不再发任何事件，直接抛出 CancellationException 让 flow 正常取消。
     */
    fun stream(request: ChatRequest): Flow<StreamEvent> = flow {
        // ---- 1. 地址校验 ----
        val normalized = normalizeBaseUrl(request.baseUrl)
        if (normalized == null) {
            emit(StreamEvent.Failure("接口地址不合法，请在设置里填写完整地址（如 https://api.openai.com/v1）"))
            return@flow
        }
        val url = chatCompletionsUrl(normalized)

        // ---- 2. 建 Call 并绑定取消 ----
        val client = clientFactory(
            request.connectTimeoutMs,
            request.readTimeoutMs,
            request.totalTimeoutMs,
        )
        val httpRequest = buildHttpRequest(url, request)
        val call = client.newCall(httpRequest)

        // 取消收集协程 → 立刻 cancel 底层 Call → 阻塞的 readUtf8Line 抛 IOException。
        // 这是「停止生成」真正生效的地方；不加这一句，协程取消了但连接还活着。
        val job = currentCoroutineContext().job
        val cancelHandle = job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }

        Logx.d(TAG, "stream start: $url model=${request.model} ctx=${request.messages.size}")

        try {
            // ---- 3. execute() ----
            val response: Response = try {
                call.execute()
            } catch (io: IOException) {
                // 用户主动取消时 execute 也会抛 IOException("Canceled")，必须区分：
                // 否则「点了停止」会弹出「网络错误」的失败提示。
                if (isCancellation(job)) return@flow
                emit(StreamEvent.Failure("网络错误：${shorten(io.message)}", retryable = true))
                return@flow
            } catch (t: Throwable) {
                if (isCancellation(job)) return@flow
                Logx.w(TAG, "execute 失败", t)
                emit(StreamEvent.Failure("请求失败：${shorten(t.message)}", retryable = true))
                return@flow
            }

            // ---- 4. 非 200：转中文文案 ----
            response.use { resp ->
                if (resp.code != 200) {
                    val detail = readErrorBody(resp)
                    Logx.w(TAG, "HTTP ${resp.code}: $detail")
                    emit(httpFailure(resp.code, detail))
                    return@flow
                }

                val source = resp.body?.source()
                if (source == null) {
                    emit(StreamEvent.Failure("服务端返回了空响应", retryable = true))
                    return@flow
                }

                // ---- 5. 逐行读 ----
                var promptTokens: Int? = null
                var completionTokens: Int? = null
                var sawDone = false

                while (true) {
                    // 每读一行前检查取消：socket 可能还没被 close，主动让出。
                    if (isCancellation(job)) return@flow

                    val line: String? = try {
                        source.readUtf8Line()
                    } catch (io: IOException) {
                        if (isCancellation(job)) return@flow
                        emit(StreamEvent.Failure("网络中断：${shorten(io.message)}", retryable = true))
                        return@flow
                    }
                    if (line == null) break // EOF：没有 [DONE] 的服务端到这里结束

                    // 用量是独立于 SseParser 的旁路信息，只在尾包里出现一次。
                    readUsage(line)?.let { usage ->
                        usage.first?.let { promptTokens = it }
                        usage.second?.let { completionTokens = it }
                        // 用量包通常 choices 为空 → SseParser 会返回 Ignored，不干扰正文
                    }

                    when (val chunk = SseParser.parseLine(line)) {
                        is SseParser.Chunk.Text -> {
                            // 空文本不再发：keeps UI 不闪空气泡
                            if (chunk.text.isNotEmpty() || !chunk.reasoning.isNullOrEmpty()) {
                                emit(StreamEvent.Delta(chunk.text, chunk.reasoning))
                            }
                        }

                        SseParser.Chunk.Done -> {
                            sawDone = true
                            break
                        }

                        is SseParser.Chunk.ErrorBody -> {
                            // 流里的错误：发 Failure 后**立刻停止读取**。
                            // 不能继续读下去再发 Done —— 那样消费方会先拿到 Failure
                            // 再拿到 Done，两条终结事件互相矛盾，UI 上表现为
                            // 「弹了错误又显示生成成功」。
                            // retryable=false：同一个请求重发大概率还是同一个错误。
                            emit(StreamEvent.Failure(streamErrorMessage(chunk.message), retryable = false))
                            return@flow
                        }

                        SseParser.Chunk.Ignored -> Unit // 心跳 / 注释 / 首包，正常忽略
                    }
                }

                // ---- 6. 收尾 ----
                if (isCancellation(job)) return@flow
                if (!sawDone) Logx.d(TAG, "流自然结束（未收到 [DONE]）")
                emit(StreamEvent.Done(promptTokens = promptTokens, completionTokens = completionTokens))
            }
        } finally {
            // 无论怎么退出都清掉回调，避免 Job 取消句柄长期持有 Call。
            cancelHandle.dispose()
            // 幂等：已完成的 Call 再 cancel 无副作用，但能兜住「流正常结束前
            // 用户就点了停止」这种边角。
            if (isCancellation(job)) call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    // ========================================================================
    // 内部实现
    // ========================================================================

    /** 组装 OkHttp Request：头与体都按契约第 7 节来 */
    private fun buildHttpRequest(url: String, request: ChatRequest): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .header("Content-Type", JSON_MEDIA_TYPE_VALUE)
            // 部分中转/网关会拦没有 User-Agent 的请求；给一个固定标识便于服务端排查
            .header("User-Agent", USER_AGENT)
            .post(buildBody(request).toRequestBody(JSON_MEDIA_TYPE))

        // 只有真的填了 key 才加 Authorization。
        // 本地 Ollama / LM Studio 不需要，强行加 "Bearer " 反而会被某些实现拒绝。
        val key = request.apiKey?.trim()
        if (!key.isNullOrEmpty()) {
            builder.header("Authorization", "Bearer $key")
        }

        return builder.build()
    }

    /** 构造请求体：model / messages / stream / stream_options */
    private fun buildBody(request: ChatRequest): String {
        val payload: JsonObject = buildJsonObject {
            put("model", request.model)
            put("stream", true)
            // include_usage=true 才会在流尾返回 usage 包；不支持的厂商会忽略它，
            // 不会报错，所以可以无脑带上。
            putJsonObject("stream_options") { put("include_usage", true) }
            put("messages", buildJsonArray {
                for (msg in request.messages) {
                    add(buildJsonObject {
                        put("role", msg.role.wire)
                        put("content", msg.content)
                    })
                }
            })
        }
        // 用无缩进序列化：体积更小，且部分网关对多行 JSON 处理有 bug。
        return payload.toString()
    }

    /** 读错误响应体前 500 字；失败返回空串（错误处理不能再抛异常） */
    private fun readErrorBody(resp: Response): String = runCatching {
        resp.body?.string()?.take(500)?.replace(Regex("\\s+"), " ") ?: ""
    }.getOrDefault("")

    /**
     * 把 HTTP 状态码翻译成中文可读文案。
     *
     * 为什么按 401/404/429/5xx 分开：用户看到「请求失败」完全不知道下一步做什么，
     * 而这三类的处理动作完全不同（换密钥 / 改地址 / 等一会儿 / 等服务器）。
     * retryable 也据此区分：认证与地址问题重试无用，限流与 5xx 值得重试。
     */
    private fun httpFailure(code: Int, detail: String): StreamEvent.Failure {
        val suffix = if (detail.isBlank()) "" else "（$detail）"
        return when {
            code == 401 || code == 403 ->
                StreamEvent.Failure("API 密钥无效或无权限（HTTP $code）$suffix", retryable = false)

            code == 404 ->
                StreamEvent.Failure("接口地址或模型名不对（HTTP 404）$suffix", retryable = false)

            code == 408 ->
                StreamEvent.Failure("请求超时（HTTP 408）$suffix", retryable = true)

            code == 429 ->
                StreamEvent.Failure("请求太频繁被限流，请稍后再试（HTTP 429）$suffix", retryable = true)

            code in 500..599 ->
                StreamEvent.Failure("服务端错误（HTTP $code），稍后重试$suffix", retryable = true)

            code in 400..499 ->
                StreamEvent.Failure("请求被拒绝（HTTP $code）$suffix", retryable = false)

            else ->
                StreamEvent.Failure("请求失败（HTTP $code）$suffix", retryable = true)
        }
    }

    /** 流内错误消息 → 给用户看的文案。保留服务端原话便于排查，但截短。 */
    private fun streamErrorMessage(message: String): String {
        val trimmed = message.trim()
        return if (trimmed.isEmpty()) {
            "生成失败：服务端返回了错误但没有说明原因"
        } else {
            "生成失败：${shorten(trimmed)}"
        }
    }

    /** 把任意异常/服务端文案压成一行、限长，防止把整段堆栈或者响应体灌进气泡 */
    private fun shorten(raw: String?, limit: Int = 200): String {
        val s = raw?.trim().orEmpty().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) return "未知原因"
        return if (s.length <= limit) s else s.take(limit) + "…"
    }

    /** 判断协程是否已被取消（用户点停止 / 页面销毁） */
    private fun isCancellation(job: kotlinx.coroutines.Job): Boolean = !job.isActive

    /**
     * 从任意一行里旁路提取 usage。
     *
     * 不放进 SseParser 的原因：usage 不是「内容事件」，它是收尾时的元数据，
     * 而 SseParser 的 Chunk 契约只有四种。放在这里按行扫描，既不污染契约，
     * 也不影响 SseParser 的可测性。
     *
     * @return Pair(promptTokens, completionTokens)；没有 usage 时返回 null
     */
    private fun readUsage(line: String): Pair<Int?, Int?>? {
        // 快速排除：绝大多数行不含 usage，先做子串判断避免每行都跑一次 JSON 解析
        if (!line.contains("\"usage\"")) return null

        val payload = line.trim().let {
            if (it.startsWith("data:", ignoreCase = true)) it.substring(5).trim() else it
        }
        if (payload.isEmpty() || payload.startsWith("[DONE")) return null

        return runCatching {
            val root = lenientJson.parseToJsonElement(payload) as? JsonObject ?: return null
            val usage = root["usage"] as? JsonObject ?: return null
            val prompt = usage["prompt_tokens"]?.toString()?.toIntOrNull()
            val completion = usage["completion_tokens"]?.toString()?.toIntOrNull()
            if (prompt == null && completion == null) null else (prompt to completion)
        }.getOrNull()
    }

    companion object {
        private const val TAG = "ChatStream"

        /** 默认根地址：与 AppSettings.baseUrl 的默认值保持一致 */
        val DEFAULT_BASE_URL: String = BaseUrlNormalizer.DEFAULT_BASE_URL

        private const val JSON_MEDIA_TYPE_VALUE = "application/json; charset=utf-8"
        private val JSON_MEDIA_TYPE = JSON_MEDIA_TYPE_VALUE.toMediaType()

        /** 固定 UA：便于服务端日志里认出是本 App 的流量 */
        private const val USER_AGENT = "AwilernChat/1.0 (Android)"

        private val lenientJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * 规范化用户填的根地址。签名由契约第 7 节钉死在这里。
         *
         * 实现委托给 [BaseUrlNormalizer]：那段逻辑只依赖 java.net.URI，
         * 单独放在一个不 import OkHttp 的文件里，单测才能在纯 JVM 上跑
         * （UrlNormalizeTest 直接测 BaseUrlNormalizer，不必把 OkHttp 拖进测试）。
         * 这里保留同名方法，是为了让契约里的 `ChatStreamClient.Companion.normalizeBaseUrl`
         * 这个调用点继续有效。
         *
         * @return 形如 `https://api.openai.com/v1` 的规范化地址；无法解析时 null
         */
        fun normalizeBaseUrl(raw: String): String? = BaseUrlNormalizer.normalize(raw)

        /**
         * 拼出 chat completions 端点。
         *
         * 输入必须是 [normalizeBaseUrl] 的结果（已是 `<root>/v1` 形式）；
         * 传原始用户输入进来会得到重复的 /v1，所以这里不做二次规范化 ——
         * 调用方可控性比「自动纠错」更重要，静默改地址会让排查变难。
         */
        fun chatCompletionsUrl(normalizedBaseUrl: String): String =
            BaseUrlNormalizer.chatCompletionsUrl(normalizedBaseUrl)

        /**
         * 造 OkHttpClient。
         *
         * 三个超时各有含义，必须分别设置：
         * - connectTimeout：TCP 握手 + TLS。30s 足够慢网络。
         * - readTimeout：**两次读到数据之间**的最长间隔（不是整个流的时长）。
         *   流式回答时模型思考久一点就可能超过 5s，所以默认给到分钟级。
         * - callTimeout：整个请求的总时长。流式场景必须为 0（不限），
         *   否则长回答会被硬切断 —— 这就是契约里 totalTimeoutMs 默认 0 的原因。
         *
         * `retryOnConnectionFailure(true)`：地铁/电梯断网重连时能救回一次。
         * 不要加日志拦截器：请求头里有 Authorization，一打印就泄漏。
         */
        fun defaultClient(connectMs: Long, readMs: Long, callMs: Long): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(connectMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .readTimeout(readMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                // 0 表示不设上限（OkHttp 的语义正是如此）
                .callTimeout(callMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
    }
}
