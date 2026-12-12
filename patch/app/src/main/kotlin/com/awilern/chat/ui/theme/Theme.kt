package com.awilern.chat.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 配色对标手机版 ChatGPT：近白底、墨黑字、一抹青绿强调色。
 *
 * 设计意图：
 * - 不启用 Material You 动态取色。聊天界面里「用户气泡 / 助手气泡」的明暗对比是核心信息层级，
 *   跟随壁纸取色会让它变得不可控，所以固定一套中性灰阶。
 * - 只定义界面真正用到的槽位，没定义的回落到 Material3 默认值，避免出现未配色的死角。
 */
private val LightColors = lightColorScheme(
    primary = Color(0xFF10A37F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6F3EA),
    onPrimaryContainer = Color(0xFF00382A),
    secondary = Color(0xFF5E5E5E),
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF1F1F1F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1F1F1F),
    surfaceVariant = Color(0xFFF4F4F4),
    onSurfaceVariant = Color(0xFF6B6B6B),
    outline = Color(0xFFD9D9D9),
    outlineVariant = Color(0xFFEDEDED),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE9E7),
    onErrorContainer = Color(0xFF7A1A15),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF19C39C),
    onPrimary = Color(0xFF00281D),
    primaryContainer = Color(0xFF0B4A3A),
    onPrimaryContainer = Color(0xFFB6F2E0),
    secondary = Color(0xFFBDBDBD),
    onSecondary = Color(0xFF1F1F1F),
    background = Color(0xFF212121),
    onBackground = Color(0xFFECECEC),
    surface = Color(0xFF212121),
    onSurface = Color(0xFFECECEC),
    surfaceVariant = Color(0xFF2F2F2F),
    onSurfaceVariant = Color(0xFFB0B0B0),
    outline = Color(0xFF4A4A4A),
    outlineVariant = Color(0xFF353535),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF4A1F1C),
    onErrorContainer = Color(0xFFF9DEDC),
)

/** 主题包装。所有页面都必须包在里面，否则 MaterialTheme 取到的是默认紫色。 */
@Composable
fun AwilernTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography(),
        content = content,
    )
}
