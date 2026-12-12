package com.awilern.chat.ui.chat

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.awilern.chat.AppGraph
import com.awilern.chat.Logx
import com.awilern.chat.data.chat.ChatMessage
import com.awilern.chat.data.chat.ChatRequest
import com.awilern.chat.data.chat.ChatRequestBuilder
import com.awilern.chat.data.chat.ChatStreamClient
import com.awilern.chat.data.chat.ConversationStore
import com.awilern.chat.data.chat.Role
import com.awilern.chat.data.chat.StreamEvent
import com.awilern.chat.data.prefs.SettingsStore
import com.awilern.chat.data.prompt.PromptRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 聊天页的可变状态。
 *
 * 设计意图：把「界面上能看见的一切」收进一个不可变对象，
 * 屏幕只需订阅一份 [ChatUiState]，不用零散地读十几个字段，
 * 也不会出现「消息更新了但标题没更新」这类半更新状态。
 */
data class ChatUiState(
    /** 当前会话 id；null 表示还没落库的「新对话」，首条消息发出时才创建 */
    val conversationId: String? = null,
    val title: String = "新对话",
    val messages: List<ChatMessage> = emptyList(),
    /** 是否正在接收流式回复 */
    val streaming: Boolean = false,
    /** 正在流式写入的那条助手消息 id，用来只在它末尾画光标 */
    val streamingMessageId: String? = null,
) {
    /** 空对话（没有任何消息）时界面显示欢迎态而不是空白列表 */
    val isEmpty: Boolean get() = messages.isEmpty()
}

/**
 * 聊天页状态持有者。
 *
 * 设计意图与关键决策：
 *
 * 1. **会话懒创建**。进入聊天页不立刻建会话，等用户真的发出第一条消息才 `create()`。
 *    否则用户点进点出几次抽屉里就堆一串空「新对话」，列表很快没法看。
 *
 * 2. **流式期间不打盘**。每个 token 都 `replaceLast` 会疯狂写文件（契约要求原子写 + Mutex），
 *    所以增量只累积在内存 [buffer] 里并按 50ms 节流刷新界面，只有结束/失败/停止时才落盘一次。
 *
 * 3. **停止生成不丢内容**。用户点停止时先把 [buffer] 快照下来再取消协程，
 *    已经吐出来的文字仍然保存，符合 ChatGPT 的预期行为。
 *
 * 4. **重新生成不追加消息**。失败占位气泡上点「重新生成」会复用同一条助手消息的 id
 *    （`replaceLast`），历史长度不变，不会出现「一问两答」的错乱对话。
 *
 * 5. 所有持久化操作都在 [viewModelScope] 里，页面销毁即取消；
 *    但已落盘的内容不受影响。
 */
