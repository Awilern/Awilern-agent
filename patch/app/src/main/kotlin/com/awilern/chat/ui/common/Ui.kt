package com.awilern.chat.ui.common

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.awilern.chat.Config

/**
 * 二级页统一外壳：返回箭头 + 居中标题 + 可选右侧操作 + Snackbar。
 *
 * 布局意图：聊天页以外的所有页面都是「进去、看完、返回」的浅层结构，
 * 用同一个外壳保证标题位置、返回手势、底部安全区完全一致，用户不用重新学习。
 *
 * 关键交互：Snackbar 挂在 Scaffold 上，页面里的复制、保存等操作都通过
 * [snackbarHostState] 提示，避免各页自己弹 Toast 导致样式不统一。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecondaryScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = actions,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { inner ->
        content(inner)
    }
}

/**
 * 分组卡片：把「一段说明 + 若干行设置」圈在一起。
 *
 * 布局意图：设置页条目多，用卡片分组比一条条分割线更易扫读；
 * 圆角 16dp、无描边、用 surfaceVariant 做底，在浅色和暗色下都能和背景拉开层次。
 */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable () -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
            )
        }
        Card(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(vertical = 4.dp)) { content() }
        }
    }
}

/**
 * 单行设置项：左图标 + 标题/副标题，右侧可放任意控件（开关、箭头、值）。
 *
 * 关键交互：[onClick] 非空时整行可点，并让 [trailing] 里的箭头跟着高亮；
 * 这是「点一行就进下一层」和「点一行就切换」两种模式的统一入口。
 */
@Composable
fun SettingRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

/** 带开关的整行设置项，点击整行等价于切换开关（触控目标更大）。 */
@Composable
fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
) {
    SettingRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        modifier = modifier,
        onClick = { onCheckedChange(!checked) },
        trailing = {
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        },
    )
}

/** 卡片内部分隔线，左右留白与文字对齐。 */
@Composable
fun RowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/** 空态提示：图标 + 一行主文案 + 可选副文案，居中。 */
@Composable
fun EmptyHint(
    text: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.height(12.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

/**
 * 界面层的配置读取入口。
 *
 * 设计意图：**不在 UI 层重复实现一遍资源读取**。
 * 契约第 12 节规定 `Config` 是全项目唯一的配置读取点，它已经把
 * 「buildConfigField 优先、资源文件兜底、都空给默认值」这套逻辑做完了；
 * UI 再自己写一份 `getIdentifier` 就会出现两套真相，改配置时必然漏改一处。
 *
 * 这里只做两件 `Config` 不做的事：
 * - 收款码资源**名** → 资源 **id**（`Config` 只给名字，按契约由 UI 解析）；
 * - 给打赏文案这类可空字段补一个界面兜底文案，避免整块区域空白。
 */
object UiConfig {

    /** QQ 群号；未配置时返回空串，界面会显示「未配置」而不是假群号。 */
    fun qqGroup(): String = Config.qqGroupNumber

    /** Telegram 群链接；未配置时返回空串。 */
    fun tgUrl(): String = Config.tgGroupUrl

    /** 打赏页标题 */
    fun donateTitle(): String = Config.donateTitle.ifBlank { "支持开发" }

    /** 打赏页说明文案 */
    fun donateDescription(): String =
        Config.donateDescription.ifBlank { "如果这个 App 对你有帮助，欢迎扫码支持。" }

    /**
     * 把收款码的资源名解析成资源 id。
     *
     * 返回 0 表示资源不存在，调用方据此显示占位框——
     * 这比抛异常或显示一张破图对用户友好得多。
     */
    fun donateQrResId(context: Context): Int = runCatching {
        context.resources.getIdentifier(
            Config.donateQrResName,
            "drawable",
            context.packageName,
        )
    }.getOrDefault(0)
}
