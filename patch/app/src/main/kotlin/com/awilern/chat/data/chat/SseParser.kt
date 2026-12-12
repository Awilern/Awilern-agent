// ============================================================================
// SseParser.kt —— SSE 行解析（纯函数，无 Android 依赖）
// ============================================================================
// 这个文件干什么：
//   把 OpenAI 兼容的 `/chat/completions` 流式响应的 **每一行** 翻译成本地事件。
//   上层 ChatStreamClient 只负责 IO，所有「这一行到底什么意思」的判断都在这里，
//   因此它可以被 JVM 单测完整覆盖（不需要设备、不需要网络）。
//
// 为什么这样设计：
//   1. 拆成 `parseLine`（行 → 前缀）与 `extractDelta`（JSON → 事件）两层。
//      SSE 的语法（data: / event: / 注释行）与业务 JSON 的语义是两件事，
//      混在一起写会变成一坨 if；拆开后各自的边界情况能单独测。
//   2. 用 kotlinx.serialization 的 JsonElement 而不是 org.json：
//      org.json 在 JVM 单测里是 Android stub（方法返回默认值或抛异常），
//      用它会让本文件无法「纯 JVM 可测」，直接违反契约第 5 节。
//      也绝不能用 Gson —— 底座已删。
//   3. 全程 runCatching 兜底成 Ignored / null：流式解析最怕「一行畸形就把整个
//      回复干掉」。中转服务商经常插入自己的心跳、注释、甚至非 JSON 文本，
//      宁可忽略一行，也不能让用户已经看到的内容白流。
//   4. 兼容面刻意做宽（content 为字符串/数组、reasoning_content/reasoning、
//      error 为对象/字符串、choices 为空、message 兜底）：
//      这些差异在真实中转站里全都遇到过，少兼容一种就是一类线上 bug。
//
// 安全考量：
//   - 解析器不做任何日志输出，也不把原始 JSON 往上层抛 —— 响应体里可能回显
//     请求内容（含用户隐私），错误文案必须由上层统一改写成中文可读文案。
//   - [Chunk.ErrorBody] 只携带服务端给的 message 字符串，供上层决定如何展示；
//     本文件不拼装给用户看的最终文案，避免两处文案不一致。
// ============================================================================

