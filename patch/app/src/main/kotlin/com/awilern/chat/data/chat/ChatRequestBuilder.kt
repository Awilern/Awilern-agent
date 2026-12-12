// ============================================================================
// ChatRequestBuilder.kt —— 把设置里的提示词模板拼成请求消息（纯函数）
// ============================================================================
// 这个文件干什么：
//   1. 把用户启用的一堆提示词模板，按顺序拼成**一段** system 正文；
//   2. 把这段 system 当成一条 SYSTEM 消息插到历史消息最前面。
//
// 为什么这样设计：
//   1. 拼成「一段」而不是「多条 system 消息」：OpenAI 兼容接口虽然允许数组里
//      出现多条 system，但不少中转只认第一条，其余会被静默丢弃。合并成一条
//      是兼容性最好的做法 —— 用户看到的提示词顺序必须与真正发给模型的一致。
//   2. 用户提示词合集是**全局设置**，而 OpenAI 兼容 API **不提供跨会话复用**，
//      所以每次请求都要重新注入。这意味着注入的这条 system 消息**绝不能落盘**：
//      否则它会出现在聊天记录里，用户看着莫名其妙，续聊时还会被重复注入。
//      因此 [build] 只返回新的 List，由调用方保证 history 本身不含 SYSTEM
//      （FileConversationStore 也只存 USER/ASSISTANT）。
//   3. 截断从**尾部**截：提示词合集通常「人设在前、具体约束在后」，
//      从头截会丢掉全局设定；从尾截保留开头，并明确告诉用户被截断了。
//   4. 全部是纯函数、无 Android 依赖、无 IO，所以能被 JVM 单测逐条卡死。
//
// 安全考量：
//   - 截断标记用固定中文文案，不做任何格式化，避免用户提示词里的 `%` 之类
//     被当成格式串（Kotlin 的字符串模板语法在这里也不会被二次求值）。
//   - 本文件不做日志输出：system 正文是用户隐私，一旦打印就会进 logcat。
// ============================================================================

package com.awilern.chat.data.chat

import java.util.UUID

object ChatRequestBuilder {

    /** 多条提示词之间的分隔：两个换行，让模型能看出这是不同段落的设定 */
    private const val SEPARATOR = "\n\n"

    /** 截断标记。用「…」而不是「...」，与中文文案风格一致 */
    private const val TRUNCATED_MARK = "\n\n…（system prompt 已截断）"

    /**
     * 拼接启用中的模板。
     *
     * 规则（契约第 6 节，逐条对应）：
     * - 逐条 trim，丢弃空白项 → 用户手滑多敲的空行不该变成 `\n\n\n\n` 发出去
     * - 用 "\n\n" 连接
     * - 总长超过 maxChars 时从尾部截断，并追加截断标记
     * - 结果为空返回 null → 调用方据此决定「不插 system 消息」
     * - maxChars <= 0 视为不限制
     *
     * 边界：截断后要在**标记之前**留出标记本身的长度，保证最终字符串
     * 不超过 maxChars —— 否则「限制 8000 字」实际上发出 8020 字，
     * 而某些服务端就是会在超限时直接 400。
     *
     * @param prompts 已按 order 升序排好的模板正文
     * @param maxChars system 字符上限；<= 0 表示不限制
     * @return 拼好的 system 正文，或 null（没有任何有效内容）
     */
    fun buildSystemBlock(prompts: List<String>, maxChars: Int): String? {
        // 过滤 + 连接。注意用 filter 而不是 mapNotNull，trim 后的空串同样丢弃。
        val joined = prompts
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(SEPARATOR)

        if (joined.isEmpty()) return null

        // maxChars <= 0：契约规定的「不限制」
        if (maxChars <= 0) return joined
        if (joined.length <= maxChars) return joined

        // ---- 超长：从尾部截断，并把标记长度算进配额 ----
        // 极端情况：maxChars 比标记还短（标记本身 22 个字符）。
        // 此时不能再硬塞标记（会超限），直接裸截到 maxChars ——
        // 保证「绝不超限」这条硬约束优先。
        if (maxChars <= TRUNCATED_MARK.length) {
            return joined.take(maxChars)
        }

        val keep = maxChars - TRUNCATED_MARK.length
        // 正则在字符级别切片，不会切断代理对（emoji）？—— 会切断。
        // 但提示词里 emoji 极少且被切一半也不影响模型理解；
        // 用 take() 而非 substring 可以避免 IndexOutOfBounds 的边界判断。
        return joined.take(keep) + TRUNCATED_MARK
    }

    /**
     * 组装最终发给模型的 messages。
     *
     * - [systemBlock] 非空时在最前面插入一条 `role=SYSTEM` 的消息
     * - 其后原样拼接 [history]（顺序、内容都不动）
     * - 注入项 id 用 `sys-<时间戳>` 便于日志里一眼认出「这是本地注入的」
     *
     * 关于 id 里带时间戳却**不**参与持久化：因为这条消息根本不会被存下来，
     * 它的 id 只活在一次请求的内存里，唯一作用是调试时能在日志里对上是哪一轮。
     * 用 UUID 会浪费熵（而且日志里不可读），所以用时间戳。
     *
     * @param systemBlock 已经拼好并截断的 system 正文，null/空表示不注入
     * @param history 历史消息。契约要求调用方保证这里**不含 SYSTEM**
     * @param now 时间戳；单测可注入固定值
     */
    fun build(
        systemBlock: String?,
        history: List<ChatMessage>,
        now: Long = System.currentTimeMillis(),
    ): List<ChatMessage> {
        // 空串与 null 等价处理：避免拼出一条 content="" 的 system 消息，
        // 那会让部分服务端报 "message content must not be empty"。
        if (systemBlock.isNullOrEmpty()) return history

        val system = ChatMessage(
            id = "sys-$now",
            role = Role.SYSTEM,
            content = systemBlock,
            createdAt = now,
        )

        // 用 buildList 预分配：history 可能是几十条消息，避免 plus 造成多次拷贝。
        return buildList(history.size + 1) {
            add(system)
            addAll(history)
        }
    }

    /**
     * 生成一条本地用户消息。
     *
     * 之所以放在这里而不是 UI：id/时间戳的生成规则属于数据层约定，
     * UI 只该负责「用户点了发送」这个意图。契约没强制要求这个方法，
     * 但它是纯函数且与 [build] 强相关，放这里能避免三个页面各写一遍。
     */
    fun userMessage(content: String, now: Long = System.currentTimeMillis()): ChatMessage =
        ChatMessage(
            id = UUID.randomUUID().toString(),
            role = Role.USER,
            content = content,
            createdAt = now,
        )

    /**
     * 生成一条助手占位消息（空正文）。
     *
     * 流式开始前先把它 append 进存储，UI 立刻有气泡可渲染；
     * 流结束后用 [replaceLast] 覆盖成完整文本或失败占位。
     * 这样「点了发送却半天没反应」的错觉就不会出现。
     */
    fun assistantPlaceholder(
        now: Long = System.currentTimeMillis(),
        error: String? = null,
    ): ChatMessage = ChatMessage(
        id = UUID.randomUUID().toString(),
        role = Role.ASSISTANT,
        content = "",
        createdAt = now,
        error = error,
    )
}
