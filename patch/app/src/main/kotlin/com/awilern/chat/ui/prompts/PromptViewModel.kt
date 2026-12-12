package com.awilern.chat.ui.prompts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.awilern.chat.AppGraph
import com.awilern.chat.data.prompt.PromptTemplate
import com.awilern.chat.data.prompt.PromptRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 提示词页状态持有者（列表与编辑页共用）。
 *
 * 设计意图：
 * - 列表与编辑是两个目的地，但操作同一份数据，共用一个 ViewModel 可以避免
 *   「编辑页保存了、返回列表还是旧值」这种不一致——两边都读同一个 Flow。
 * - 编辑页的草稿（name/content）放在 [editDraft] 里而不是页面本地 state：
 *   这样旋转屏幕、或者从后台回来草稿都还在，不会白写。
 */
class PromptViewModel(private val repository: PromptRepository) : ViewModel() {

    /** 模板列表，按 order 升序（仓库保证） */
    private val _templates = MutableStateFlow<List<PromptTemplate>>(emptyList())
    val templates: StateFlow<List<PromptTemplate>> = _templates.asStateFlow()

    /** 编辑草稿；null 表示还没开始编辑 */
    private val _editDraft = MutableStateFlow<PromptTemplate?>(null)
    val editDraft: StateFlow<PromptTemplate?> = _editDraft.asStateFlow()

    /** 编辑页是否正在加载（新建时无加载，编辑已有项时先读出来） */
    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    init {
        viewModelScope.launch {
            repository.templates().collect { list -> _templates.value = list }
        }
    }

    /**
     * 打开编辑页。
     *
     * [templateId] 为空表示新建，给一个空白草稿（id 空串，保存时由仓库补 id）。
     *
     * 为什么这里要**直接从仓库读一次**、而不是查 [_templates]：
     * 列表页和编辑页是两个导航目的地，各自持有独立的 ViewModel 实例，
     * 编辑页刚创建时它自己的 [_templates] 还是空的（Flow 第一帧还没到）。
     * 若此时去查列表就会查不到，草稿变成空白——用户以为内容丢了。
     * 所以这里挂起等 `templates()` 的第一帧，确保能拿到真实内容。
     */
    fun beginEdit(templateId: String?) {
        // 幂等保护：旋转屏幕 / 进程重建后 LaunchedEffect 会再跑一次。
        // 若草稿已经在编辑同一个模板，就不要再从仓库读一遍覆盖掉用户未保存的修改。
        val wantedId = templateId.orEmpty()
        val existing = _editDraft.value
        if (existing != null && existing.id == wantedId) return

        if (wantedId.isBlank()) {
            _editDraft.value = PromptTemplate(id = "", name = "", content = "")
            return
        }
        _loading.value = true
        viewModelScope.launch {
            val found = runCatching {
                repository.templates().first().firstOrNull { it.id == wantedId }
            }.getOrNull()
            _editDraft.value = found ?: PromptTemplate(id = wantedId, name = "", content = "")
            _loading.value = false
        }
    }

    /** 编辑中的字段变化。只改内存草稿，不落盘。 */
    fun updateDraft(transform: (PromptTemplate) -> PromptTemplate) {
        _editDraft.update { it?.let(transform) }
    }

    /** 保存草稿。名称与内容都为空时不保存（避免产生无法辨认的空模板）。 */
    fun save(onDone: () -> Unit) {
        val draft = _editDraft.value ?: return
        if (draft.name.isBlank() && draft.content.isBlank()) {
            onDone()
            return
        }
        viewModelScope.launch {
            repository.upsert(
                draft.copy(
                    name = draft.name.ifBlank { "未命名提示词" },
                    updatedAt = System.currentTimeMillis(),
                )
            )
            _editDraft.value = null
            onDone()
        }
    }

    /** 删除一个模板。 */
    fun delete(id: String) {
        viewModelScope.launch { repository.delete(id) }
    }

    /** 切换启用状态。启用中的模板会拼进 system 提示词。 */
    fun toggleEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { repository.setEnabled(id, enabled) }
    }

    /**
     * 上移 / 下移。
     *
     * 实现要点：仓库只接受「完整的新顺序」，所以这里先在本地算出新列表再整体 reorder，
     * 不做逐条交换——逐条交换会触发多次写盘，中间态还可能被别人读到。
     */
    fun move(id: String, up: Boolean) {
        val list = _templates.value
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        val target = if (up) index - 1 else index + 1
        if (target !in list.indices) return
        val reordered = list.toMutableList().apply {
            val item = removeAt(index)
            add(target, item)
        }
        viewModelScope.launch { repository.reorder(reordered.map { it.id }) }
    }

    companion object {
        /**
         * 构造工厂。
         *
         * 注意：**列表页和编辑页各有一份实例**（导航目的地各自持有 ViewModelStore）。
         * 两者的一致性不靠共享实例，而靠都订阅同一个仓库的 Flow——
         * 仓库是单例（来自 [AppGraph]），任何一处写入，另一处的 Flow 都会收到新值。
         */
        val factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                PromptViewModel(AppGraph.instance.promptRepository)
            }
        }
    }
}
