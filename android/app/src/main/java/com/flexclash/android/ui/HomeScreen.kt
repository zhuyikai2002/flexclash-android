package com.flexclash.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flexclash.android.core.CoreState
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.core.LogLine

@Composable
fun HomeScreen(
    state: CoreState,
    logs: List<LogLine>,
    busy: Boolean,
    onToggle: () -> Unit,
    onToggleVpn: () -> Unit,
    onClearLogs: () -> Unit,
    onForceGC: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(modifier = modifier) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "FlexClash",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )

            StatusCard(state)

            ToggleButton(state.status, busy, onToggle)

            OutlinedButton(
                onClick = onToggleVpn,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Text(
                    text = if (state.vpn) "停止 VPN 隧道" else "启动 VPN 全局接管",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "内核日志（${logs.size}）",
                    style = MaterialTheme.typography.titleMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onForceGC) { Text("释放内存") }
                    Button(onClick = onClearLogs) { Text("清空") }
                }
            }

            LogPanel(logs)
        }
    }
}

@Composable
private fun StatusCard(state: CoreState) {
    val statusColor = when (state.status) {
        CoreStatus.RUNNING -> Color(0xFF1B8A4B)
        CoreStatus.ERROR -> MaterialTheme.colorScheme.error
        CoreStatus.STARTING, CoreStatus.STOPPING -> MaterialTheme.colorScheme.secondary
        CoreStatus.STOPPED -> MaterialTheme.colorScheme.outline
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .background(statusColor, CircleShape),
                )
                Text(
                    text = "  ${state.status.label}",
                    style = MaterialTheme.typography.titleMedium,
                    color = statusColor,
                    fontWeight = FontWeight.Medium,
                )
            }
            KeyValue("内核版本", state.version)
            KeyValue("详情", state.detail)
        }
    }
}

@Composable
private fun KeyValue(key: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@Composable
private fun ToggleButton(status: CoreStatus, busy: Boolean, onToggle: () -> Unit) {
    val running = status == CoreStatus.RUNNING || status == CoreStatus.STARTING
    Button(
        onClick = onToggle,
        enabled = !busy,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp),
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (running) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.primary,
            contentColor = if (running) MaterialTheme.colorScheme.onErrorContainer
            else MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        } else {
            Text(
                text = if (running) "停止内核" else "启动内核",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/**
 * 日志面板。声明为 [ColumnScope] 扩展，因为需要用到 `Modifier.weight(1f)`
 * 来占据剩余垂直空间 —— 该修饰符仅在 ColumnScope 内可用。
 */
@Composable
private fun ColumnScope.LogPanel(logs: List<LogLine>) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.animateScrollToItem(logs.lastIndex)
    }

    Card(modifier = Modifier.fillMaxWidth().weight(1f)) {
        if (logs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "暂无日志",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(items = logs, key = { it.seq }) { line -> LogRow(line) }
            }
        }
    }
}

@Composable
private fun LogRow(line: LogLine) {
    Text(
        text = "[${line.level}] ${line.message}",
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        fontSize = 11.sp,
    )
}

private val CoreStatus.label: String
    get() = when (this) {
        CoreStatus.STOPPED -> "已停止"
        CoreStatus.STARTING -> "启动中"
        CoreStatus.RUNNING -> "运行中"
        CoreStatus.STOPPING -> "停止中"
        CoreStatus.ERROR -> "错误"
    }