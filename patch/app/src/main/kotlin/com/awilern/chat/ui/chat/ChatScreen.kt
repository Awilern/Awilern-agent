package com.awilern.chat.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 聊天主界面。
 *
 * 布局意图（自上而下）：顶栏 → 消息列表（唯一可滚区域）→ 输入栏。
 * 整页用 [Column]，只有中间的 [LazyColumn] 参与滚动，输入栏永远钉在底部；
 * 键盘弹出时靠 [imePadding] 把输入栏顶上去，而不是让系统压缩窗口。
 *
 * 关键交互（自动滚动策略，契约 13.5）：
 * - **流式跟随**：只要用户还贴在底部，每来一段增量就滚到底。
 * - **用户上滑即停跟随**：一旦检测到用户手动离开底部，立刻停止自动滚动并弹出「回到底部」按钮。
 *   否则用户想往回翻看历史时会被不停拽回底部，这是聊天 App 最恼人的体验问题。
 * - **回到底部**：点按钮滚回底部，并恢复跟随。
 *
 * 实现细节：判断「是否贴底」看最后一项的底边是否落在视口内（带容差），
 * 而不是简单比较 `firstVisibleItemIndex == lastIndex`——一条超长消息本身就占满一屏，
 * 那种写法会把「正在读中间」误判成「已经在底部」。
 */
@Composable
fun ChatScreen(
    state: ChatUiState,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onRegenerate: () -> Unit,
    onOpenDrawer: () -> Unit,
    onNewConversation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // 是否贴在底部。用 derivedStateOf 收敛成布尔值，滚动时只重组依赖它的部分。
    val atBottom by remember(listState) {
        derivedStateOf { listState.isAtBottom() }
    }
    // 是否应该自动跟随。用户上滑后置 false，滚回底部后恢复 true。
    var autoFollow by remember { mutableStateOf(true) }

    // 贴底状态变化 → 同步跟随开关。用户手指一往上滑，这里立刻关掉自动滚动。
    LaunchedEffect(listState) {
        snapshotFlow { listState.isAtBottom() }
            .distinctUntilChanged()
            .collect { bottom -> autoFollow = bottom }
    }

    // 新消息 / 流式增量到达时，若仍跟随就滚到底。
    //
    // 流式期间用 scrollToItem（瞬时）而不是 animateScrollToItem：增量每 50ms 就来一次，
    // 动画会被下一次调用打断，结果是列表抖个不停。瞬时滚动在视觉上反而更稳，
    // 因为每次只补最后几行的高度差，看不出跳变。
    // 非流式（用户刚发出一条消息）才用动画，那一次滚动值得被看见。
    LaunchedEffect(state.messages.size, state.messages.lastOrNull()?.content, state.streaming) {
        if (!autoFollow || state.messages.isEmpty()) return@LaunchedEffect
        val lastIndex = state.messages.lastIndex
        if (state.streaming) {
            listState.scrollToItem(lastIndex)
        } else {
            listState.animateScrollToItem(lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        ChatTopBar(
            title = state.title,
            onOpenDrawer = onOpenDrawer,
            onNewConversation = onNewConversation,
        )

        // 消息区：唯一滚动区域，weight(1f) 吃掉顶栏与输入栏之间的所有空间
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.isEmpty) {
                WelcomePlaceholder(modifier = Modifier.fillMaxSize())
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(items = state.messages, key = { it.id }) { message ->
                        ChatBubble(
                            message = message,
                            isStreaming = state.streaming && message.id == state.streamingMessageId,
                            onRegenerate = if (message.error != null) onRegenerate else null,
                        )
                    }
                    // 末尾留白，最后一条消息不至于紧贴输入栏
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }

            // 「回到底部」浮动按钮：只在用户上滑离开底部时出现。
            //
            // 为什么抽成独立组件：AnimatedVisibility 在 Compose 里有三个重载
            // （顶层版，以及 RowScope / ColumnScope 两个扩展版）。此处直接写在
            // 外层 Column 的作用域里，编译器会优先解析到 ColumnScope 那个重载，
            // 于是报 "cannot be called in this context with an implicit receiver"。
            // 抽到顶层函数后没有列表作用域可用，重载就不再歧义。
            BackToBottomButton(
                visible = !atBottom && !state.isEmpty,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 16.dp),
                onClick = {
                    autoFollow = true
                    scope.launch {
                        // lastIndex 在空列表时是 -1，coerceAtLeast(0) 兜底防崩
                        listState.animateScrollToItem(state.messages.lastIndex.coerceAtLeast(0))
                    }
                },
            )
        }

        // 输入栏：imePadding 保证键盘弹出时不被遮挡
        ChatInputBar(
            streaming = state.streaming,
            onSend = { text -> onSend(text) },
            onStop = onStop,
        )
    }
}

