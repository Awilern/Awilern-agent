package com.awilern.chat.ui.donate

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.awilern.chat.ui.common.SecondaryScaffold
import com.awilern.chat.ui.common.UiConfig

/**
 * 打赏页。
 *
 * 布局意图：标题 → 一段说明文字 → 收款码卡片。收款码居中、白底、带圆角，
 * 下面一行「点击可放大」的提示。
 *
 * 关键交互：
 * - 点收款码打开**全屏 Dialog**：扫码时手机要离远一点，缩略图经常扫不出来。
 *   全屏 Dialog 用 `usePlatformDefaultWidth = false` 才能真正铺满。
 * - 大图点击任意位置关闭，右上角另有明显的关闭按钮（不只依赖点空白，避免误触迷茫）。
 * - 收款码资源缺失（用户没放图）时显示一个虚线占位框而不是崩溃。
 */
@Composable
fun DonateScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val title = remember { UiConfig.donateTitle() }
    val description = remember { UiConfig.donateDescription() }
    val qrResId = remember { UiConfig.donateQrResId(context) }

    var zoomed by remember { mutableStateOf(false) }

    SecondaryScaffold(
        title = title,
        onBack = onBack,
        modifier = modifier,
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Filled.FavoriteBorder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
            )

            Spacer(Modifier.height(16.dp))

            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(24.dp))

            // ── 收款码卡片 ──
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    // 二维码必须白底才扫得出来，暗色主题下也强制白色
                    containerColor = Color.White,
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(240.dp)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = qrResId != 0) { zoomed = true },
                    contentAlignment = Alignment.Center,
                ) {
                    if (qrResId != 0) {
                        // BoxScope 里的 Image 铺满整块；「收款码」字样叠在底部。
                        Image(
                            painter = painterResource(id = qrResId),
                            contentDescription = "收款码，点击放大",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                        // VectorDrawable 不支持 <text>，字样只能由 Compose 画在图上层；
                        // donate_qr.xml 已在同一位置留了一条浅色底带，两者叠起来才是完整效果。
                        Text(
                            text = "收款码",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color(0xFF2B2B2B),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 18.dp),
                        )
                    } else {
                        // 资源缺失的兜底：一块浅灰占位，提示用户去放图
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFFF0F0F0)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "未配置收款码\n请把图片放进 res/drawable/donate_qr.xml",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF808080),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            if (qrResId != 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.ZoomIn,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "点击可放大",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }

            Spacer(Modifier.height(28.dp))

            Text(
                text = "本 App 完全免费、无广告，所有数据只保存在你的手机本地。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                textAlign = TextAlign.Center,
            )
        }
    }

    // ── 全屏放大 ──
    if (zoomed && qrResId != 0) {
        Dialog(
            onDismissRequest = { zoomed = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable { zoomed = false },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(id = qrResId),
                    contentDescription = "收款码大图",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .background(Color.White, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                )

                IconButton(
                    onClick = { zoomed = false },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(16.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "关闭",
                        tint = Color.White,
                    )
                }
            }
        }
    }
}
