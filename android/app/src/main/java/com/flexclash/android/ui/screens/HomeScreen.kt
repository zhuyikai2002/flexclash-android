package com.flexclash.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.CoreState
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.core.LogLine
import com.flexclash.android.core.MemoryUsage
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.components.TrafficCard
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.components.ScreenHeader
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import dev.chrisbanes.haze.HazeState

/**
 * 首页（V2.0 One-Tap 版）。
 *
 * - 双按钮合并为**单一主控开关**（ADR-022）：用户不再需要理解
 *   「内核 / VPN」的区别，也不必按正确顺序点两次；
 * - 移除恒为 `0 B/s` 的速率面板 —— 那是产品级的失信（ADR-012），
 *   改为两块**真实数据**微卡：活跃连接数与内核内存。
 */
@Composable
fun HomeScreen(
    hazeState: HazeState,
    state: CoreState,
    activeConnections: Int,
    memory: MemoryUsage,
    // ── 实时网速（ADR-033）──
    traffic: TrafficSnapshot?,
    trafficHistory: List<Long>,
    uptime: String,
    onToggleConnection: () -> Unit,
    onOpenLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val busy = state.status == CoreStatus.STARTING || state.status == CoreStatus.STOPPING
    val connected = state.status == CoreStatus.RUNNING && state.vpn
    val running = state.status == CoreStatus.RUNNING

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = GlassBar.topInset + 12.dp)
            // ★ 底部留白，保证末项能滚到悬浮玻璃栏上方（ADR-016 布局契约）
            .padding(bottom = GlassBar.contentBottomPadding),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 标题 + 日志入口
        Row(verticalAlignment = Alignment.CenterVertically) {
            ScreenHeader(
                hazeState = hazeState,
                title = "FlexClash",
                subtitle = state.version,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.24f)),
                contentAlignment = Alignment.Center,
            ) {
                IconButton(onClick = onOpenLogs) {
                    Icon(
                        Icons.Outlined.Description,
                        contentDescription = "打开内核日志",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ★ One-Tap 主控开关
        OneTapDeck(
            hazeState = hazeState,
            connected = connected,
            running = running,
            busy = busy,
            uptime = uptime,
            detail = state.detail,
            onClick = onToggleConnection,
        )

        // 真实数据看板：活跃连接数 + 内核内存
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard(
                hazeState = hazeState,
                icon = { Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(15.dp)) },
                label = "活跃连接",
                value = "$activeConnections",
                unit = "条",
                accent = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            MetricCard(
                hazeState = hazeState,
                icon = { Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(15.dp)) },
                label = "内核内存",
                value = formatBytes(memory.inuseBytes),
                unit = null,
                accent = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.weight(1f),
            )
        }

        // ── 实时网速大盘（ADR-033）──
        // 放在指标卡之下而非并排：网速需要展示 Sparkline 的横向空间，
        // 挤进半行宽会让波形退化成锯齿。
        Spacer(Modifier.height(12.dp))

        TrafficCard(
            snapshot = traffic,
            history = trafficHistory,
        )
    }
}

/**
 * One-Tap 主控开关。
 *
 * 连接时带**呼吸动画**（无限循环的缩放 + 光晕），传达"正在工作"的持续状态；
 * 断开时静态。这比两个语义模糊的按钮更符合用户直觉。
 */
@Composable
private fun OneTapDeck(
    hazeState: HazeState,
    connected: Boolean,
    running: Boolean,
    busy: Boolean,
    uptime: String,
    detail: String,
    onClick: () -> Unit,
) {
    // 呼吸动画：仅在已连接时运行
    val breathe = rememberInfiniteTransition(label = "breathe")
    val pulse by breathe.animateFloat(
        initialValue = 1f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )
    val glow by breathe.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "glow",
    )

    val accent = when {
        busy -> MaterialTheme.colorScheme.onSurfaceVariant
        connected -> MaterialTheme.colorScheme.primary
        running -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = when {
        busy -> "连接中…"
        connected -> "已连接"
        running -> "内核运行中"
        else -> "一键连接"
    }

    GlassSurface(
        hazeState = hazeState,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(26.dp))
            .clickable(enabled = !busy, onClick = onClick),
        spec = GlassSpec(tintOverride = accent.copy(alpha = 0.14f), blurRadius = 30.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 26.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 发光圆盘 + 电源图标
            Box(contentAlignment = Alignment.Center) {
                if (connected) {
                    Box(
                        Modifier
                            .size(78.dp)
                            .graphicsLayer {
                                val s = if (busy) 1f else pulse
                                scaleX = s
                                scaleY = s
                                alpha = glow
                            }
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.30f)),
                    )
                }
                Box(
                    Modifier
                        .size(64.dp)
                        .scale(if (connected && !busy) pulse else 1f)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = if (connected) 0.22f else 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            strokeWidth = 2.5.dp,
                            color = accent,
                        )
                    } else {
                        Icon(
                            Icons.Filled.PowerSettingsNew,
                            contentDescription = label,
                            tint = accent,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Text(
                label,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = when {
                    connected && uptime.isNotBlank() -> "$uptime · $detail"
                    else -> detail.ifBlank { "点按连接全部流量" }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}

/** 真实数据微卡（连接数 / 内存）。 */
@Composable
private fun MetricCard(
    hazeState: HazeState,
    icon: @Composable () -> Unit,
    label: String,
    value: String,
    unit: String?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    GlassSurface(
        hazeState = hazeState,
        spec = GlassSpec(cornerRadius = 20.dp, blurRadius = 26.dp),
        modifier = modifier,
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) { icon() }
                Spacer(Modifier.width(7.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (unit != null) {
                    Spacer(Modifier.width(3.dp))
                    Text(
                        unit,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
            }
        }
    }
}

/** 字节格式化（内核内存用，非速率）。 */
private fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "--"
    bytes < 1024 * 1024 -> "${(bytes / 1024.0).let { String.format(java.util.Locale.US, "%.0f", it) }} KB"
    else -> String.format(java.util.Locale.US, "%.1f", bytes / 1024.0 / 1024) + " MB"
}

/** 内核日志二级页（不占主导航）。 */
@androidx.compose.material3.ExperimentalMaterial3Api
@Composable
fun LogsScreen(
    hazeState: HazeState,
    logs: List<LogLine>,
    onClear: () -> Unit,
    onForceGC: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    androidx.compose.material3.Scaffold(
        modifier = modifier,
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = { Text("内核日志（${logs.size}）") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = onForceGC) {
                        Text("GC", style = MaterialTheme.typography.labelSmall)
                    }
                    IconButton(onClick = onClear) {
                        Text("清空", style = MaterialTheme.typography.labelSmall)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            logs.asReversed().forEach { line ->
                Text(
                    text = "[${line.level}] ${line.message}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                )
            }
        }
    }
}