package com.awilern.chat.data.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object SseParser {

    /**
     * 解析结果。
     *
     * [Ignored] 用 data object 而不是 null：调用方需要区分「忽略这一行」与
     * 「解析失败」，前者是常态（心跳、注释、首包），后者才值得记日志。
     */
    sealed interface Chunk {

        /** 增量文本。[reasoning] 非空表示这是思考过程的增量 */
        data class Text(val text: String, val reasoning: String? = null) : Chunk

        /** 收到 [DONE] 或流正常收尾 */
        data object Done : Chunk

        /** 服务端在流里返回的错误（HTTP 仍是 200 的情况） */
        data class ErrorBody(val message: String) : Chunk

        /** 与聊天内容无关的行：空行、注释、event:/id: 字段、纯空 choices */
        data object Ignored : Chunk
    }

    /**
     * 宽松 Json：中转站会往 chunk 里塞自定义字段（如 `system_fingerprint`、
     * 各家自己的 `usage` 扩展），strict 模式会直接抛异常。
     * isLenient 允许未加引号的键与非标准转义。
     */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        allowSpecialFloatingPointValues = true
    }

    /** SSE 的 data 行前缀。规范允许 "data:" 后带一个空格，也允许不带 */
    private const val DATA_PREFIX = "data:"

    /** 流结束哨兵，三种常见写法都认 */
    private val DONE_TOKENS = setOf("[DONE]", "[done]", "DONE")

    /**
     * 处理一行（已去掉行尾 `\r\n` / `\n`）。
     *
     * 判定顺序（这个顺序本身就是边界处理，不要调换）：
     * 1. 空行 → Ignored。SSE 用空行分隔事件，服务端常在每个 chunk 后补空行。
     * 2. 冒号开头的行 → Ignored。规范里 `:ping` / `: keep-alive` 是注释，
     *    很多网关靠它保活，必须静默吞掉。
     * 3. 没有 `data:` 前缀 → Ignored。`event:` / `id:` / `retry:` 这类字段
     *    OpenAI 兼容接口用不到，当噪音处理。
     * 4. `data:` 后为空 → Ignored（有些实现会发空的 data 行做分隔）。
     * 5. `data: [DONE]` → Done。
     * 6. 其余交给 [extractDelta]。
     *
     * 注意：这里对整行做 trim 是安全的 —— `data:` 之后除了 JSON 本身没有
     * 有意义的前导空白；而 JSON 内部空白由 Json 解析器自己处理。
     */
    fun parseLine(line: String): Chunk {
        // 防御性再削一次行尾：契约说调用方已去掉，但 okio 的 readUtf8Line 与
        // java.io.BufferedReader 对最后一行 \r 的处理不一致，多削一次不会误伤。
        val trimmed = line.trimEnd('\r', '\n').trim()
        if (trimmed.isEmpty()) return Chunk.Ignored

        // SSE 注释行（以冒号开头）。必须在 data: 判断之前，否则 ":data:" 会被误认。
        if (trimmed.startsWith(":")) return Chunk.Ignored

        // 大小写不敏感的 "data:" —— 个别代理会写成 "Data:"。
        if (!trimmed.regionMatches(0, DATA_PREFIX, 0, DATA_PREFIX.length, ignoreCase = true)) {
            return Chunk.Ignored
        }

        val payload = trimmed.substring(DATA_PREFIX.length).trim()
        if (payload.isEmpty()) return Chunk.Ignored

        // [DONE] 必须在 JSON 解析之前判断：它不是合法 JSON，交给解析器只会得到 Ignored。
        if (payload in DONE_TOKENS) return Chunk.Done

        return extractDelta(payload)
    }

    /**
     * 解析 data 后的 JSON 字符串。
     *
     * 处理顺序（体现了「错误优先」的原则）：
     * 1. 顶层 `error` 存在 → ErrorBody。必须先判错误：出错时通常没有 choices，
     *    若先走 choices 分支就会把错误静默成 Ignored，用户看到「回复为空」。
     * 2. choices 缺失 / 为空 / 不是数组 → Ignored。这是首包、心跳、
     *    以及 `stream_options.include_usage` 的**用量尾包**（choices 为 []），
     *    都是正常现象，不该算错误。
     * 3. 取 choices[0]，依次尝试 `delta` → `message`。
     *    `message` 兜底是为了对付「号称流式、实际一次性返回完整消息」的代理。
     * 4. 从对象里抽出 content 与 reasoning，任何一项为空则 Ignored。
     */
    fun extractDelta(jsonString: String): Chunk {
        val root = parse(jsonString) ?: return Chunk.Ignored

        // ---- 1. 错误优先 ----
        errorMessage(root)?.let { msg ->
            return Chunk.ErrorBody(msg.ifBlank { "服务返回了未知错误" })
        }

        val choices = root.arrayOrNull("choices") ?: return Chunk.Ignored
        // 空数组是合法的「无内容包」，不是错误。
        if (choices.isEmpty()) return Chunk.Ignored

        val first = choices[0] as? JsonObject ?: return Chunk.Ignored

        // ---- 2. delta 优先（流式），message 兜底（伪流式） ----
        val holder = first.objectOrNull("delta")
            ?: first.objectOrNull("message")
            ?: return Chunk.Ignored

        val text = contentOf(holder) ?: ""
        val reasoning = reasoningOf(holder)

        // 两者都空：这是 `{role:"assistant"}` 首包、或 `finish_reason` 尾包，忽略。
        // 注意这里不能把空串当成 Delta 发出去 —— UI 会闪一下空气泡。
        if (text.isEmpty() && reasoning.isNullOrEmpty()) return Chunk.Ignored

        return Chunk.Text(text = text, reasoning = reasoning)
    }

    /**
     * 非流式兜底：从完整 response JSON 取 `choices[0].message.content`。
     *
     * 用途：用户关掉了流式 / 服务端不支持流式 / 流式中途断开需要重发一次非流式请求时，
     * 一次性把完整文本拿回来。取不到返回 null（而不是空串），
     * 让调用方能区分「服务端说过话但内容为空」与「结构不对」。
     */
    fun extractFullResponse(jsonString: String): String? {
        val root = parse(jsonString) ?: return null

        val choices = root.arrayOrNull("choices") ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null

        // 标准结构：message.content
        first.objectOrNull("message")?.let { msg ->
            contentOf(msg)?.let { if (it.isNotEmpty()) return it }
        }

        // 兼容：部分实现把文本放在 choices[0].text（completions 老接口）
        first.stringOrNull("text")?.let { if (it.isNotEmpty()) return it }

        return null
    }

    // ========================================================================
    // 内部工具
    // ========================================================================

    /** 解析成 JsonObject；任何异常/类型不符都返回 null，绝不抛给调用方 */
    private fun parse(raw: String): JsonObject? = runCatching {
        json.parseToJsonElement(raw) as? JsonObject
    }.getOrNull()

    /**
     * 抽错误文案。
     *
     * 三种真实写法：
     * - `{"error":{"message":"...","type":"..."}}` —— OpenAI 标准
     * - `{"error":"..."}` —— 部分网关的简写
     * - `{"error":{"code":500}}` —— 没有 message，退化成通用文案
     */
    private fun errorMessage(root: JsonObject): String? {
        val err = root["error"] ?: return null
        return when (err) {
            is JsonObject ->
                err.stringOrNull("message")
                    ?: err.stringOrNull("type")
                    ?: "服务返回了未知错误"

            is JsonPrimitive -> err.contentOrNull

            else -> "服务返回了未知错误"
        }
    }

    /**
     * 取 content 的真实值，兼容两种形态：
     * 1. 字符串：`"content": "你好"`
     * 2. 数组：`"content": [{"type":"text","text":"你好"}]`
     *    多模态模型（以及部分中转）会把增量拆成数组；其中 `type` 不是 text 的
     *    元素（如 `tool_use`、`reasoning`）要跳过，不能把它们的 text 混进正文。
     *
     * 返回 null 表示「这个字段不存在或类型不认识」，返回 "" 表示「存在但为空」。
     * 上层对这两者都当成「没有增量」，但分开返回便于将来区分。
     */
    private fun contentOf(holder: JsonObject): String? {
        val content = holder["content"] ?: return null
        return when (content) {
            is JsonPrimitive -> content.contentOrNull

            is JsonArray -> buildString {
                for (part in content) {
                    // 数组元素可能是字符串，也可能是 {type, text} 对象。
                    if (part is JsonPrimitive) {
                        part.contentOrNull?.let { append(it) }
                        continue
                    }
                    val obj = part as? JsonObject ?: continue
                    // 只收文本分片；其它类型（工具调用、图片）不影响正文。
                    val type = obj.stringOrNull("type")
                    if (type != null && !type.equals("text", ignoreCase = true) &&
                        !type.equals("output_text", ignoreCase = true)
                    ) {
                        continue
                    }
                    obj.stringOrNull("text")?.let { append(it) }
                }
            }

            else -> null
        }
    }

    /**
     * 取思考过程增量，兼容两种字段名：
     * - `reasoning_content` —— DeepSeek-R1 / deepseek-reasoner 官方字段
     * - `reasoning`         —— 部分中转站与 OpenAI o 系列的字段
     * 另外兼容 `reasoning` 被写成对象 `{"content":"..."}` 的情况。
     */
    private fun reasoningOf(holder: JsonObject): String? {
        holder.stringOrNull("reasoning_content")?.let { if (it.isNotEmpty()) return it }

        return when (val r = holder["reasoning"]) {
            // 用 takeIf 而不是 ifEmpty{null}：后者要推断 R 为可空类型，写起来更绕
            is JsonPrimitive -> r.contentOrNull?.takeIf { it.isNotEmpty() }
            is JsonObject -> r.stringOrNull("content")?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    // ---- JsonElement 取值助手：类型不符一律当缺失，避免 ClassCastException ----

    private fun JsonObject.arrayOrNull(key: String): List<JsonElement>? =
        this[key]?.let { runCatching { it.jsonArray.toList() }.getOrNull() }

    private fun JsonObject.objectOrNull(key: String): JsonObject? =
        this[key]?.let { runCatching { it.jsonObject }.getOrNull() }

    private fun JsonObject.stringOrNull(key: String): String? =
        this[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    /**
     * 提供一个「宽松布尔」取值给将来可能的扩展用；当前解析不需要，
     * 但保留可以在不改调用点的情况下读 `is_final` 这类厂商字段。
     */
    @Suppress("unused")
    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        this[key]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
}
