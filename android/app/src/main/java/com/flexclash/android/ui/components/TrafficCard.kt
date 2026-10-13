package com.flexclash.android.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.model.formatRate

/** Sparkline 保留的历史采样点数量。 */
private const val SPARK_POINTS = 48

/**
 * 实时网速卡片（ADR-033）。
 *
 * 数据来自 mihomo `/traffic` WebSocket（每秒一帧），
 * 由调用方传入 [rate] 与历史 [history]（**已按时间正序**）。
 *
 * ## 为什么自己维护 history 而不让组件收流
 *
 * 本组件是**纯展示**的：订阅与生命周期由调用方（Composable 的
 * `DisposableEffect`）管理。这样组件可独立预览，
 * 且订阅句柄的关闭责任始终在唯一一个地方（ADR-033 生命周期纪律）。
 */
@Composable
fun TrafficCard(
    snapshot: TrafficSnapshot?,
    history: List<Long>,
    modifier: Modifier = Modifier,
) {
    // 内核未运行/未推送时为空态：显示 0 而不是崩溃或占位符
    val up = snapshot?.upBytesPerSecond ?: 0L
    val down = snapshot?.downBytesPerSecond ?: 0L
    val downColor = MaterialTheme.colorScheme.primary
    val upColor = MaterialTheme.colorScheme.tertiary

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f))
            .padding(14.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "实时网速",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "↓ 合计 ${formatRate(up + down)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            RateColumn(
                label = "下载",
                icon = { tint ->
                    Icon(
                        Icons.Filled.ArrowDownward,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(13.dp),
                    )
                },
                value = down,
                color = downColor,
            )
            RateColumn(
                label = "上传",
                icon = { tint ->
                    Icon(
                        Icons.Filled.ArrowUpward,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(13.dp),
                    )
                },
                value = up,
                color = upColor,
            )
        }

        Spacer(Modifier.height(12.dp))

        Sparkline(
            history = history,
            color = downColor,
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp),
        )

        Spacer(Modifier.height(5.dp))

        Text(
            "↓ 下行 · 最近 ${history.size}/$SPARK_POINTS 秒",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        )
    }
}

@Composable
private fun RateColumn(
    label: String,
    icon: @Composable (Color) -> Unit,
    value: Long,
    color: Color,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            icon(color)
            Spacer(Modifier.width(4.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            formatRate(value),
            style = MaterialTheme.typography.titleMedium.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
            ),
            color = color,
        )
    }
}

/**
 * Canvas 波形图（Sparkline）。
 *
 * ## 两个实现要点
 *
 * **① 平滑**：直接用 `List<Long>` 画折线会因每秒一个跳变而锯齿抖动。
 * 这里对「归一化后的高度」做线性插值，得到 [smoothed]，视觉上连续。
 *
 * **② 纵轴自适应**：不能用固定上限（如 1MB/s），否则小流量时曲线会贴在底部
 * 看起来像"没流量"。取窗口内最大值并留 10% 余量，让波形始终占据有效高度。
 * 全 0 时退化为一条中线，避免除零。
 */
@Composable
private fun Sparkline(
    history: List<Long>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    // 每来一帧就重算目标动画比例，配合 tween 得到平滑过渡
    val progress by animateFloatAsState(
        targetValue = history.size.toFloat().coerceAtMost(SPARK_POINTS.toFloat()),
        animationSpec = tween(durationMillis = 220),
        label = "spark",
    )

    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)

    Canvas(modifier) {
        if (history.size < 2) {
            // 数据不足：画一条基线，避免空白让人以为坏了
            drawLine(
                color = gridColor,
                start = Offset(0f, size.height / 2),
                end = Offset(size.width, size.height / 2),
                strokeWidth = 1f,
            )
            return@Canvas
        }

        val peak = (history.maxOrNull() ?: 0L).coerceAtLeast(1L).toFloat()
        val usable = peak * 1.1f // 10% 余量，让峰值不贴顶
        val stepX = size.width / (SPARK_POINTS - 1).toFloat().coerceAtLeast(1f)

        // 归一化 → 插值平滑
        val normalized = history.map { (it.toFloat() / usable).coerceIn(0f, 1f) }
        // 每个区间插入一个中点 → 视觉上连续的折线（避免每秒一个跳变的锯齿）
        val smoothed: List<Float> = buildList(normalized.size * 2) {
            normalized.forEachIndexed { i, v ->
                if (i > 0) {
                    add((normalized[i - 1] + v) / 2f)
                }
                add(v)
            }
        }
        // 用 progress 只取前若干点，形成「向右生长」的实时感
        val visible = (smoothed.size * progress).toInt().coerceIn(0, smoothed.size)
        val shown = smoothed.take(visible)

        if (shown.size >= 2) {
            // 渐变填充
            val path = Path()
            val fill = Path()
            fill.moveTo(0f, size.height)
            shown.forEachIndexed { i, v ->
                val x = i * stepX
                val y = size.height - v * size.height
                if (i == 0) {
                    path.moveTo(x, y)
                    fill.lineTo(x, y)
                } else {
                    path.lineTo(x, y)
                    fill.lineTo(x, y)
                }
            }
            fill.lineTo((shown.size - 1) * stepX, size.height)
            fill.close()

            drawPath(
                path = fill,
                brush = Brush.verticalGradient(
                    colors = listOf(color.copy(alpha = 0.28f), Color.Transparent),
                ),
            )
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        // 末端光点
        shown.lastOrNull()?.let { v ->
            drawCircle(
                color = color,
                radius = 2.4.dp.toPx(),
                center = Offset(
                    x = (shown.size - 1) * stepX,
                    y = size.height - v * size.height,
                ),
            )
        }
    }
}
