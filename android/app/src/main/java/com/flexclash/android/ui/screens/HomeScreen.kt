package com.flexclash.android.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.CoreState
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.ui.components.HomeColumn
import com.flexclash.android.ui.components.PowerButton
import com.flexclash.android.ui.components.SectionLabel
import com.flexclash.android.ui.components.StatusCard
import com.flexclash.android.ui.components.TrafficCard
import com.flexclash.android.ui.components.VpnButton
import com.flexclash.android.ui.model.TrafficSnapshot

/**
 * 首页（V1.1 重绘）。
 *
 * 相比 V1.0 的变化：
 *  - 状态卡升级为 MD3 Card，按运行状态切换容器色；
 *  - 原来的两个独立大按钮合并为单一 [PowerButton]，配色随状态平滑过渡；
 *  - VPN 接管降级为次级操作，视觉上与主操作分级；
 *  - 新增 [TrafficCard] 实时速率区（V1.2 接数据源）；
 *  - 运行时长由上层按秒轮询传入。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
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

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("FlexClash") },
                actions = {
                    IconButton(onClick = onOpenLogs) {
                        Icon(
                            Icons.Outlined.Description,
                            contentDescription = "打开内核日志",
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            HomeColumn {
                StatusCard(
                    running = running,
                    version = state.version,
                    detail = state.detail,
                    onOpenLogs = onOpenLogs,
                )

                if (running) {
                    SectionLabel("运行时长")
                    Text(uptime, style = MaterialTheme.typography.headlineMedium)
                }

                PowerButton(running = running, busy = busy, onClick = onToggleCore)

                VpnButton(
                    active = state.vpn,
                    busy = busy,
                    onClick = onToggleVpn,
                )

                TrafficCard(traffic = traffic, activeConnections = activeConnections)
            }
        }
    }
}

/** 内核日志二级页（从首页右上角进入，不占底部主导航）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(
    logs: List<com.flexclash.android.core.LogLine>,
    onClear: () -> Unit,
    onForceGC: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("内核日志（${logs.size}）") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                        )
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
        if (logs.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                Text(
                    text = "暂无日志",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            return@Scaffold
        }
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

private val unusedAutoMirroredFilled = Icons.AutoMirrored.Filled.ArrowBack