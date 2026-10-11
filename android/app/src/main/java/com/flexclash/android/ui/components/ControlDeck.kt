package com.flexclash.android.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flexclash.android.ui.glass.GlassSurface

/**
 * 一体化启停控件。
 *
 * 取代 V1.0 的独立「启动内核 / 停止内核」大按钮 —— 单一控件根据内核状态
 * 动态切换配色、图标与文案，避免用户在两个按钮间辨认。
 * 过渡使用 [animateColorAsState] + [animateFloatAsState] 做平滑形变而非瞬切。
 */
@Composable
fun PowerButton(
    running: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container by animateColorAsState(
        targetValue = when {
            busy -> MaterialTheme.colorScheme.surfaceVariant
            running -> Color(0xFFD32F2F)
            else -> MaterialTheme.colorScheme.primary
        },
        animationSpec = tween(durationMillis = 320),
        label = "powerContainer",
    )
    val content by animateColorAsState(
        targetValue = if (running || busy) Color.White else MaterialTheme.colorScheme.onPrimary,
        animationSpec = tween(durationMillis = 320),
        label = "powerContent",
    )
    val scale by animateFloatAsState(
        targetValue = if (running) 1.02f else 1f,
        animationSpec = tween(durationMillis = 320),
        label = "powerScale",
    )

    Button(
        onClick = onClick,
        enabled = !busy,
        modifier = modifier
            .fillMaxWidth()
            .height(76.dp)
            .scale(scale),
        shape = RoundedCornerShape(22.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
        ),
    ) {
        Icon(Icons.Filled.PowerSettingsNew, contentDescription = null)
        Spacer(Modifier.size(10.dp))
        Text(
            text = when {
                busy -> "处理中…"
                running -> "停止内核"
                else -> "启动内核"
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * VPN 隧道开关（次级操作）。
 *
 * 与启停控件视觉上分级：主操作是内核启停，VPN 是附加的接管开关。
 */
@Composable
fun VpnButton(
    active: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.tertiaryContainer
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 260),
        label = "vpnContainer",
    )
    val content by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.onTertiaryContainer
        } else {
            MaterialTheme.colorScheme.primary
        },
        animationSpec = tween(durationMillis = 260),
        label = "vpnContent",
    )

    OutlinedButton(
        onClick = onClick,
        enabled = !busy,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .background(container, RoundedCornerShape(18.dp)),
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = content),
    ) {
        Icon(
            imageVector = if (active) Icons.Filled.Shield else Icons.Filled.VpnKey,
            contentDescription = null,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = if (active) "VPN 隧道已接管全局流量" else "启用 VPN 全局接管",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** 分节标题。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.alpha(0.9f),
    )
}

/** 首页纵向布局容器，统一间距。 */
@Composable
fun HomeColumn(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
    Spacer(Modifier.height(4.dp))
}

/** 行内图标 + 文字的小标签。 */
@Composable
fun InlineBadge(text: String, tint: Color, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(tint.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .background(tint, RoundedCornerShape(3.dp)),
        )
        Spacer(Modifier.size(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
        )
    }
}

/**
 * 玻璃质感的一体化启停控件。
 *
 * 沿用 V1.1 的单一控件设计（配色随状态平滑过渡），外层改用玻璃表面，
 * 使按钮本身也参与背景模糊。
 */
@Composable
fun GlassControlDeck(
    running: Boolean,
    busy: Boolean,
    onToggleCore: () -> Unit,
    modifier: Modifier = Modifier,
    hazeState: dev.chrisbanes.haze.HazeState,
) {
    GlassSurface(
        hazeState = hazeState,
        spec = com.flexclash.android.ui.glass.GlassSpec(tintAlpha = 0.13f, blurRadius = 30.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        PowerButton(
            running = running,
            busy = busy,
            onClick = onToggleCore,
            modifier = Modifier.padding(10.dp),
        )
    }
}
