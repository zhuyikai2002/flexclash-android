package com.flexclash.android.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.CoreState
import com.flexclash.android.ui.components.HomeColumn
import com.flexclash.android.ui.components.SectionLabel

/**
 * 设置页（V1.1）。
 *
 * 已接入：内核信息、运行时维护操作（ForceGC）。
 * 待接入（标注为规划项）：端口、允许局域网、日志级别 —— 这些需要内核
 * `Reload()` 导出（蓝图 ADR-010），属于 V1.2 范围。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    hazeState: dev.chrisbanes.haze.HazeState,
    state: CoreState,
    onForceGC: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onOpenCoreLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = { TopAppBar(title = { Text("设置") }) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            HomeColumn {
                SectionLabel("内核")
                InfoCard {
                    SettingRow("内核版本", state.version)
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    SettingRow("当前状态", statusLabel(state))
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    SettingRow("运行模式", if (state.vpn) "TUN / VPN 全局接管" else "本地代理（mixed 7890）")
                }

                SectionLabel("运行时维护")
                InfoCard {
                    SettingRow(
                        title = "释放内存",
                        subtitle = "主动触发 Go 运行时 GC，把空闲堆归还系统",
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = onForceGC, modifier = Modifier.fillMaxWidth()) {
                        Text("立即释放")
                    }
                }

                SectionLabel("网络（V2.2）")
                InfoCard {
                    SettingRow(
                        title = "分应用代理",
                        subtitle = "让指定应用绕过隧道直连（如国内 App 不走代理）",
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onOpenSplitTunnel,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("配置分应用代理")
                    }
                }

                SectionLabel("内核诊断（V2.3）")
                InfoCard {
                    SettingRow(
                        title = "内核日志",
                        subtitle = "实时订阅 mihomo 内核日志流（debug/info/warn/error）",
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onOpenCoreLogs,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("打开内核日志控制台")
                    }
                }

                SectionLabel("规划中")
                InfoCard {
                    SettingRow("监听端口", "需内核 Reload 导出后开放")
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    SettingRow("允许局域网", "需内核 Reload 导出后开放")
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    SettingRow("日志级别", "需内核 Reload 导出后开放")
                }

                SectionLabel("关于")
                InfoCard {
                    SettingRow("FlexClash", "纯血原生 Android 代理内核")
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    SettingRow("技术栈", "Kotlin · Compose · mihomo(gomobile)")
                }
            }
        }
    }
}

@Composable
private fun InfoCard(content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun SettingRow(title: String, subtitle: String? = null) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
        )
        if (subtitle != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun statusLabel(state: CoreState): String = when (state.status) {
    com.flexclash.android.core.CoreStatus.RUNNING -> "运行中"
    com.flexclash.android.core.CoreStatus.STARTING -> "启动中"
    com.flexclash.android.core.CoreStatus.STOPPING -> "停止中"
    com.flexclash.android.core.CoreStatus.ERROR -> "异常：${state.detail}"
    com.flexclash.android.core.CoreStatus.STOPPED -> "已停止"
}
