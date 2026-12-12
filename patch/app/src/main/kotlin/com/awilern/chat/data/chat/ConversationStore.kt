// ============================================================================
// ConversationStore.kt —— 会话与消息的本地文件存储
// ============================================================================
// 这个文件干什么：
//   把会话列表与会话消息存到应用私有目录，提供「新建 / 改名 / 删除 / 读消息 /
//   追加 / 覆盖最后一条 / 取快照 / 自动起标题」这套操作。
//
// 为什么用文件而不是 Room：
//   底座已经删掉 Room 与 KSP（注解处理器在 Kotlin 2.x 上迁移成本高）。
//   聊天数据的规模是「几十到几百个会话」，读写频率是「每轮对话一次」，
//   完全不需要 SQLite 的查询能力 —— 一个 index.json + 每个会话一个消息文件，
//   比引入一整套 ORM 依赖省事得多，且没有 schema 迁移的后顾之忧。
//
// 为什么这样设计：
//   1. 目录结构把「列表」与「正文」分开：
//        <dir>/index.json            → List<Conversation>（只有头部，很小）
//        <dir>/messages/<id>.json    → List<ChatMessage>
//      抽屉只读 index.json 一次就能渲染全部会话，不必逐个读消息文件。
//   2. 所有写操作走「写临时文件 → rename」。rename 在同一文件系统内是原子的，
//      所以掉电/被杀进程时要么是旧文件、要么是新文件，**不会**出现写了一半
//      的 JSON 把整个会话列表搞坏。这是本文件最重要的健壮性设计。
//   3. 全部写操作用一个 [Mutex] 串行化。append 与 replaceLast 都做「读全文-
//      改-写回」，不串行化就会丢更新（流式结束时正好用户又发了一条）。
//   4. [conversations] 用 callbackFlow + 内部 MutableStateFlow 广播：
//      文件本身没有「变更通知」，所以由本类在每次写成功后主动重读 index 并推给
//      收集者。比让 UI 轮询省电，也避免了 UI 层自己维护一份缓存造成两套真相。
//   5. 会话上限 200，超出删 updatedAt 最旧的（连同消息文件一起删，避免残留垃圾）。
//      单机长期使用会有上万条数据的可能，不设上限迟早把存储塞满。
//
// 安全考量：
//   - 全部数据只写应用私有目录（Context.filesDir），其他 App 无法直接读取；
//     Manifest 里 allowBackup=false 保证不会被备份出去。
//   - 这里**绝不**存 API Key 或令牌（那些走 SecretBox 加密，见 data/security）。
//   - 日志只打印会话 id 与条数，不打印消息正文（属于用户隐私）。
//   - 删除会话时同时删消息文件，防止「用户以为删干净了，其实正文还在磁盘上」。
// ============================================================================

package com.awilern.chat.data.chat

import com.awilern.chat.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** 一个会话 + 它的全部消息。UI 打开某个会话时用这个一次性拿全。 */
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
 * 文件实现。
 *
 * @param dir 存放目录。首次使用时自动创建（含 messages 子目录）。
 */
class FileConversationStore(private val dir: File) : ConversationStore {

    private val indexFile = File(dir, "index.json")
    private val messagesDir = File(dir, "messages")

    /** 串行化所有「读-改-写」，避免并发 append 丢更新 */
    private val mutex = Mutex()

    /**
     * 变更广播源。
     *
     * 用 StateFlow 而不是 SharedFlow：新收集者（例如重建后的抽屉）需要**立刻**
     * 拿到当前值，而不是等下一次变更才首次发射。
     * 初始为 null 表示「尚未从磁盘读过」，收集时先做一次懒加载。
     */
    private val revisions = MutableStateFlow<List<Conversation>?>(null)

    private val json = Json {
        ignoreUnknownKeys = true   // 老版本数据多出字段时不崩
        encodeDefaults = true
        prettyPrint = false
    }

    private val conversationListSerializer = ListSerializer(Conversation.serializer())
    private val messageListSerializer = ListSerializer(ChatMessage.serializer())

    // ========================================================================
    // 读
    // ========================================================================

    /**
     * 会话列表流。
     *
     * 首次收集时读磁盘（在 IO 线程），之后跟着 [revisions] 走。
     * 排序在这里做而不是在读盘时做：排序规则属于「对外语义」，
     * 让所有调用方拿到的顺序一致，UI 不必再排一遍。
     */
    override fun conversations(): Flow<List<Conversation>> = flow {
        // 懒加载：只有当缓存为空时才真正读盘，避免每次收集都扫一次文件
        if (revisions.value == null) {
            val loaded = readIndex()
            // 只在仍为空时写入，防止并发首次收集互相覆盖
            revisions.compareAndSet(null, loaded)
        }
        emitAll(revisions.asStateFlow().map { list ->
            // null 兜底成空列表：读盘失败时 UI 显示「还没有对话」而不是崩溃
            (list ?: emptyList()).sortedByDescending { it.updatedAt }
        })
    }.flowOn(Dispatchers.IO)

