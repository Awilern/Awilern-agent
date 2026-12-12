package com.awilern.chat.ui.community

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.awilern.chat.ui.common.SecondaryScaffold
import com.awilern.chat.ui.common.UiConfig
import kotlinx.coroutines.launch

/**
 * 社群页。
 *
 * 布局意图：两张卡片，一张 QQ 群、一张 TG 群。每张都是「名称 → 可读的号/链接 →
 * 复制按钮 + 打开按钮」，信息与操作放在同一张卡里，用户不用来回找。
 *
 * 关键交互：
 * - QQ 群号只有数字，很多机型不能直接点开 QQ 群链接，所以主打「复制」：
 *   点复制后写剪贴板并用 Snackbar 提示「已复制群号」。
 * - TG 链接额外给「打开」按钮，走系统 Intent 交给 Telegram；没装 Telegram 时
 *   系统会自动回落到浏览器，不会崩。
 * - 复制成功用 Snackbar 而不是 Toast：Snackbar 跟随页面生命周期，
 *   快速返回上一页时不会有一个 Toast 飘在别的页面上。
 */
@Composable
fun CommunityScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val qq = remember { UiConfig.qqGroup() }
    val tg = remember { UiConfig.tgUrl() }

    /** 复制并提示。内容为空时提示「未配置」，避免复制一片空白。 */
    fun copy(text: String, label: String) {
        if (text.isBlank()) {
            scope.launch { snackbar.showSnackbar("$label 尚未配置") }
            return
        }
        clipboard.setText(AnnotatedString(text))
        scope.launch { snackbar.showSnackbar("已复制$label") }
    }

    /** 用系统 Intent 打开链接；失败时提示而不是静默。 */
    fun openUrl(url: String) {
        if (url.isBlank()) {
            scope.launch { snackbar.showSnackbar("链接尚未配置") }
            return
        }
        val ok = runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.isSuccess
        if (!ok) {
            scope.launch { snackbar.showSnackbar("没有找到可打开该链接的应用") }
        }
    }

    SecondaryScaffold(
        title = "社群",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbar,
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "遇到问题、想提建议，或者只是想找人聊聊，都可以来这两个地方。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // ── QQ 群 ──
            CommunityCard(
                title = "QQ 群",
                icon = Icons.Filled.Groups,
                value = qq,
                valueLabel = "群号",
                hint = "在 QQ 里搜索群号加入",
                primaryLabel = "复制群号",
                onPrimary = { copy(qq, "群号") },
            )

            // ── Telegram ──
            CommunityCard(
                title = "Telegram 群",
                icon = Icons.Filled.Groups,
                value = tg,
                valueLabel = "链接",
                hint = "点击可直接在 Telegram 中打开",
                primaryLabel = "复制链接",
                onPrimary = { copy(tg, "链接") },
                secondaryLabel = "打开",
                onSecondary = { openUrl(tg) },
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = "群号与链接可在 res/values/app_config.xml 中修改。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

/**
 * 社群信息卡。
 *
 * 布局意图：标题行（图标 + 名称）→ 值展示区（等宽字体，长链接可换行）→ 按钮行。
 * 值用等宽字体，一串数字或 URL 更容易逐位核对，也不容易看错形近字符。
 */
@Composable
private fun CommunityCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    value: String,
    valueLabel: String,
    hint: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(text = title, style = MaterialTheme.typography.titleSmall)
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value.ifBlank { "未配置" },
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )

            Spacer(Modifier.height(4.dp))
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )

            Spacer(Modifier.height(12.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onPrimary) {
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(primaryLabel)
                }
                if (secondaryLabel != null && onSecondary != null) {
                    OutlinedButton(onClick = onSecondary) {
                        Icon(
                            imageVector = Icons.Filled.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(secondaryLabel)
                    }
                }
            }
        }
    }
}
