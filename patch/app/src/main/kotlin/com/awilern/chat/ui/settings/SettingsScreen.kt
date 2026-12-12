package com.awilern.chat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.awilern.chat.AppGraph
import com.awilern.chat.data.chat.ChatMessage
import com.awilern.chat.data.chat.ChatRequest
import com.awilern.chat.data.chat.ChatStreamClient
import com.awilern.chat.data.chat.Role
import com.awilern.chat.data.chat.StreamEvent
import com.awilern.chat.data.prefs.AppSettings
import com.awilern.chat.data.prefs.SettingsStore
import com.awilern.chat.ui.common.SecondaryScaffold
import com.awilern.chat.ui.common.SectionCard
import com.awilern.chat.ui.common.SwitchRow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

/** 测试连接的三种结果，界面据此显示不同颜色与文案。 */
sealed interface TestResult {
    data object Idle : TestResult
    data object Running : TestResult
    data class Ok(val detail: String) : TestResult
    data class Failed(val message: String) : TestResult
}

/**
 * 设置页状态持有者。
 *
 * 设计意图：
 * - 设置项分两类：**文本类**（地址、模型、超时）用草稿态，用户点「保存」才落盘，
 *   避免边打字边写盘（地址打到一半就变成非法 URL）；**开关类**（水印）即时生效，
 *   因为开关的反馈必须是即时的。
 * - 「测试连接」用最小请求真打一次：只发一句「ping」，收到任意 Delta 或 Done 就算通。
 *   这比只校验 URL 格式有用得多——格式合法但密钥错、模型不存在的情况非常常见。
 */
