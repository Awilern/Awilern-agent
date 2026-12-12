// ============================================================================
// ChatModels.kt —— 聊天域的全部数据模型
// ============================================================================
// 这个文件干什么：
//   定义消息、会话、流式事件这三类核心数据。它们是 UI 层、存储层、网络层共用的
//   最小词汇表，所以放在 data/chat 下，不依赖任何 Android 类。
//
// 为什么这样设计：
//   1. 全部 @Serializable：会话与消息要原样落盘成 JSON（FileConversationStore），
//      UI 层也会把它们塞进 rememberSaveable 之外的状态流里，免去手写映射。
//   2. [ChatMessage.error] 与 [ChatMessage.reasoning] 都做成可空字段而不是子类：
//      助手消息的「失败占位」和「思考过程」是同一行数据的两种附加属性，
//      拆成 sealed class 会让存储格式和 UI 渲染都变复杂，而它们并不互斥。
//   3. [StreamEvent] 用 sealed interface 而不是枚举：三种事件携带的载荷完全不同
//      （增量文本 / token 用量 / 错误文案），枚举只能塞一堆可空字段。
//   4. id 与时间戳由调用方注入（不在这里 new），这样单测可以给定固定值，
//      也方便存储层做「同一条消息覆盖写」的幂等判断。
//
// 安全考量：
//   - 这里的所有字段都会被写入应用私有目录的明文 JSON。因此**任何凭据都不得
//     放进这些模型**（API Key 走 SecretBox 加密，见 data/security/SecretBox.kt）。
//   - [ChatMessage.error] 里只放面向用户的中文文案，绝不放响应体原文或异常堆栈，
//     否则服务端返回的回显里可能带出密钥片段，而这些内容会落盘。
// ============================================================================

package com.awilern.chat.data.chat

import kotlinx.serialization.Serializable

/**
 * 消息角色。
 *
 * 用枚举而非字符串：拼请求体时要写回 wire 值，用 [wire] 统一转换，
 * 避免各处手写 "user" / "User" 导致服务端 400。
 *
 * [fromWire] 故意「兜底成 USER」而不是抛异常：服务端/中转可能返回奇怪的 role，
 * 聊天场景下按用户消息处理最安全（不会意外获得 system 权限去覆盖提示词）。
 */
@Serializable
enum class Role {
    SYSTEM,
    USER,
    ASSISTANT;

    companion object {
        /** 解析 wire 值，大小写不敏感；未知值兜底为 [USER] */
        fun fromWire(value: String): Role = when (value.lowercase()) {
            "system" -> SYSTEM
            "assistant" -> ASSISTANT
            else -> USER
        }
    }

    /** 写回请求体用的 wire 值（小写） */
    val wire: String get() = name.lowercase()
}

/**
 * 一条聊天消息。
 *
 * 存储与传输共用同一个类型：[ChatStreamClient] 只取 role + content 拼请求，
 * 忽略 id / createdAt / reasoning / error 这些本地字段。
 *
 * - [reasoning]：推理模型的思考过程。单独存而不是拼进 content，
 *   因为 UI 要把它折叠展示，且续聊时**不应**把它回传给服务端（会浪费 token）。
 * - [error]：非空表示这是一条「失败占位」助手消息。
 *   设计成占位而不是直接删掉，是为了让 UI 能就地显示错误并提供「重新生成」，
 *   同时保持列表里这一轮问答的位置稳定（否则删掉后用户会以为没点过发送）。
 */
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

/**
 * 会话头（不含消息正文）。
 *
 * 抽屉列表只需要这些字段，所以 index.json 只存 [Conversation]，
 * 消息正文单独存 messages/<id>.json —— 这样打开抽屉不必读全量消息，
 * 200 个会话的启动开销从「读 200 个文件」降到「读 1 个文件」。
 *
 * [updatedAt] 是列表排序与 LRU 淘汰的唯一依据，每次追加/覆盖消息都必须更新。
 */
@Serializable
data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 流式事件。
 *
 * 契约：`ChatStreamClient.stream()` 只发这三种（不含 Ignored 这类解析细节），
 * 让 ViewModel 的 when 分支保持封闭、可穷尽。
 */
sealed interface StreamEvent {

    /**
     * 增量文本。
     *
     * [reasoning] 非空表示这一段是「思考过程」的增量，而非正式回答的增量。
     * 两者分开是因为 UI 对它们的渲染方式完全不同（折叠块 vs 正文气泡），
     * 混成一个字段会让 UI 无法区分。
     */
    data class Delta(val text: String, val reasoning: String? = null) : StreamEvent

    /**
     * 正常结束。
     *
     * token 用量可空：不是所有服务端都支持 stream_options.include_usage
     * （本地 Ollama / LM Studio 常常不支持），缺失时保持 null 而不是填 0，
     * 让 UI 能区分「0 token」和「不知道」。
     */
    data class Done(
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
    ) : StreamEvent

    /**
     * 失败。
     *
     * [message] 必须是中文可读文案（网络错误 / 密钥无效 / 限流…），
     * 直接展示给用户，**不得包含 URL 里的密钥或原始响应体**。
     * [retryable] 告知 UI 是否值得给「重试/重新生成」按钮：
     * 超时、断网、5xx 可重试；401/403/404 重试也没用。
     */
    data class Failure(val message: String, val retryable: Boolean = false) : StreamEvent
}