class ChatViewModel(
    private val store: ConversationStore,
    private val settings: SettingsStore,
    private val promptRepository: PromptRepository,
    private val client: ChatStreamClient,
    private val initialConversationId: String?,
) : ViewModel() {

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /** 当前会话 id，随懒创建更新 */
    private var conversationId: String? = initialConversationId

    /** 正在流式写入的助手消息 id */
    private var activeAssistantId: String? = null

    /** 流式协程句柄，用于「停止」 */
    private var streamJob: Job? = null

    /** 正文增量缓冲；界面从它取值，结束时整体落盘 */
    private val textBuffer = StringBuilder()

    /** 思考过程增量缓冲 */
    private val reasonBuffer = StringBuilder()

    /** 上次把 buffer 推到界面的时间，用于节流 */
    private var lastFlushAt = 0L

    /** 已经收尾过的助手消息 id，用于 finalize 幂等（正常结束与「停止」可能撞车） */
    private var finalizedFor: String? = null

    init {
        initialConversationId?.let { load(it) }
    }

    // ───────────────────────────── 会话加载 ─────────────────────────────

    /** 读取指定会话的标题与消息。切会话时复用。 */
    fun load(id: String) {
        viewModelScope.launch {
            val snapshot = runCatching { store.snapshot(id) }.getOrNull()
            conversationId = id
            _state.update {
                it.copy(
                    conversationId = id,
                    title = snapshot?.conversation?.title ?: "新对话",
                    messages = snapshot?.messages.orEmpty(),
                )
            }
        }
    }

    // ───────────────────────────── 发送 / 停止 ─────────────────────────────

    /**
     * 发送一条用户消息并开始流式接收。
     *
     * 顺序很重要：先落用户消息 → 再落一条空的助手占位 → 刷新界面（用户立刻看到自己发的话）
     * → 最后才发起网络请求。这样即使网络很慢，界面也不会「点了没反应」。
     */
    fun send(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || _state.value.streaming) return

        viewModelScope.launch {
            val id = ensureConversation()

            val userMessage = ChatMessage(
                id = newId(),
                role = Role.USER,
                content = text,
                createdAt = System.currentTimeMillis(),
            )
            store.append(id, userMessage)

            val assistant = ChatMessage(
                id = newId(),
                role = Role.ASSISTANT,
                content = "",
                createdAt = System.currentTimeMillis(),
            )
            store.append(id, assistant)

            val messages = store.load(id)
            _state.update {
                it.copy(
                    conversationId = id,
                    messages = messages,
                    title = it.title,
                )
            }

            // 只有第一条用户消息才自动起标题，后续不改名（用户可能已经手动改过）
            if (messages.count { it.role == Role.USER } == 1) {
                store.autoTitle(id, text)
                refreshTitle(id)
            }

            startStream(id, assistant.id)
        }
    }

    /** 用户点「停止」：先保下已有内容，再取消流。 */
    fun stop() {
        val id = conversationId ?: return
        val assistantId = activeAssistantId ?: return

        // 先快照，避免取消过程中又有增量挤进来导致内容不确定
        val partial = textBuffer.toString()
        val partialReason = reasonBuffer.toString()
        streamJob?.cancel()
        streamJob = null

        viewModelScope.launch {
            finalize(
                conversationId = id,
                assistantId = assistantId,
                content = partial,
                reasoning = partialReason,
                error = if (partial.isBlank()) "已停止生成" else null,
            )
        }
    }

    /**
     * 重新生成最后一条助手回复。
     *
     * 实现要点：复用原消息 id 原地清空再重跑，历史长度不变；
     * 组请求时会把这条空消息排除掉，避免把「空助手消息」当成上下文发给模型。
     *
     * 只在目标确实是**最后一条**时才执行：`replaceLast` 按定义覆盖列表末尾，
     * 如果目标不在末尾（理论上不会发生，但状态可能被并发改动），
     * 覆盖就会误伤别的消息。宁可什么都不做，也不要写坏历史。
     */
    fun regenerate() {
        if (_state.value.streaming) return
        val id = _state.value.conversationId ?: return
        val target = _state.value.messages.lastOrNull() ?: return
        if (target.role != Role.ASSISTANT) return

        viewModelScope.launch {
            val cleared = target.copy(content = "", reasoning = null, error = null)
            store.replaceLast(id, cleared)
            _state.update { st ->
                st.copy(messages = st.messages.map { if (it.id == cleared.id) cleared else it })
            }
            startStream(id, cleared.id)
        }
    }

    /**
     * 清空到「新对话」状态。不改路由，用户从顶栏点新建时由导航层换目的地。
     *
     * 注意：这里**不做落盘收尾**。用户点「新建对话」时若正在流式生成，
     * 已经吐出来的内容会随 `streamJob.cancel()` 一起丢掉——这是刻意选择：
     * 用户的意图是「我要开新的」，不是「把这条存下来」。
     * 想保留的话应该先点「停止」，那条路径会走 [finalize] 落盘。
     */
    fun newConversation() {
        streamJob?.cancel()
        streamJob = null
        activeAssistantId = null
        finalizedFor = null
        conversationId = null
        textBuffer.setLength(0)
        reasonBuffer.setLength(0)
        _state.value = ChatUiState()
    }

    // ───────────────────────────── 内部实现 ─────────────────────────────

    /** 首次发送时创建会话；已有会话直接返回 id。 */
    private suspend fun ensureConversation(): String {
        conversationId?.let { return it }
        val created = store.create("新对话")
        conversationId = created.id
        return created.id
    }

    /** 从仓库重新读标题（autoTitle 是写操作，标题不会随 Flow 自动回灌到本 VM）。 */
    private suspend fun refreshTitle(id: String) {
        val title = runCatching { store.snapshot(id)?.conversation?.title }.getOrNull() ?: return
        _state.update { if (it.conversationId == id) it.copy(title = title) else it }
    }

    /**
     * 发起流式请求。
     *
     * 这里一次性把「当前设置 + 启用中的提示词 + 历史消息」组装成 [ChatRequest]，
     * 不做任何缓存——用户刚在设置页改完模型就回来发消息，必须用新值。
     */
    private fun startStream(id: String, assistantId: String) {
        streamJob?.cancel()
        textBuffer.setLength(0)
        reasonBuffer.setLength(0)
        lastFlushAt = 0L
        activeAssistantId = assistantId
        finalizedFor = null

        _state.update { it.copy(streaming = true, streamingMessageId = assistantId) }

        streamJob = viewModelScope.launch {
            var failure: String? = null

            try {
                val current = settings.current()
                val apiKey = settings.currentApiKey()

                // 历史里排除正在生成的那条空助手消息，也排除 SYSTEM（由 builder 统一注入）
                val history = store.load(id)
                    .filter { it.id != assistantId && it.role != Role.SYSTEM }
                    .filterNot { it.role == Role.ASSISTANT && it.error != null && it.content.isBlank() }

                val systemBlock = ChatRequestBuilder.buildSystemBlock(
                    prompts = promptRepository.enabledContents(),
                    maxChars = current.systemPromptMaxChars,
                )

                val request = ChatRequest(
                    baseUrl = current.baseUrl,
                    apiKey = apiKey,
                    model = current.model,
                    messages = ChatRequestBuilder.build(systemBlock, history),
                    connectTimeoutMs = current.connectTimeoutMs,
                    readTimeoutMs = current.readTimeoutMs,
                    totalTimeoutMs = current.totalTimeoutMs,
                )

                client.stream(request).collect { event ->
                    when (event) {
                        is StreamEvent.Delta -> onDelta(assistantId, event)
                        is StreamEvent.Done -> Unit // 正常结束，循环自然收尾
                        is StreamEvent.Failure -> failure = event.message
                    }
                }
            } catch (ce: CancellationException) {
                // 用户点了停止：收尾工作已经由 stop() 负责，这里直接退出
                throw ce
            } catch (t: Throwable) {
                Logx.w(TAG, "流式请求异常", t)
                failure = "网络错误：${t.message ?: "未知异常"}"
            }

            // 取消后协程已结束，下面的代码不会执行；能走到这里说明是正常/失败收尾
            val content = textBuffer.toString()
            if (content.isBlank() && failure == null) {
                failure = "模型没有返回任何内容，请重试"
            }
            finalize(id, assistantId, content, reasonBuffer.toString(), failure)
        }
    }

    /** 处理一个增量：写入缓冲，按 50ms 节流推到界面。 */
    private fun onDelta(assistantId: String, delta: StreamEvent.Delta) {
        if (delta.reasoning != null) {
            reasonBuffer.append(delta.reasoning)
        } else {
            textBuffer.append(delta.text)
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastFlushAt < FLUSH_INTERVAL_MS) return
        lastFlushAt = now
        publishStreaming(assistantId)
    }

    /** 把缓冲里的正文写进对应消息（仅内存，不落盘）。 */
    private fun publishStreaming(assistantId: String) {
        val content = textBuffer.toString()
        val reasoning = reasonBuffer.toString().ifEmpty { null }
        _state.update { st ->
            st.copy(
                messages = st.messages.map {
                    if (it.id == assistantId) it.copy(content = content, reasoning = reasoning) else it
                },
            )
        }
    }

    /**
     * 收尾：把最终内容落盘并更新界面。
     *
     * `createdAt` 沿用占位消息原来的时间，保证「消息顺序」与「时间戳」始终一致，
     * 不会因为收尾时间晚于下一条消息而造成排序错乱。
     *
     * **幂等保护**：正常结束与用户点「停止」是两条路径，两者可能几乎同时触发
     * （流刚好读完、用户手也到了）。用 [finalizedFor] 记录已收尾的消息 id，
     * 第二次进来直接返回——否则会把同一条消息写两遍，
     * 而且第二次携带的可能是更旧的部分内容，反而覆盖掉完整的回答。
     */
    private suspend fun finalize(
        conversationId: String,
        assistantId: String,
        content: String,
        reasoning: String,
        error: String?,
    ) {
        if (finalizedFor == assistantId) return
        finalizedFor = assistantId

        val original = _state.value.messages.firstOrNull { it.id == assistantId }
        val finalMessage = ChatMessage(
            id = assistantId,
            role = Role.ASSISTANT,
            content = content,
            createdAt = original?.createdAt ?: System.currentTimeMillis(),
            reasoning = reasoning.ifBlank { null },
            error = error,
        )

        runCatching { store.replaceLast(conversationId, finalMessage) }
            .onFailure { Logx.w(TAG, "保存助手消息失败", it) }

        activeAssistantId = null
        _state.update { st ->
            st.copy(
                streaming = false,
                streamingMessageId = null,
                messages = st.messages.map { if (it.id == assistantId) finalMessage else it },
            )
        }
        refreshTitle(conversationId)
    }

    private fun newId(): String = UUID.randomUUID().toString()

    companion object {
        private const val TAG = "ChatViewModel"

        /** 流式刷新节流窗口（毫秒）。约 20fps，肉眼连贯又不会把主线程压满。 */
        private const val FLUSH_INTERVAL_MS = 50L

        /**
         * 构造工厂。
         *
         * 不用 Hilt：这里直接读 [AppGraph] 的单例。
         * 参数 [conversationId] 来自导航参数，所以工厂必须带参——这也是
         * 不用 `AndroidViewModel` 的原因（它拿不到路由参数）。
         */
        fun factory(conversationId: String?): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val graph = AppGraph.instance
                ChatViewModel(
                    store = graph.conversationStore,
                    settings = graph.settings,
                    promptRepository = graph.promptRepository,
                    client = graph.chatStreamClient,
                    initialConversationId = conversationId,
                )
            }
        }
    }
}
