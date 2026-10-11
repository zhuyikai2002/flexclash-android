package com.flexclash.android.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.CoreState
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.core.LogLine
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.components.GlassControlDeck
import com.flexclash.android.ui.components.ScreenHeader
import com.flexclash.android.ui.components.VpnButton
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.model.formatRate
import dev.chrisbanes.haze.HazeState

/**
 * 首页（V1.4 液态玻璃版）。
 *
 * 相对 V1.1 的变化：
 * - 全面改用 [GlassSurface]，所有卡片都是真实背景模糊；
 * - 去掉 `Scaffold` 的截断式布局，改为沉浸式滚动 + 悬浮底栏覆盖；
 * - 保留一体化启停按钮、运行时长与实时速率区。
 */
@Composable
fun HomeScreen(
    hazeState: HazeState,
    state: CoreState,
    traffic: TrafficSnapshot?,
    activeConnections: Int,
    uptime: String,
    onToggleCore: () -> Unit,
    onToggleVpn: () -> Unit,
    onOpenLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val busy = state.status == CoreStatus.STARTING || state.status == CoreStatus.STOPPING
    val running = state.status == CoreStatus.RUNNING

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = GlassBar.topInset + 12.dp)
                // ★ 底部留白，保证末项能滚到悬浮玻璃栏上方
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
                        .background(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.24f),
                            RoundedCornerShape(15.dp),
                        ),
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

            // 运行状态卡
            GlassSurface(
                hazeState = hazeState,
                spec = GlassSpec(tintAlpha = 0.13f, blurRadius = 30.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(running)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (running) "运行中" else "已停止",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Spacer(Modifier.weight(1f))
                        if (running) {
                            Text(
                                text = uptime,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    MetaRow("运行详情", state.detail)
                    if (running) {
                        MetaRow("活跃连接", "$activeConnections 条")
                    }
                }
            }

            GlassControlDeck(
                hazeState = hazeState,
                running = running,
                busy = busy,
                onToggleCore = onToggleCore,
                modifier = Modifier.fillMaxWidth(),
            )

            VpnButton(
                active = state.vpn,
                busy = busy,
                onClick = onToggleVpn,
                modifier = Modifier.fillMaxWidth(),
            )

            // 实时速率
            GlassSurface(
                hazeState = hazeState,
                spec = GlassSpec(tintAlpha = 0.11f, blurRadius = 28.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("实时速率", style = MaterialTheme.typography.titleMedium)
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
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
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
    }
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

@Composable
private fun StatusDot(running: Boolean) {
    Box(
        Modifier
            .size(12.dp)
            .background(
                if (running) Color(0xFF2E7D32) else Color(0xFF9E9E9E),
                CircleShape,
            ),
    )
}

@Composable
private fun MetaRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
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
                Modifier.size(28.dp).background(accent.copy(alpha = 0.14f), CircleShape),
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
