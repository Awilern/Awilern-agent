// ============================================================================
// PromptRepository.kt —— 提示词模板仓库（单文件 JSON 存储）
// ============================================================================
// 这个文件干什么：
//   管理用户的提示词模板列表（新增 / 编辑 / 删除 / 启停 / 排序），
//   并提供「取出所有启用中正文、按顺序交给 ChatRequestBuilder」的接口。
//
// 为什么这样设计：
//   1. 模板是「全局设置」性质的数据（一套提示词对全部会话生效），
//      量级只有几十条，所以整个列表存**一个 JSON 文件**就够，
//      不必像会话那样一个文件一条。读全文的开销可以忽略。
//   2. 与 FileConversationStore 一样用「写临时文件 → rename」原子替换：
//      提示词是用户手打的心血，写到一半被杀进程就全丢了，代价比丢聊天记录更高。
//   3. [templates] 用内部 StateFlow 广播变更：文件没有变更通知机制，
//      由本类在每次写成功后主动推给订阅者，UI 因此不需要轮询。
//   4. 排序规则（order 升序、order 相同按 updatedAt 升序）在**读取时**统一应用，
//      而不是要求调用方自己排。这条规则同时被 [enabledContents] 复用，
//      保证「界面上看到的顺序」与「实际拼进 system 的顺序」完全一致 ——
//      这是用户最容易困惑、也最容易出 bug 的地方。
//
// 安全考量：
//   - 文件写在应用私有目录，其他 App 读不到。
//   - 提示词正文可能含用户隐私或自建的「越狱」提示，日志只打印条数与 id，
//     绝不打印正文。
//   - 单条正文长度上限 [MAX_CONTENT_CHARS]：防止用户误粘几十万字符的文本，
//      让每次请求都在超长 system 上浪费 token 甚至被服务端 400。
// ============================================================================

package com.awilern.chat.data.prompt

import com.awilern.chat.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * 一条提示词模板。
 *
 * - [enabled]：只有启用中的才会进 system。默认 false —— 新建的模板先看效果再启用，
 *   避免用户一保存就影响所有对话。
 * - [order]：显式排序值而不是依赖列表下标。用下标的话，删除一条就要重排全部，
 *   而并发编辑时下标会错位。显式 order 更像「稀疏索引」，容错更好。
 * - [updatedAt]：既是排序的次级依据，也是 UI 显示「最后修改时间」的来源。
 */
@Serializable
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

/**
 * 单文件实现。
 *
 * @param file 数据文件（如 filesDir/prompts.json）
 */
class FilePromptRepository(private val file: File) : PromptRepository {

    /** 串行化所有「读-改-写」，否则并发 upsert 会互相覆盖 */
    private val mutex = Mutex()