class SettingsViewModel(
    private val settings: SettingsStore,
    private val client: ChatStreamClient,
) : ViewModel() {

    /** 已落盘的设置，用于展示与对比 */
    private val _saved = MutableStateFlow(AppSettings())
    val saved: StateFlow<AppSettings> = _saved.asStateFlow()

    /** 已落盘的 API Key（明文只在内存里） */
    private val _apiKey = MutableStateFlow<String?>(null)
    val apiKey: StateFlow<String?> = _apiKey.asStateFlow()

    /** 草稿态：用户正在编辑但还没保存的值 */
    private val _draft = MutableStateFlow(Draft())
    val draft: StateFlow<Draft> = _draft.asStateFlow()

    /** 测试连接结果 */
    private val _testResult = MutableStateFlow<TestResult>(TestResult.Idle)
    val testResult: StateFlow<TestResult> = _testResult.asStateFlow()

    /** 是否有未保存的修改 */
    private val _dirty = MutableStateFlow(false)
    val dirty: StateFlow<Boolean> = _dirty.asStateFlow()

    private var testJob: Job? = null

    /** 编辑中的字段集合。全部用 String 存，方便输入框直接绑定（数字框允许暂时为空）。 */
    data class Draft(
        val baseUrl: String = "",
        val model: String = "",
        val apiKey: String = "",
        val connectTimeoutMs: String = "30000",
        val readTimeoutMs: String = "300000",
        val totalTimeoutMs: String = "0",
        val systemPromptMaxChars: String = "8000",
    )

    init {
        viewModelScope.launch {
            settings.settings.collect { s ->
                _saved.value = s
                // 只在没有未保存修改时同步草稿，否则会把用户正在打的字冲掉
                if (!_dirty.value) {
                    _draft.value = Draft(
                        baseUrl = s.baseUrl,
                        model = s.model,
                        apiKey = _apiKey.value.orEmpty(),
                        connectTimeoutMs = s.connectTimeoutMs.toString(),
                        readTimeoutMs = s.readTimeoutMs.toString(),
                        totalTimeoutMs = s.totalTimeoutMs.toString(),
                        systemPromptMaxChars = s.systemPromptMaxChars.toString(),
                    )
                }
            }
        }
        viewModelScope.launch {
            settings.apiKey.collect { key ->
                _apiKey.value = key
                if (!_dirty.value) {
                    _draft.value = _draft.value.copy(apiKey = key.orEmpty())
                }
            }
        }
    }

    /** 任意字段变化。统一走这里，顺手置 dirty。 */
    fun onDraftChange(transform: (Draft) -> Draft) {
        _draft.value = transform(_draft.value)
        _dirty.value = true
        // 改完配置，上一次的测试结论就失效了
        if (_testResult.value !is TestResult.Running) {
            _testResult.value = TestResult.Idle
        }
    }

    /** 保存。数字字段解析失败时回落到原值，不让一个手滑把超时写成 0。 */
    fun save() {
        val d = _draft.value
        viewModelScope.launch {
            settings.update { s ->
                s.copy(
                    baseUrl = d.baseUrl.trim().ifBlank { s.baseUrl },
                    model = d.model.trim().ifBlank { s.model },
                    connectTimeoutMs = d.connectTimeoutMs.toLongOrNull()?.coerceAtLeast(1_000)
                        ?: s.connectTimeoutMs,
                    readTimeoutMs = d.readTimeoutMs.toLongOrNull()?.coerceAtLeast(1_000)
                        ?: s.readTimeoutMs,
                    totalTimeoutMs = d.totalTimeoutMs.toLongOrNull()?.coerceAtLeast(0)
                        ?: s.totalTimeoutMs,
                    systemPromptMaxChars = d.systemPromptMaxChars.toIntOrNull()?.coerceAtLeast(0)
                        ?: s.systemPromptMaxChars,
                )
            }
            settings.saveApiKey(d.apiKey.trim().ifBlank { null })
            _dirty.value = false
            // 保存后再从仓库读一遍，把规范化后的值（比如地址去尾斜杠）回填到草稿
            val fresh = settings.current()
            _draft.value = Draft(
                baseUrl = fresh.baseUrl,
                model = fresh.model,
                apiKey = settings.currentApiKey().orEmpty(),
                connectTimeoutMs = fresh.connectTimeoutMs.toString(),
                readTimeoutMs = fresh.readTimeoutMs.toString(),
                totalTimeoutMs = fresh.totalTimeoutMs.toString(),
                systemPromptMaxChars = fresh.systemPromptMaxChars.toString(),
            )
        }
    }

    /**
     * 测试连接。
     *
     * 用当前草稿里的值（而不是已保存的值），这样用户改完点测试就能直接验证，不用先保存一次。
     * 请求只发一条 "ping"，收到第一个增量 / Done / Failure 就够判断链路通不通。
     *
     * 实现要点：用 [firstOrNull] 提前结束，而不是在 collect 里抛自定义异常。
     * 因为 `Flow.catch` 只捕获**上游**异常，收集器自己抛的异常行为取决于实现，
     * 万一客户端内部把 emit 包在 try/catch 里，异常会被吞掉并误报成「连接失败」。
     * `firstOrNull` 内部走的是 AbortFlowException（CancellationException 的子类），
     * 任何规范实现的 `.catch` 都会原样重抛，这条路径的行为是确定的。
     */
    fun testConnection() {
        testJob?.cancel()
        _testResult.value = TestResult.Running
        val d = _draft.value

        testJob = viewModelScope.launch {
            val started = System.currentTimeMillis()
            var failure: String? = null

            val firstEvent = try {
                client.stream(
                    ChatRequest(
                        baseUrl = d.baseUrl.trim(),
                        apiKey = d.apiKey.trim().ifBlank { null },
                        model = d.model.trim(),
                        messages = listOf(
                            ChatMessage(
                                id = "test-${System.currentTimeMillis()}",
                                role = Role.USER,
                                content = "ping",
                                createdAt = System.currentTimeMillis(),
                            ),
                        ),
                        connectTimeoutMs = d.connectTimeoutMs.toLongOrNull() ?: 30_000,
                        readTimeoutMs = d.readTimeoutMs.toLongOrNull() ?: 60_000,
                        totalTimeoutMs = 60_000,
                    )
                ).firstOrNull { event ->
                    event is StreamEvent.Delta ||
                        event is StreamEvent.Done ||
                        event is StreamEvent.Failure
                }
            } catch (t: Throwable) {
                failure = "请求异常：${t.message ?: t::class.simpleName}"
                null
            }

            val elapsed = System.currentTimeMillis() - started
            _testResult.value = when {
                failure != null -> TestResult.Failed(failure!!)
                firstEvent is StreamEvent.Failure -> TestResult.Failed(firstEvent.message)
                firstEvent != null -> TestResult.Ok("连接正常，耗时 ${elapsed}ms")
                else -> TestResult.Failed("连接成功但没有返回内容，请检查模型名是否正确")
            }
        }
    }

    /** 切换水印。即时生效，不走保存按钮。 */
    fun setWatermarkEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settings.update { it.copy(watermarkEnabled = enabled) }
        }
    }

    companion object {
        val factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val graph = AppGraph.instance
                SettingsViewModel(graph.settings, graph.chatStreamClient)
            }
        }
    }
}