/** 顶栏：左侧汉堡打开抽屉，中间会话标题，右侧新建对话。 */
@Composable
private fun ChatTopBar(
    title: String,
    onOpenDrawer: () -> Unit,
    onNewConversation: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onOpenDrawer) {
            Icon(
                imageVector = Icons.Filled.Menu,
                contentDescription = "打开菜单",
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
        )
        IconButton(onClick = onNewConversation) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = "新建对话",
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

/**
 * 底部输入栏。
 *
 * 布局意图：圆角 24dp 输入框 + 右侧圆形按钮，整体一条胶囊。
 * 输入框最多长到 6 行（[heightIn]），再长就在框内滚动，避免输入栏吃掉半个屏幕。
 *
 * 关键交互：
 * - 流式中右侧按钮变成「停止」方块并转成错误色，点击中断生成；
 *   此时输入框仍可编辑，方便用户先把下一句打好。
 * - 回车即发送（ImeAction.Send）。
 * - 输入为空时发送按钮禁用，避免误触空请求。
 */
@Composable
private fun ChatInputBar(
    streaming: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    val canSend = text.isNotBlank() && !streaming

    fun submit() {
        if (canSend) {
            onSend(text.trim())
            text = ""
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp, max = 140.dp),
            placeholder = {
                Text(
                    text = if (streaming) "正在回复…" else "给 Awilern 发送消息",
                    color = MaterialTheme.colorScheme.outline,
                )
            },
            shape = RoundedCornerShape(24.dp),
            maxLines = 6,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            // 用 OutlinedTextFieldDefaults（不是 TextFieldDefaults）：本控件是描边样式，
            // 描边版本的默认内边距与指示线处理不同，混用会让光标位置偏一点。
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
                disabledBorderColor = Color.Transparent,
            ),
        )

        Spacer(Modifier.width(8.dp))

        // 发送 / 停止共用同一个位置，图标与动作随流式状态切换
        FilledIconButton(
            onClick = { if (streaming) onStop() else submit() },
            enabled = streaming || canSend,
            modifier = Modifier.size(48.dp),
            shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (streaming) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            if (streaming) {
                Icon(
                    imageVector = Icons.Filled.Stop,
                    contentDescription = "停止生成",
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Send,
                    contentDescription = "发送",
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * 空对话欢迎态。
 *
 * 布局意图：居中一句问候 + 一行引导，不用大 Logo 占地方；
 * 新用户第一眼就知道「这里可以直接说话」。
 */
@Composable
private fun WelcomePlaceholder(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "有什么可以帮你？",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "在下方输入框提问，支持流式回复与推理过程展示",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 判断列表是否已经贴在底部。
 *
 * 不能只看 `firstVisibleItemIndex == lastIndex`：一条超长消息本身就占满一屏，
 * 此时 index 已是最后一个，但用户其实还在读中间。这里判断「最后一项的底边是否落在视口内」，
 * 容差 [BOTTOM_TOLERANCE_PX] 给惯性滚动留一点余量。
 */
private fun LazyListState.isAtBottom(tolerancePx: Int = BOTTOM_TOLERANCE_PX): Boolean {
    val info = layoutInfo
    if (info.totalItemsCount == 0) return true
    val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return true
    if (lastVisible.index < info.totalItemsCount - 1) return false
    val bottomEdge = lastVisible.offset + lastVisible.size
    return bottomEdge <= info.viewportEndOffset + tolerancePx
}

/** 贴底判定容差（像素）。约等于半个气泡的高度，避免像素级抖动导致按钮闪烁。 */
private const val BOTTOM_TOLERANCE_PX = 120

/**
 * 「回到底部」浮动按钮。
 *
 * 抽成顶层 @Composable 而不是内联，原因见调用处的注释：
 * 顶层作用域里没有 Row/Column 的隐式接收者，
 * AnimatedVisibility 只会解析到不带作用域的那个重载，不会歧义。
 */
@Composable
private fun BackToBottomButton(
    visible: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + scaleIn(initialScale = 0.8f),
        exit = fadeOut() + scaleOut(targetScale = 0.8f),
        modifier = modifier,
    ) {
        SmallFloatingActionButton(
            onClick = onClick,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Icon(
                imageVector = Icons.Filled.ArrowDownward,
                contentDescription = "回到底部",
            )
        }
    }
}
