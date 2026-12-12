package com.awilern.chat.ui.prompts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.awilern.chat.data.prompt.PromptTemplate
import com.awilern.chat.ui.common.EmptyHint
import com.awilern.chat.ui.common.SecondaryScaffold

/**
 * 提示词列表页。
 *
 * 布局意图：顶部说明一句（解释「启用中的模板会拼进 system」），下面是模板卡片列表。
 * 每张卡片一行标题 + 两行内容预览 + 底部一排操作（开关、上移、下移、删除）。
 *
 * 关键交互：
 * - 点卡片正文进编辑页；点开关就地切换启用状态（不跳页，改完立刻生效）。
 * - 上移/下移按钮在第一/最后一项时禁用（置灰而不是隐藏，位置稳定不跳动）。
 * - 删除要二次确认：提示词是用户手写的内容，误删很难恢复。
 */
@Composable
fun PromptListScreen(
    onBack: () -> Unit,
    onEdit: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: PromptViewModel = viewModel(factory = PromptViewModel.factory)
    val templates by vm.templates.collectAsState()
    var pendingDelete by remember { mutableStateOf<PromptTemplate?>(null) }

    SecondaryScaffold(
        title = "提示词",
        onBack = onBack,
        modifier = modifier,
        actions = {
            IconButton(onClick = { onEdit(null) }) {
                Icon(Icons.Filled.Add, contentDescription = "新建提示词")
            }
        },
    ) { inner ->
        if (templates.isEmpty()) {
            Column(modifier = Modifier.fillMaxSize().padding(inner)) {
                EmptyHint(
                    text = "还没有提示词",
                    subtitle = "提示词会拼进 system 消息，用来固定模型的语气与规则",
                    icon = Icons.Filled.ChatBubbleOutline,
                )
            }
            return@SecondaryScaffold
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inner),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    text = "启用中的提示词会按顺序拼进每次请求的 system 消息。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }

            items(items = templates, key = { it.id }) { template ->
                // 上移/下移的可用性按列表顺序算：第一项不能上移，最后一项不能下移。
                // 用 indexOfFirst 而不是 itemsIndexed：后者在 LazyColumn 里会多算一次，
                // 而且我们要的本来就是「模板列表里的位置」而非「可见项位置」。
                val index = templates.indexOfFirst { it.id == template.id }
                PromptCard(
                    template = template,
                    canMoveUp = index > 0,
                    canMoveDown = index in 0 until templates.lastIndex,
                    onEdit = { onEdit(template.id) },
                    onToggle = { enabled -> vm.toggleEnabled(template.id, enabled) },
                    onMoveUp = { vm.move(template.id, up = true) },
                    onMoveDown = { vm.move(template.id, up = false) },
                    onDelete = { pendingDelete = template },
                )
            }
        }
    }

    val target = pendingDelete
    if (target != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除提示词") },
            text = { Text("「${target.name}」将被永久删除，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.delete(target.id)
                        pendingDelete = null
                    },
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }
}

/**
 * 单张提示词卡片。
 *
 * 布局意图：标题与内容都限行数，保证卡片高度稳定、列表不跳；
 * 操作按钮放在卡片底部而不是悬浮，避免和正文的点击区域重叠。
 */
@Composable
private fun PromptCard(
    template: PromptTemplate,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = template.name.ifBlank { "未命名提示词" },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = template.enabled,
                    onCheckedChange = onToggle,
                )
            }

            if (template.content.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = template.content,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(6.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (template.enabled) "已启用" else "未启用",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (template.enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outline
                    },
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                    Icon(
                        imageVector = Icons.Filled.ArrowUpward,
                        contentDescription = "上移",
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                    Icon(
                        imageVector = Icons.Filled.ArrowDownward,
                        contentDescription = "下移",
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
