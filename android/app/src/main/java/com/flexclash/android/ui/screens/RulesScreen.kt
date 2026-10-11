package com.flexclash.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.RuleItem
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.components.ScreenHeader
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import dev.chrisbanes.haze.HazeState

/**
 * 规则面板（V2.0 · ADR-021）。
 *
 * 展示 `GET /rules` 返回的运行时规则表，核心信息是 **hitCount**——
 * 它直接告诉用户「这条规则已经处理了多少流量」，是排障与验证的关键。
 *
 * 规则可能有上千条，故：
 * - 用 `key = { it.index }` 保证差量刷新（ADR-017）；
 * - 只渲染前 [MAX_RENDERED] 条并在 UI 上明确标注（不静默截断）。
 */
@Composable
fun RulesScreen(
    hazeState: HazeState,
    rules: List<RuleItem>,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = GlassBar.topInset + 12.dp)
            .padding(bottom = GlassBar.contentBottomPadding),
    ) {
        ScreenHeader(
            hazeState = hazeState,
            title = "路由规则",
            modifier = Modifier.fillMaxWidth(),
            subtitle = if (rules.isEmpty()) {
                "内核运行后显示规则"
            } else {
                val hit = rules.sumOf { it.hitCount }
                "${rules.size} 条规则 · 累计命中 $hit 次"
            },
        )

        Spacer(Modifier.height(12.dp))

        if (rules.isEmpty()) {
            EmptyRules(Modifier.fillMaxSize())
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(rules.take(MAX_RENDERED), key = { it.index }) { rule ->
                RuleRow(hazeState = hazeState, rule = rule)
            }
        }

        if (rules.size > MAX_RENDERED) {
            Spacer(Modifier.height(10.dp))
            Text(
                "仅显示前 $MAX_RENDERED 条（共 ${rules.size} 条）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun EmptyRules(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(top = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.AutoMirrored.Outlined.Rule,
            contentDescription = null,
            modifier = Modifier.size(46.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "暂无规则",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "启动内核后，配置中的 rules 会显示在这里",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

/** 单条规则：`DOMAIN-SUFFIX  google.com  →  PROXY`。 */
@Composable
private fun RuleRow(hazeState: HazeState, rule: RuleItem) {
    GlassSurface(
        hazeState = hazeState,
        spec = GlassSpec(cornerRadius = 16.dp, blurRadius = 22.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TypeBadge(rule.type)
                Spacer(Modifier.width(8.dp))
                Text(
                    rule.payload.ifBlank { "—" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                if (rule.hitCount > 0) {
                    Text(
                        "${rule.hitCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "→ ${rule.proxy}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "#${rule.index}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                )
            }
        }
    }
}

/** 规则类型徽标。 */
@Composable
private fun TypeBadge(type: String) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            type,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.tertiary,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** 渲染上限 —— 规则可能上千条，全量渲染会拖垮 LazyColumn。 */
private const val MAX_RENDERED = 500

/** 让 Modifier 只包裹内容高度（用于 LazyColumn 内的提示文本）。 */
private fun Modifier.wrapHeight(): Modifier = this