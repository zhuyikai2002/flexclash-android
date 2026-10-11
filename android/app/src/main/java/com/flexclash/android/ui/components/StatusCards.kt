package com.flexclash.android.ui.components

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.model.formatRate

/**
 * 内核运行状态卡（蓝图 §7.4 Home）。
 *
 * 展示：运行状态 + 内核版本 + 入站模式 + 运行时长，
 * 右上角提供进入日志二级页的入口。
 */
@Composable
fun StatusCard(
    hazeState: dev.chrisbanes.haze.HazeState,
    running: Boolean,
    version: String,
    detail: String,
    modifier: Modifier = Modifier,
    onOpenLogs: () -> Unit = {},
) {
    // ★ 用玻璃表面而非 MD3 Card：Card 自带不透明 containerColor，
    // 会把身后的模糊彻底挡住 —— 首页此前"有颜色但没玻璃感"的直接原因。
    GlassSurface(
        hazeState = hazeState,
        modifier = modifier.fillMaxWidth(),
        spec = GlassSpec(tintAlpha = 0.20f, blurRadius = 28.dp),
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(running)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = if (running) "运行中" else "已停止",
                    style = MaterialTheme.typography.titleLarge,
                    color = if (running) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

            MetaRow("内核版本", version)
            MetaRow("运行详情", detail)
        }
    }
}

@Composable
private fun StatusDot(running: Boolean) {
    val color = if (running) Color(0xFF2E7D32) else Color(0xFF9E9E9E)
    Box(
        Modifier
            .size(12.dp)
            .background(color, CircleShape),
    )
}

@Composable
private fun MetaRow(label: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.fillMaxWidth(0.68f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

/**
 * 实时上下行速率卡（V1.1 预留区域）。
 *
 * [traffic] 为 null 时显示占位符 —— 数据源将在 V1.2 由内核流量计数接入，
 * 届时本组件无需改动。
 */
@Composable
fun TrafficCard(
    hazeState: dev.chrisbanes.haze.HazeState,
    traffic: TrafficSnapshot?,
    activeConnections: Int,
    modifier: Modifier = Modifier,
) {
    GlassSurface(
        hazeState = hazeState,
        modifier = modifier.fillMaxWidth(),
        spec = GlassSpec(tintAlpha = 0.18f, blurRadius = 26.dp),
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("实时速率", style = MaterialTheme.typography.titleMedium)
                // 活跃连接数：来自 /connections 的连接数组长度（ADR-014）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.Link,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "$activeConnections 条活跃",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                RateColumn(
                    icon = { Icon(Icons.Filled.ArrowUpward, contentDescription = "上行") },
                    label = "上行",
                    value = traffic?.let { formatRate(it.upBytesPerSecond) },
                    accent = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.weight(1f),
                )
                RateColumn(
                    icon = { Icon(Icons.Filled.ArrowDownward, contentDescription = "下行") },
                    label = "下行",
                    value = traffic?.let { formatRate(it.downBytesPerSecond) },
                    accent = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun RateColumn(
    icon: @Composable () -> Unit,
    label: String,
    value: String?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(28.dp)
                    .background(accent.copy(alpha = 0.14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) { icon() }
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = value ?: "--",
            style = MaterialTheme.typography.titleMedium,
            color = if (value == null) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
    }
}