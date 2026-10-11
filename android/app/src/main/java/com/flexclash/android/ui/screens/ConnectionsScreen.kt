package com.flexclash.android.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.Connection
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.components.ScreenHeader
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import com.flexclash.android.ui.model.formatBytes
import dev.chrisbanes.haze.HazeState

/**
 * 实时连接控制台。
 *
 * 性能契约（ADR-017）：
 * - `key = { it.id }` 是**强制**的 —— 连接每秒新建/关闭，无 key 时 LazyColumn
 *   按下标复用 item，会出现滚动抖动与状态串位；
 * - 列表 `contentPadding` 底部留出底栏高度，末项可滚到玻璃栏上方；
 * - 极端场景限流渲染前 [MAX_RENDERED] 条，避免超长列表拖垮 UI。
 */
private const val MAX_RENDERED = 500

@Composable
fun ConnectionsScreen(
    hazeState: HazeState,
    connections: List<Connection>,
    modifier: Modifier = Modifier,
) {
    val visible = connections.take(MAX_RENDERED)

    Column(modifier.fillMaxSize()) {
        ScreenHeader(
            hazeState = hazeState,
            title = "实时连接",
            subtitle = if (connections.isEmpty()) {
                "暂无活跃连接"
            } else {
                "${connections.size} 条活跃" +
                    if (connections.size > MAX_RENDERED) "（仅显示前 $MAX_RENDERED 条）" else ""
            },
            modifier = Modifier
                .padding(start = 20.dp, end = 20.dp)
                .padding(top = GlassBar.topInset + 12.dp),
        )

        if (visible.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "内核未运行，或暂无出站连接",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            // ★ 底部留白：让最后一条能滚到悬浮玻璃栏上方而不是被压在栏下
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 16.dp,
                bottom = GlassBar.contentBottomPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ★ 必须给 key：连接频繁增删，无 key 会按下标复用导致状态串位
            items(visible, key = { it.id }) { conn ->
                ConnectionCard(hazeState = hazeState, conn = conn)
            }
        }
    }
}

/** 玻璃质感连接卡片。 */
@Composable
private fun ConnectionCard(hazeState: HazeState, conn: Connection) {
    GlassSurface(
        hazeState = hazeState,
        spec = GlassSpec(cornerRadius = 20.dp, tintAlpha = 0.10f, blurRadius = 26.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProtocolDot(conn.network)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = conn.network.ifBlank { "—" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = conn.target.ifBlank { "(未解析)" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // 走代理链时用节点名徽标标出
                if (conn.chains.isNotEmpty()) {
                    Box(
                        Modifier
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                                RoundedCornerShape(8.dp),
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = conn.chains.last(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            Row {
                // upload/download 是该连接的**累计**字节，不是速率（ADR-017）
                MetaText("↓", "${formatBytes(conn.download)} 已收")
                Spacer(Modifier.width(14.dp))
                MetaText("↑", "${formatBytes(conn.upload)} 已发")
                Spacer(Modifier.width(14.dp))
                Text(
                    text = conn.rule.ifBlank { "—" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ProtocolDot(network: String) {
    val color = if (network.equals("udp", true)) Color(0xFFFFB300) else Color(0xFF2E7D32)
    Box(Modifier.size(8.dp).background(color, CircleShape))
}

@Composable
private fun MetaText(prefix: String, value: String) {
    Text(
        text = "$prefix $value",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
