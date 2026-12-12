package com.awilern.chat.ui.prompts

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.awilern.chat.ui.common.SecondaryScaffold

/**
 * 提示词编辑页。
 *
 * 布局意图：名称单行输入 + 内容多行输入，内容框吃掉剩余高度并支持内部滚动；
 * 整页套 [imePadding]，键盘弹出时输入区不会被遮住。
 *
 * 关键交互：
 * - 右上角勾号保存并返回；名称留空时自动填「未命名提示词」，不会存出一条空壳。
 * - 草稿存在 ViewModel 里，旋转屏幕或切后台回来都不会丢。
 * - [templateId] 为空是新建，非空则加载已有内容。
 */
@Composable
fun PromptEditScreen(
    templateId: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: PromptViewModel = viewModel(factory = PromptViewModel.factory)
    val draft by vm.editDraft.collectAsState()
    val loading by vm.loading.collectAsState()

    // 进入页面时初始化草稿。key 用 templateId：从编辑页跳到新建页时也能正确重置。
    LaunchedEffect(templateId) {
        vm.beginEdit(templateId)
    }

    val current = draft

    SecondaryScaffold(
        title = if (templateId.isNullOrBlank()) "新建提示词" else "编辑提示词",
        onBack = onBack,
        modifier = modifier,
        actions = {
            IconButton(
                onClick = { vm.save(onDone = onBack) },
                enabled = current != null,
            ) {
                Icon(Icons.Filled.Check, contentDescription = "保存")
            }
        },
    ) { inner ->
        if (current == null) {
            // 草稿还没就绪（正在从仓库读已有模板）。显示一个居中的转圈，
            // 而不是直接留白——留白会让人以为页面坏了。
            Box(
                modifier = Modifier.fillMaxSize().padding(inner),
                contentAlignment = Alignment.Center,
            ) {
                if (loading) {
                    CircularProgressIndicator()
                }
            }
            return@SecondaryScaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .imePadding()
                // 顺序很重要：先 verticalScroll 再 padding 内边距，
                // 保证滚动区域能到达最后一行（键盘弹出后底部留白仍可滚出来）。
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            OutlinedTextField(
                value = current.name,
                onValueChange = { name -> vm.updateDraft { it.copy(name = name) } },
                label = { Text("名称") },
                placeholder = { Text("例如：严谨的技术助手") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = current.content,
                onValueChange = { content -> vm.updateDraft { it.copy(content = content) } },
                label = { Text("内容") },
                placeholder = {
                    Text("例如：回答时先给结论，再给理由。不确定的地方要明说不确定。")
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp),
                minLines = 8,
            )

            Spacer(Modifier.height(12.dp))

            Text(
                text = "提示词会按列表顺序拼进 system 消息；只有启用中的才会生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
