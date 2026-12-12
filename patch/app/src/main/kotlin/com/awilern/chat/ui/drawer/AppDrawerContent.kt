package com.awilern.chat.ui.drawer

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.awilern.chat.Config
import com.awilern.chat.auth.DshAuthState
import com.awilern.chat.data.chat.Conversation

/**
 * 侧边抽屉（宽 300dp）。
 *
 * 布局意图（自上而下三段，中部独占剩余空间）：
 * 1. **顶部账号卡**：点头像/名字进账号页，一眼看出登录状态；
 * 2. **中部对话列表**：可滚，当前会话高亮，长按弹菜单删除（含二次确认）；
 * 3. **底部分组入口**：提示词、设置、社群、打赏，固定在底部不随列表滚动。
 *
 * 关键交互：
 * - 删除会话用**长按 + 确认弹窗**，而不是左滑直接删。抽屉条目很窄，误触代价是丢掉整段对话；
 *   长按加确认是更稳的组合，也避免和外层抽屉的横向手势冲突。
 * - 点某个会话先关抽屉再切会话（由调用方负责），否则抽屉会盖住正在加载的界面。
 * - 当前会话条目仍可点（重复点等于重载），但用底色高亮表明「你就在这里」。
 *
 * 实现说明：这里所有行都是**手写 Row**，没有用 `NavigationDrawerItem`。
 * 原因是本页需要「单击进入 + 长按菜单」两种手势共存，而 `NavigationDrawerItem`
 * 自带的 onClick 会和 `combinedClickable` 重复触发；手写行还能精确控制
 * 选中底色与内边距，视觉上更贴近 ChatGPT 的抽屉。
 */
@Composable
fun AppDrawerContent(
    conversations: List<Conversation>,
    currentConversationId: String?,
    authState: DshAuthState,
    onSelectConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onNewConversation: () -> Unit,
    onOpenPrompts: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenCommunity: () -> Unit,
    onOpenDonate: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 待删除的会话：非空时弹确认框
    var pendingDelete by remember { mutableStateOf<Conversation?>(null) }

    ModalDrawerSheet(
        modifier = modifier.width(300.dp),
        drawerContainerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(vertical = 8.dp)) {

            // ── 顶部账号卡 ──
            //
            // ⚠️ 当前【隐藏】。原因：DSH 至今没有公开的 OAuth 授权端点
            //    （deepseek.com/harness 只有下载入口，api.deepseek.com 只认 API Key），
            //    所以 app_config.xml 里的 dsh_authorize_url 还是占位地址，
            //    点进去会打开一个不存在的页面，用户只会以为「登录坏了」。
            //
            //    登录代码本身是完整的（auth/ 目录，含 PKCE、state 校验、加密持久化），
            //    一行都没删。等有了真实端点，把下面的开关改成 true 即可启用，
            //    不需要改任何其他逻辑。
            if (Config.dshLoginEnabled) {
                AccountCard(authState = authState, onClick = onOpenAccount)
            }

            Spacer(Modifier.height(8.dp))

            // ── 新建对话：唯一一个强调色按钮，视觉焦点 ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .clickable(onClick = onNewConversation)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.EditNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "新建对话",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(4.dp))

            // ── 中部：对话列表（weight(1f) 占满剩余空间，可滚）──
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (conversations.isEmpty()) {
                    item {
                        Text(
                            text = "还没有对话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        )
                    }
                }

                items(items = conversations, key = { it.id }) { conversation ->
                    ConversationRow(
                        conversation = conversation,
                        selected = conversation.id == currentConversationId,
                        onClick = { onSelectConversation(conversation.id) },
                        onRequestDelete = { pendingDelete = conversation },
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // ── 底部：功能入口，固定不滚 ──
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                DrawerEntry("提示词", Icons.Filled.ChatBubbleOutline, onOpenPrompts)
                DrawerEntry("设置", Icons.Filled.Settings, onOpenSettings)
                DrawerEntry("社群", Icons.Filled.Groups, onOpenCommunity)
                DrawerEntry("打赏", Icons.Filled.FavoriteBorder, onOpenDonate)
            }
        }
    }

    // 删除确认：不可撤销操作，必须二次确认
    val target = pendingDelete
    if (target != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除对话") },
            text = { Text("「${target.title}」及其全部消息将被永久删除，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteConversation(target.id)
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
 * 顶部账号卡。
 *
 * 布局意图：圆形首字母头像 + 名字 + 一行状态，整块可点进账号页。
 * 未登录时头像里放人形图标、文案「未登录」，避免空白头像看起来像加载失败。
 */
@Composable
private fun AccountCard(authState: DshAuthState, onClick: () -> Unit) {
    val name: String
    val subtitle: String
    val initial: String?

    when (authState) {
        is DshAuthState.LoggedIn -> {
            name = authState.account.displayName
            initial = authState.account.initial
            // 过期时间由账号页展示细节，抽屉里只给一句状态，避免拥挤
            subtitle = if (authState.expiresAt != null) "登录状态正常" else "已登录 DSH"
        }
        is DshAuthState.LoggingIn -> {
            name = "正在登录…"
            initial = null
            subtitle = "请稍候"
        }
        is DshAuthState.Error -> {
            name = "登录失败"
            initial = null
            subtitle = authState.message
        }
        DshAuthState.LoggedOut -> {
            name = "未登录"
            initial = null
            subtitle = "点击登录 DSH"
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            if (initial != null) {
                Text(
                    text = initial,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.AccountCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        Spacer(Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 对话列表行。
 *
 * 关键交互：单击进入；长按弹出菜单（只有「删除」一项）。
 * 长按用 `combinedClickable`，单击与长按互不干扰，也不会和 LazyColumn 的滚动手势打架。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    conversation: Conversation,
    selected: Boolean,
    onClick: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(
                    if (selected) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent
                )
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuOpen = true },
                )
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = conversation.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(1f),
            )
        }

        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text("删除对话") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = {
                    menuOpen = false
                    onRequestDelete()
                },
            )
        }
    }
}

/** 抽屉底部的一个入口行：图标 + 文字。点击后由外部负责关抽屉并导航。 */
@Composable
private fun DrawerEntry(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
