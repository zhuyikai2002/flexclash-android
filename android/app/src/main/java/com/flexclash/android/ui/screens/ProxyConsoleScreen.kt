package com.flexclash.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.ProxyController
import com.flexclash.android.core.ProxyGroup
import com.flexclash.android.core.ProxyNode
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.components.ScreenHeader
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import dev.chrisbanes.haze.HazeState

/**
 * 策略控制台（V1.5 · ADR-019）。
 *
 * 展示控制面 `/proxies` 返回的完整策略树，每个组可展开，
 * 成员行显示延迟徽标；点击成员即切换该Selector 的选中节点。
 *
 * ## 为什么延迟不进group 对象
 * 批量测速逐个返回，若把delay 挂在 [ProxyGroup] 上会导致每次返回都重建整棵树。
 * 这里只读 [ProxyController.delays] 的单个 key（详见该类注释）。
 */
@Composable
fun ProxyConsoleScreen(
    hazeState: HazeState,
    groups: List<ProxyGroup>,
    delays: Map<String, Int>,
    testing: Set<String>,
    onSelect: (ProxyGroup, String) -> Unit,
    onTestGroup: (ProxyGroup) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = GlassBar.topInset + 12.dp)
            // 底部留白：保证末组能滚到悬浮玻璃栏上方（ADR-016 布局契约）
            .padding(bottom = GlassBar.contentBottomPadding),
    ) {
        ScreenHeader(
            hazeState = hazeState,
            title = "策略控制台",
            modifier = Modifier.fillMaxWidth(),
            subtitle = if (groups.isEmpty()) {
                "内核运行后显示策略组"
            } else {
                "${groups.size} 个策略组 · ${groups.sumOf { it.nodes.size }} 个节点"
            },
        )

        Spacer(Modifier.height(12.dp))

        if (groups.isEmpty()) {
            EmptyGroups(Modifier.fillMaxSize())
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // key 用组名：策略树可能因热切换整体替换，key 保证 Compose 复用正确
            items(groups, key = { it.name }) { group ->
                ProxyGroupCard(
                    hazeState = hazeState,
                    group = group,
                    delays = delays,
                    testing = testing,
                    onSelect = { onSelect(group, it) },
                    onTest = { onTestGroup(group) },
                )
            }
        }
    }
}

@Composable
private fun EmptyGroups(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(top = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Outlined.AccountTree,
            contentDescription = null,
            modifier = Modifier.size(46.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "暂无策略组",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "启动内核后，配置中的 proxy-groups 会显示在这里",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

/** 单个策略组卡片：可展开 + 闪电测速。 */
@Composable
private fun ProxyGroupCard(
    hazeState: HazeState,
    group: ProxyGroup,
    delays: Map<String, Int>,
    testing: Set<String>,
    onSelect: (String) -> Unit,
    onTest: () -> Unit,
) {
    // rememberSaveable：展开态跨重组/旋转保留，但组被移除时会正确丢弃
    var expanded by rememberSaveable(group.name) { mutableStateOf(true) }
    val busy = group.nodes.any { it.name in testing }
    val rotation by animateFloatAsState(if (expanded) 0f else 180f, label = "chevron")

    GlassSurface(
        hazeState = hazeState,
        spec = GlassSpec(cornerRadius = 22.dp, tintAlpha = 0.12f, blurRadius = 28.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        group.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${group.type} · ${group.nodes.size} 节点" +
                            (group.now?.let { " · 当前 $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }

                IconButton(onClick = onTest, enabled = !busy) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            Icons.Filled.Bolt,
                            contentDescription = "并发测速本组全部节点",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                Icon(
                    if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(start = 2.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { expanded = !expanded },
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column {
                    Spacer(Modifier.height(8.dp))
                    group.nodes.forEach { node ->
                        ProxyNodeRow(
                            node = node,
                            selected = node.name == group.now,
                            selectable = group.selectable,
                            delayMs = delays[node.name],
                            testing = node.name in testing,
                            onClick = { onSelect(node.name) },
                        )
                    }
                }
            }
        }
    }
}

/** 成员行：名称 + 选中态 + 延迟徽标。 */
@Composable
private fun ProxyNodeRow(
    node: ProxyNode,
    selected: Boolean,
    selectable: Boolean,
    delayMs: Int?,
    testing: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            // 仅 Selector 可点；URLTest/Fallback 由内核决策，点不动要给明确反馈
            .clickable(enabled = selectable, onClick = onClick)
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                } else {
                    Color.Transparent
                },
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Icon(
                Icons.Filled.CheckCircle,
                contentDescription = "当前选中",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
        }

        Column(Modifier.weight(1f)) {
            Text(
                node.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Text(
                node.type,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }

        if (testing) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.5.dp,
            )
        } else {
            DelayBadge(delayMs)
        }
    }
}

/**
 * 延迟徽标。
 *
 * 配色阈值按 ADR-019：`≤300` 绿 / `≤800` 黄 / `>800` 橙 / 超时红。
 * 未测速显示为灰色问号——**不显示 0**，那会被误读成"延迟为零"。
 */
@Composable
private fun DelayBadge(delayMs: Int?) {
    val (label, color) = when {
        delayMs == null -> "—" to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        delayMs == ProxyController.TIMEOUT ->
            "超时" to Color(0xFFE53935)
        delayMs <= 300 -> "${delayMs}ms" to Color(0xFF2E7D32)
        delayMs <= 800 -> "${delayMs}ms" to Color(0xFFF9A825)
        else -> "${delayMs}ms" to Color(0xFFEF6C00)
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.Medium,
        )
    }
}
