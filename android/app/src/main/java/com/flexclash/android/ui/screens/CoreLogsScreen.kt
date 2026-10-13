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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.CoreLogLine
import com.flexclash.android.ui.GlassBar

/**
 * 内核日志控制台（ADR-033）。
 *
 * 数据来自 mihomo `/logs?level=` WebSocket（每秒 flush 的无限流）。
 *
 * ## 订阅生命周期（ADR-033 纪律）
 *
 * **本组件不持有 WebSocket 句柄** —— 订阅由调用方建立，
 * 这样「谁建立谁关闭」始终成立，且离开页面时不会残留后台连接。
 * 本组件只接收已归一化的 [lines] 与级别回调。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CoreLogsScreen(
    lines: List<CoreLogLine>,
    level: String,
    onLevelChange: (String) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()

    // ★ 自动滚动到底：日志是「只看最新」的语义，
    // 不滚到底等于看不到刚发生的事。
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.animateScrollToItem(lines.size - 1)
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = Color(0xFF0B0D10), // ★ 纯深色，符合控制台质感
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "内核日志",
                        color = Color(0xFFE6E8EB),
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color(0xFFE6E8EB),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onClear) {
                        Icon(
                            Icons.Filled.DeleteSweep,
                            contentDescription = "清屏",
                            tint = Color(0xFF9AA0A6),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF0B0D10),
                ),
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(bottom = GlassBar.contentBottomPadding),
        ) {
            // ── 级别切换 ──────────────────────────────────────────────
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.ArrowDownward,
                    contentDescription = null,
                    tint = Color(0xFF5F6368),
                    modifier = Modifier.size(14.dp),
                )
                LOG_LEVELS.forEach { item ->
                    FilterChip(
                        selected = level == item.value,
                        onClick = { onLevelChange(item.value) },
                        label = {
                            Text(
                                item.label,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = Color(0xFF1F6FEB).copy(alpha = 0.22f),
                            selectedLabelColor = Color(0xFF8AB4F8),
                            labelColor = Color(0xFF9AA0A6),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = level == item.value,
                            borderColor = Color(0xFF303134),
                        ),
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    "${lines.size} 行",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF5F6368),
                )
            }

            // ── 日志流 ────────────────────────────────────────────────
            if (lines.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "等待内核日志…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF5F6368),
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 12.dp,
                        vertical = 8.dp,
                    ),
                ) {
                    items(lines, key = { it.hashCode().toLong() }) { line ->
                        LogRow(line)
                    }
                }
            }
        }
    }
}

/**
 * 单条日志。
 *
 * 等宽字体是刚需：内核日志里含时间戳、对齐后的字段与十六进制 fd，
 * 非等宽会导致列错位，扫读体验极差。
 */
@Composable
private fun LogRow(line: CoreLogLine) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
            .background(levelColor(line.level).copy(alpha = 0.06f), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = line.text,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = MaterialTheme.typography.bodySmall.fontSize,
            ),
            color = levelColor(line.level),
            modifier = Modifier.weight(1f),
        )
    }
}

/** 级别 → 颜色。mihomo 的 level 已在 ProxyClient 里归一为小写。 */
private fun levelColor(level: String): Color = when (level.lowercase()) {
    "error" -> Color(0xFFF28B82)
    "warn", "warning" -> Color(0xFFFCC85C)
    "debug" -> Color(0xFF9AA0A6)
    else -> Color(0xFFBFC3C7)
}

private data class LogLevelOption(val value: String, val label: String)

private val LOG_LEVELS = listOf(
    LogLevelOption("debug", "DEBUG"),
    LogLevelOption("info", "INFO"),
    LogLevelOption("warning", "WARN"),
    LogLevelOption("error", "ERROR"),
)