/**
 * 设置页。
 *
 * 布局意图：按「接口配置 / 会话参数 / 界面」分三组卡片，每组都有一句说明。
 * 底部固定「保存」按钮（有未保存修改时高亮），顶部不再放保存入口——
 * 设置项多，用户在页面中部改完不必滚回顶部。
 *
 * 关键交互：
 * - API Key 默认隐藏，右侧眼睛图标切换明文（旁边有「仅存本机、加密保存」提示）。
 * - 「测试连接」按钮在测试中变成转圈并禁用，结果用一行彩色文字显示在下方。
 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.factory)
    val draft by vm.draft.collectAsState()
    val saved by vm.saved.collectAsState()
    val testResult by vm.testResult.collectAsState()
    val dirty by vm.dirty.collectAsState()

    var keyVisible by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    SecondaryScaffold(
        title = "设置",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbar,
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {

            // ── 接口配置 ──
            SectionCard(title = "接口") {
                Column(modifier = Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = draft.baseUrl,
                        onValueChange = { v -> vm.onDraftChange { it.copy(baseUrl = v) } },
                        label = { Text("接口地址") },
                        placeholder = { Text("https://api.openai.com/v1") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "填完整根地址（含 /v1）。本地模型可填 http://127.0.0.1:11434/v1",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )

                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = draft.model,
                        onValueChange = { v -> vm.onDraftChange { it.copy(model = v) } },
                        label = { Text("模型") },
                        placeholder = { Text("gpt-4o-mini") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = draft.apiKey,
                        onValueChange = { v -> vm.onDraftChange { it.copy(apiKey = v) } },
                        label = { Text("API Key") },
                        placeholder = { Text("留空表示不带鉴权（本地模型）") },
                        singleLine = true,
                        visualTransformation = if (keyVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            IconButton(onClick = { keyVisible = !keyVisible }) {
                                Icon(
                                    imageVector = if (keyVisible) {
                                        Icons.Filled.VisibilityOff
                                    } else {
                                        Icons.Filled.Visibility
                                    },
                                    contentDescription = if (keyVisible) "隐藏密钥" else "显示密钥",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "密钥经系统密钥库加密后只存在本机，不会上传到任何服务器。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )

                    Spacer(Modifier.height(12.dp))

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { vm.testConnection() },
                            enabled = testResult !is TestResult.Running,
                        ) {
                            if (testResult is TestResult.Running) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("测试中…")
                            } else {
                                Text("测试连接")
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = {
                                vm.save()
                                scope.launch { snackbar.showSnackbar("已保存") }
                            },
                            enabled = dirty,
                        ) {
                            Text(if (dirty) "保存" else "已保存")
                        }
                    }

                    // 测试结果一行彩色文字，不弹窗打断操作
                    when (val r = testResult) {
                        is TestResult.Ok -> Text(
                            text = "✓ ${r.detail}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        is TestResult.Failed -> Text(
                            text = "✗ ${r.message}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        else -> Unit
                    }
                }
            }

            // ── 会话参数 ──
            SectionCard(title = "会话参数") {
                Column(modifier = Modifier.padding(16.dp)) {
                    NumberField(
                        label = "连接超时（毫秒）",
                        value = draft.connectTimeoutMs,
                        onChange = { v -> vm.onDraftChange { it.copy(connectTimeoutMs = v) } },
                    )
                    Spacer(Modifier.height(10.dp))
                    NumberField(
                        label = "流式读取超时（毫秒）",
                        value = draft.readTimeoutMs,
                        onChange = { v -> vm.onDraftChange { it.copy(readTimeoutMs = v) } },
                    )
                    Spacer(Modifier.height(10.dp))
                    NumberField(
                        label = "总时长上限（毫秒，0 表示不限）",
                        value = draft.totalTimeoutMs,
                        onChange = { v -> vm.onDraftChange { it.copy(totalTimeoutMs = v) } },
                    )
                    Spacer(Modifier.height(10.dp))
                    NumberField(
                        label = "System 提示词字符上限（0 表示不限）",
                        value = draft.systemPromptMaxChars,
                        onChange = { v -> vm.onDraftChange { it.copy(systemPromptMaxChars = v) } },
                    )
                }
            }

            // ── 界面 ──
            SectionCard(title = "界面") {
                SwitchRow(
                    title = "显示水印",
                    subtitle = "在聊天内容上叠加半透明水印，防止截图外流",
                    checked = saved.watermarkEnabled,
                    onCheckedChange = vm::setWatermarkEnabled,
                )
            }

            // ── 关于 ──
            SectionCard(title = "关于") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Awilern Chat", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "数据全部保存在本机",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

/** 只接受数字的输入框，避免用户输入非数字导致解析失败。 */
@Composable
private fun NumberField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { v ->
            // 只放行数字，粘贴进来的其它字符直接丢弃
            val digits = v.filter { it.isDigit() }
            onChange(digits)
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}
