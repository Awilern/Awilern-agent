package com.awilern.chat.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.awilern.chat.data.chat.ChatMessage
import com.awilern.chat.data.chat.Role

/**
 * 单条消息气泡。
 *
 * 布局意图（对标手机版 ChatGPT）：
 * - 用户消息：右对齐、浅灰底、圆角 18dp，最大宽度约 82% 屏宽，短消息不会被拉成一条通栏。
 * - 助手消息：左对齐、**无底色**，只用文字本身承载内容——长回答铺满整行更好读，
 *   加底色反而会让整页变成一块块色板。
 * - 圆角 18dp 统一，但贴着对齐侧的下角收窄到 6dp，形成「从对话流里长出来」的方向感。
 *
 * 关键交互：
 * - 助手消息在 [isStreaming] 为真时，末尾跟一个闪烁的方块光标。
 * - 推理模型返回的思考过程默认折叠成一行「已深度思考」，点一下展开/收起。
 * - [message] 带 `error` 时气泡内直接显示错误文案，并给「重新生成」按钮。
 */
@Composable
fun ChatBubble(
    message: ChatMessage,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    onRegenerate: (() -> Unit)? = null,
) {
    when (message.role) {
        Role.USER -> UserBubble(message, modifier)
        Role.ASSISTANT -> AssistantBubble(message, modifier, isStreaming, onRegenerate)
        // SYSTEM 消息不参与展示（提示词注入的那条从不落盘，这里只是兜底）
        Role.SYSTEM -> Unit
    }
}

/** 用户气泡：右对齐、浅灰底、圆角 18dp。 */
@Composable
private fun UserBubble(message: ChatMessage, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Text(
            text = message.content,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .widthIn(max = BUBBLE_MAX_WIDTH)
                .clip(
                    // 右下角收窄，视觉上「贴在右边」
                    RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp)
                )
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

/** 助手气泡：左对齐、无底色；支持思考过程折叠、流式光标、错误重试。 */
@Composable
private fun AssistantBubble(
    message: ChatMessage,
    modifier: Modifier = Modifier,
    isStreaming: Boolean,
    onRegenerate: (() -> Unit)?,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.Start,
    ) {
        // 思考过程：有内容才显示，默认折叠
        if (!message.reasoning.isNullOrBlank()) {
            ReasoningBlock(reasoning = message.reasoning)
            Spacer(Modifier.height(6.dp))
        }

        // 正文 + 光标。流式中内容为空时也要占位，否则光标没地方画。
        if (message.content.isNotEmpty() || isStreaming) {
            Row(
                modifier = Modifier
                    .widthIn(max = BUBBLE_MAX_WIDTH)
                    .clip(RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp))
                    .padding(vertical = 2.dp),
            ) {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (isStreaming) {
                    Spacer(Modifier.width(2.dp))
                    BlinkingCursor()
                }
            }
        }

        // 错误态：文案 + 重新生成
        if (!message.error.isNullOrBlank()) {
            Text(
                text = message.error,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (onRegenerate != null) {
                TextButton(
                    onClick = onRegenerate,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.size(6.dp))
                    Text("重新生成")
                }
            }
        }
    }
}

/**
 * 思考过程折叠块。
 *
 * 布局意图：推理模型的思考过程可能很长，默认只显示一行摘要，
 * 展开后给一个限高的可滚动区域（外层 LazyColumn 已能滚，这里用普通 Column 即可）。
 * 用弱化配色，明确「这是过程、不是答案」。
 */
@Composable
private fun ReasoningBlock(reasoning: String) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .semantics { contentDescription = if (expanded) "收起思考过程" else "展开思考过程" }
                .then(
                    Modifier.clickableLabel { expanded = !expanded }
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (expanded) "收起思考过程" else "已深度思考",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Text(
                text = reasoning,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, start = 4.dp),
            )
        }
    }
}

/**
 * 流式输出末尾的闪烁光标。
 *
 * 实现要点：用 [rememberInfiniteTransition] 做 0.15↔1.0 的透明度呼吸，
 * 周期 800ms；比逐帧重绘整个列表便宜得多——只有这个方块在重组。
 */
@Composable
private fun BlinkingCursor() {
    val transition = rememberInfiniteTransition(label = "cursor")
    val alpha by transition.animateFloat(
        initialValue = 0.15f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "cursorAlpha",
    )
    Text(
        text = "▍",
        fontSize = 16.sp,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.alpha(alpha),
    )
}

/** 气泡最大宽度：约占屏宽 82%，长回答也留出左侧呼吸空间。 */
private val BUBBLE_MAX_WIDTH = 300.dp

/**
 * 折叠标题的点击修饰符。
 *
 * 这里用普通 clickable（带涟漪）：虽然标题看起来像文字标签，
 * 但它是可点的，给一点视觉反馈比完全无反馈更不容易让人以为「点了没反应」。
 */
private fun Modifier.clickableLabel(onClick: () -> Unit): Modifier =
    this.then(Modifier.clickable(onClick = onClick))