    /** 变更广播源。null = 尚未从磁盘读过 */
    private val revisions = MutableStateFlow<List<PromptTemplate>?>(null)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true // 这个文件很小，格式化后方便用户手工备份/编辑
    }

    private val serializer = ListSerializer(PromptTemplate.serializer())

    override fun templates(): Flow<List<PromptTemplate>> = flow {
        if (revisions.value == null) {
            revisions.compareAndSet(null, readAll())
        }
        emitAll(
            revisions.map { list ->
                // 统一的排序规则，见 companion 的 sortRule 说明
                (list ?: emptyList()).sortedWith(sortRule)
            },
        )
    }.flowOn(Dispatchers.IO)

    /**
     * 取出启用中的正文。
     *
     * 注意这里**直接在锁内同步读文件**，不复用 templates() 的 Flow：
     * 发消息的路径上多一层 Flow 订阅会引入不必要的挂起点，
     * 而且这里要的是「此刻磁盘上的真相」，读一次最直接。
     */
    override suspend fun enabledContents(): List<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            readAll()
                .sortedWith(sortRule)
                .asSequence()
                .filter { it.enabled }
                .map { it.content.trim() }
                .filter { it.isNotEmpty() }
                .toList()
        }
    }

    /**
     * 新增或更新。
     *
     * - id 为空串 → 新增：补 UUID、补 updatedAt、order 排到最后
     * - id 已存在 → 更新：保留原 createdAt 语义（本模型没有 createdAt，
     *   所以只保留原 order，除非调用方显式改了）
     * - id 不存在但非空 → 也按新增处理（容错：UI 可能拿着已删除的 id 提交）
     */
    override suspend fun upsert(template: PromptTemplate) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val now = System.currentTimeMillis()
                val current = readAll().toMutableList()

                // 正文截断：防止误粘超大文本
                val safeContent = template.content.take(MAX_CONTENT_CHARS)
                val safeName = template.name.trim().ifEmpty { "未命名提示词" }

                val existingIndex = current.indexOfFirst { it.id == template.id && it.id.isNotEmpty() }

                if (existingIndex >= 0) {
                    val old = current[existingIndex]
                    current[existingIndex] = template.copy(
                        id = old.id,
                        name = safeName,
                        content = safeContent,
                        // 保留原 order：编辑正文不该改变它在列表里的位置
                        order = template.order.takeIf { it != old.order && it >= 0 }
                            ?: old.order,
                        updatedAt = now,
                    )
                } else {
                    // 新增：order 取当前最大 +1，保证排在末尾
                    val nextOrder = (current.maxOfOrNull { it.order } ?: -1) + 1
                    current.add(
                        template.copy(
                            id = if (template.id.isEmpty()) UUID.randomUUID().toString() else template.id,
                            name = safeName,
                            content = safeContent,
                            order = nextOrder,
                            updatedAt = now,
                        ),
                    )
                }

                writeAll(current)
                publish(current)
                Logx.d(TAG, "upsert 完成，共 ${current.size} 条")
            }
        }
    }

    override suspend fun delete(id: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readAll()
                val remaining = current.filterNot { it.id == id }
                if (remaining.size == current.size) return@withLock

                // 删除后重排 order：保持 0,1,2... 连续，
                // 否则反复增删会留下大空隙，reorder 时容易算错。
                val normalized = remaining.sortedWith(sortRule)
                    .mapIndexed { index, t -> t.copy(order = index) }
                writeAll(normalized)
                publish(normalized)
            }
        }
    }

    override suspend fun setEnabled(id: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readAll().toMutableList()
                val idx = current.indexOfFirst { it.id == id }
                if (idx < 0) return@withLock

                // 切换启用状态更新 updatedAt（这是一次真实的修改）
                current[idx] = current[idx].copy(enabled = enabled, updatedAt = System.currentTimeMillis())
                writeAll(current)
                publish(current)
            }
        }
    }

    /**
     * 按给定顺序重写 order。
     *
     * 实现细节：先按 id 建索引，再按 [ids] 的顺序赋 0,1,2...。
     * 没出现在 ids 里的模板（用户拖拽时可能漏传）保持原相对顺序、排到后面，
     * 而不是被丢弃 —— 丢模板是用户无法接受的数据损失。
     */
    override suspend fun reorder(ids: List<String>) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readAll()
                val byId = current.associateBy { it.id }
                val now = System.currentTimeMillis()

                val reordered = ArrayList<PromptTemplate>(current.size)
                ids.forEach { id ->
                    byId[id]?.let { reordered.add(it) }
                }
                // 追加漏传的（按原排序规则保持相对顺序）
                val mentioned = ids.toSet()
                current.sortedWith(sortRule)
                    .filterNot { it.id in mentioned }
                    .forEach { reordered.add(it) }

                // 赋予连续 order
                val result = reordered.mapIndexed { index, t ->
                    if (t.order == index) t else t.copy(order = index, updatedAt = now)
                }

                writeAll(result)
                publish(result)
            }
        }
    }

    // ========================================================================
    // 文件操作
    // ========================================================================

    private fun readAll(): List<PromptTemplate> {
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString(serializer, file.readText())
        }.onFailure {
            // 文件损坏：按空列表继续跑，但**不删文件** —— 留给用户手工抢救
            Logx.w(TAG, "prompts 解析失败，按空列表处理", it)
        }.getOrDefault(emptyList())
    }

    private fun writeAll(list: List<PromptTemplate>) {
        atomicWrite(json.encodeToString(serializer, list))
    }

    /**
     * 原子写：写 `<file>.tmp` → rename。
     *
     * 理由同 FileConversationStore：避免半截 JSON 让用户的提示词全丢。
     */
    private fun atomicWrite(content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            tmp.writeText(content)
            if (tmp.renameTo(file)) return
            if (file.exists() && file.delete() && tmp.renameTo(file)) return
            Logx.w(TAG, "rename 失败，回落到直接写", null)
            file.writeText(content)
        } catch (t: Throwable) {
            Logx.w(TAG, "原子写失败", t)
            runCatching { file.writeText(content) }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    private fun publish(list: List<PromptTemplate>) {
        revisions.value = list
    }

    companion object {
        private const val TAG = "PromptRepo"

        /** 单条正文上限。8 万字符 ≈ 数万 token，已远超正常提示词所需。 */
        const val MAX_CONTENT_CHARS: Int = 80_000

        /**
         * 统一排序规则：order 升序，order 相同按 updatedAt 升序。
         *
         * 为什么 updatedAt 用升序而不是降序：两条 order 相同的模板，
         * 先写的排前面更符合「按顺序拼接提示词」的直觉，
         * 也让新建模板在 order 冲突时排在后面（更安全，不会顶掉已有的人设）。
         */
        private val sortRule: Comparator<PromptTemplate> =
            compareBy<PromptTemplate> { it.order }.thenBy { it.updatedAt }
    }
}
