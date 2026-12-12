package com.awilern.chat.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import kotlin.math.sqrt

/**
 * 全屏水印层。
 *
 * 布局意图：铺满父容器，在整块画布上以 -30° 斜向平铺同一段文字，
 * 透明度 0.08——刚好能辨认、又不干扰正文阅读，防止截图被直接挪用。
 *
 * 关键交互（也是硬约束）：
 * - **绝不消费触摸事件**。这里只用 [drawWithCache] 画图，没有 `pointerInput`、
 *   没有 `clickable`、没有 `clickable` 的变体，也不加任何 background 的语义。
 *   DrawModifier 天生只影响绘制，不会进入命中测试，所以它下面的列表照常滚动、按钮照常点。
 * - `enabled = false` 时直接早退，连绘制节点都不进入（水印关掉后零开销）。
 * - 每行错开半个步长（row 奇偶偏移），斜向平铺才不会有明显的纵向接缝。
 *
 * 实现要点：文字测量放在 [drawWithCache] 的缓存块里，只在尺寸变化时算一次；
 * 旋转用 [rotate] 以画布中心为轴，因此不管屏幕多宽都能盖住四个角。
 */
@Composable
fun WatermarkOverlay(
    enabled: Boolean,
    text: String = "Awilern",
    modifier: Modifier = Modifier,
) {
    if (!enabled) return

    val measurer = rememberTextMeasurer()
    // 深色背景下用白色水印，浅色背景下用黑色，透明度统一 0.08。
    val isDark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val markColor: Color = if (isDark) Color.White.copy(alpha = ALPHA) else Color.Black.copy(alpha = ALPHA)

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val style = TextStyle(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = markColor,
                )
                val layout = measurer.measure(text = text, style = style)
                val stepX = layout.size.width + H_GAP_PX
                val stepY = layout.size.height + V_GAP_PX
                // 旋转后需要覆盖的对角线长度，保证转 -30° 也不留空角。
                // 用 sqrt 而不是 kotlin.math.hypot：后者只接受 Double，
                // 而 Compose 的 size 是 Float，硬转会引入不必要的精度往返。
                val reach = sqrt(size.width * size.width + size.height * size.height)

                onDrawBehind {
                    rotate(degrees = -30f) {
                        var y = -reach
                        var row = 0
                        while (y <= reach) {
                            // 奇数行左移半个步长，形成错位排布
                            var x = -reach + if (row % 2 == 0) 0f else stepX / 2f
                            while (x <= reach) {
                                drawText(layout, topLeft = Offset(x, y))
                                x += stepX
                            }
                            y += stepY
                            row++
                        }
                    }
                }
            },
    ) {
        // 故意留空：水印全部由上面的 drawWithCache 绘制。
        // 这里不能省掉 content 参数（Box 的 content 没有默认值），
        // 也不能放任何可点击子项——否则就破坏了「不消费触摸事件」的约束。
    }
}

/** 水印透明度，契约固定 0.08。 */
private const val ALPHA = 0.08f

/** 同一行两个水印之间的水平间距（像素），偏大一点让文字不挤在一起。 */
private const val H_GAP_PX = 120f

/** 行间距（像素）。 */
private const val V_GAP_PX = 150f

/**
 * 判断背景色是否偏暗。
 *
 * 用 ITU-R BT.601 的感知亮度加权（人眼对绿最敏感、蓝最不敏感），
 * 比简单取 RGB 平均值更符合实际观感。亮度低于 0.5 视为暗色背景。
 */
private fun Color.luminanceIsDark(): Boolean {
    val l = 0.299f * red + 0.587f * green + 0.114f * blue
    return l < 0.5f
}