    override suspend fun load(id: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        readMessages(id)
    }

    override suspend fun snapshot(id: String): ConversationSnapshot? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val conversation = readIndex().firstOrNull { it.id == id } ?: return@withLock null
            ConversationSnapshot(conversation = conversation, messages = readMessages(id))
        }
    }

    // ========================================================================
    // 写
    // ========================================================================

    /**
     * 新建会话。
     *
     * 时间戳同时用于 createdAt 与 updatedAt：新会话必然排在列表最顶端。
     * 建完立刻做一次超出上限的淘汰 —— 保持磁盘上始终不超过 200 个会话。
     */
    override suspend fun create(title: String): Conversation = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val conversation = Conversation(
                id = UUID.randomUUID().toString(),
                title = title.ifBlank { "新对话" },
                createdAt = now,
                updatedAt = now,
            )

            val current = readIndex()
            val updated = (current + conversation).sortedByDescending { it.updatedAt }
            val trimmed = enforceLimit(updated)
            writeIndex(trimmed)
            publish(trimmed)

            Logx.d(TAG, "create id=${conversation.id} total=${trimmed.size}")
            conversation
        }
    }

    override suspend fun rename(id: String, title: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readIndex()
                val idx = current.indexOfFirst { it.id == id }
                if (idx < 0) return@withLock // 会话已被删除：静默忽略，别让 UI 崩

                val safeTitle = title.trim().ifEmpty { "未命名对话" }
                val updated = current.toMutableList()
                // 改名**不**改 updatedAt：否则用户整理列表会把顺序搞乱，
                // 而「最近聊过」才应该是排序依据。
                updated[idx] = updated[idx].copy(title = safeTitle)
                writeIndex(updated)
                publish(updated)
            }
        }
    }

    override suspend fun delete(id: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readIndex()
                val remaining = current.filterNot { it.id == id }
                if (remaining.size == current.size) return@withLock // 本来就没有

                writeIndex(remaining)
                // 先删索引再删文件：即使删文件失败，用户也看不到这个会话了；
                // 反过来则可能出现「索引还在但消息已空」的破会话。
                deleteMessagesFile(id)
                publish(remaining)
                Logx.d(TAG, "delete id=$id total=${remaining.size}")
            }
        }
    }

    /**
     * 追加一条消息。
     *
     * 同时更新会话的 updatedAt —— 这是列表排序与 LRU 淘汰的唯一依据。
     */
    override suspend fun append(id: String, message: ChatMessage) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val messages = readMessages(id).toMutableList()
                messages.add(message)
                writeMessages(id, messages)

                touch(id)
            }
        }
    }

    /**
     * 覆盖最后一条。
     *
     * 用途：流式开始时先 append 一个空助手占位，结束后把气泡内容替换成完整文本
     * （或失败文案）。若消息列表为空（异常情形），退化成 append，
     * 保证内容不会因为一次竞态而彻底丢失。
     */
    override suspend fun replaceLast(id: String, message: ChatMessage) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val messages = readMessages(id).toMutableList()
                if (messages.isEmpty()) {
                    messages.add(message)
                } else {
                    // 覆盖最后一条但**保留原 id**：UI 用 id 做 LazyColumn 的 key，
                    // 换 id 会导致整行被当作新元素重组，视觉上闪一下。
                    val last = messages.last()
                    messages[messages.lastIndex] = message.copy(id = last.id)
                }
                writeMessages(id, messages)

                touch(id)
            }
        }
    }

    /**
     * 用首条用户消息自动起标题。
     *
     * 规则（契约第 8 节）：取前 20 字、去换行。
     * 额外做两件事：合并连续空白（避免标题里出现一排空格），
     * 以及超过 20 字时补省略号（让用户知道标题被截短了）。
     */
    override suspend fun autoTitle(id: String, firstUserText: String) {
        val title = buildAutoTitle(firstUserText)
        if (title.isEmpty()) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readIndex()
                val idx = current.indexOfFirst { it.id == id }
                if (idx < 0) return@withLock
                val updated = current.toMutableList()
                updated[idx] = updated[idx].copy(title = title)
                writeIndex(updated)
                publish(updated)
            }
        }
    }

    // ========================================================================
    // 文件操作
    // ========================================================================

    /** 读 index.json；文件缺失或损坏时返回空列表（绝不让坏数据把 App 卡死） */
    private fun readIndex(): List<Conversation> {
        ensureDirs()
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString(conversationListSerializer, indexFile.readText())
        }.onFailure {
            // 损坏的索引不删除：留着能让用户/开发者手工抢救，
            // 但这一次当作空列表继续跑。
            Logx.w(TAG, "index.json 解析失败，按空列表处理", it)
        }.getOrDefault(emptyList())
    }

    private fun writeIndex(list: List<Conversation>) {
        atomicWrite(indexFile, json.encodeToString(conversationListSerializer, list))
    }

    private fun readMessages(id: String): List<ChatMessage> {
        val file = messagesFile(id)
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString(messageListSerializer, file.readText())
        }.onFailure {
            Logx.w(TAG, "messages/$id.json 解析失败，按空列表处理", it)
        }.getOrDefault(emptyList())
    }

    private fun writeMessages(id: String, messages: List<ChatMessage>) {
        ensureDirs()
        atomicWrite(messagesFile(id), json.encodeToString(messageListSerializer, messages))
    }

    private fun deleteMessagesFile(id: String) {
        runCatching { messagesFile(id).delete() }
    }

    private fun messagesFile(id: String): File = File(messagesDir, "$id.json")

    /**
     * 原子写：先写 `<file>.tmp` 再 rename 覆盖。
     *
     * 为什么必须这样：
     *   File.writeText 是「先截断再写」。写到一半被杀进程 → 磁盘上留下半截 JSON
     *   → 下次启动整个会话列表读不出来（用户视角是「聊天记录全没了」）。
     *   rename 在 POSIX 上是原子的：要么旧内容，要么完整新内容。
     *
     * 注意 renameTo 在部分 Android 文件系统上跨目录会失败；这里 tmp 与目标同目录，
     * 所以始终是同文件系统内 rename，成功率高。失败时回落到直接写（并记日志），
     * 宁可冒一次风险也不能让保存操作直接失败。
     */
    private fun atomicWrite(target: File, content: String) {
        ensureDirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(content)
            if (tmp.renameTo(target)) return
            // 某些情况下目标已存在且 renameTo 不支持覆盖（少见），先删再试一次
            if (target.exists() && target.delete() && tmp.renameTo(target)) return
            Logx.w(TAG, "rename 失败，回落到直接写：${target.name}", null)
            target.writeText(content)
        } catch (t: Throwable) {
            Logx.w(TAG, "原子写失败：${target.name}", t)
            // 兜底：尽力直接写，避免用户消息彻底丢失
            runCatching { target.writeText(content) }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    private fun ensureDirs() {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            if (!messagesDir.exists()) messagesDir.mkdirs()
        }
    }

    /**
     * 更新某个会话的 updatedAt 并落盘。
     *
     * 只改时间戳不重新排序写入：排序由 [conversations] 读取时统一处理，
     * 磁盘上的顺序不重要，少一次排序开销。
     */
    private fun touch(id: String) {
        val current = readIndex()
        val idx = current.indexOfFirst { it.id == id }
        // 会话不存在（比如并发删除）：不动索引，消息文件已写入，不影响后续读取
        if (idx < 0) return

        val updated = current.toMutableList()
        updated[idx] = updated[idx].copy(updatedAt = System.currentTimeMillis())
        writeIndex(updated)
        publish(updated)
    }

    /**
     * 淘汰超出上限的会话。
     *
     * @param sorted 已按 updatedAt 倒序的完整列表
     * @return 前 [MAX_CONVERSATIONS] 条，并删除其余会话的消息文件
     */
    private fun enforceLimit(sorted: List<Conversation>): List<Conversation> {
        if (sorted.size <= MAX_CONVERSATIONS) return sorted

        val keep = sorted.take(MAX_CONVERSATIONS)
        val evicted = sorted.drop(MAX_CONVERSATIONS)
        for (c in evicted) {
            deleteMessagesFile(c.id)
            Logx.d(TAG, "淘汰旧会话 id=${c.id}")
        }
        return keep
    }

    /** 把最新列表推给所有收集者 */
    private fun publish(list: List<Conversation>) {
        revisions.value = list
    }

    companion object {
        private const val TAG = "ConvStore"

        /** 会话上限，超出删最旧的。200 个会话 ≈ 几 MB，对手机存储很轻。 */
        const val MAX_CONVERSATIONS: Int = 200

        /** 标题最大字符数（契约第 8 节：取前 20 字） */
        private const val TITLE_MAX_CHARS = 20

        /**
         * 由首条用户消息生成标题。
         *
         * 做成 pure-ish 的静态函数（不碰文件），以便 UI 预览与单测复用：
         * 1. 把换行/制表符/连续空格压成单个空格 —— 标题栏不能有换行
         * 2. trim
         * 3. 超过 20 字截断并补「…」
         * 4. 空内容返回空串，由调用方决定是否改名
         */
        fun buildAutoTitle(firstUserText: String): String {
            // \s+ 覆盖 \n \r \t 与全角空格的常见变体
            val flattened = firstUserText.replace(Regex("[\\s\\u3000]+"), " ").trim()
            if (flattened.isEmpty()) return ""
            return if (flattened.length <= TITLE_MAX_CHARS) {
                flattened
            } else {
                flattened.take(TITLE_MAX_CHARS) + "…"
            }
        }
    }
}
