package com.flexclash.android.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource

/** 玻璃配方的统一参数（ADR-016「视觉契约」）。 */
@Immutable
data class GlassSpec(
    val cornerRadius: Dp = 24.dp,
    /** 半透明底色浓度，契约要求 0.2–0.4。 */
    val alpha: Float = 0.28f,
    /** 玻璃切边描边宽度。 */
    val borderWidth: Dp = 1.dp,
    /** 是否启用真实背景模糊（haze）。 */
    val blurred: Boolean = true,
    /** 模糊半径 —— 玻璃质感的核心参数。 */
    val blurRadius: androidx.compose.ui.unit.Dp = 18.dp,
)

/**
 * 液态玻璃表面。
 *
 * 分层配方（由内到外）：
 * 1. `Modifier.haze(state)` —— **真实背景模糊**，采样的正是滚动中的内容；
 * 2. 半透明底色（alpha 0.2–0.4）—— 让模糊后的背景保有色彩；
 * 3. `1.dp` 渐变描边 —— 上缘偏白、下缘偏灰，模拟玻璃切面的高光衰减。
 *
 * ⚠️ 玻璃效果的前提是**背后有可折射的内容**。若背景是纯色，
 * 模糊不会有任何视觉变化，只是一块灰板 —— 因此必须配合 [MeshGradientBackground]。
 */
@Composable
fun GlassSurface(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    spec: GlassSpec = GlassSpec(),
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(spec.cornerRadius))
            .then(
                if (spec.blurred) {
                    Modifier.hazeEffect(
                        hazeState,
                        HazeStyle(
                            tint = HazeTint(MaterialTheme.colorScheme.surface),
                            blurRadius = spec.blurRadius,
                        ),
                    )
                } else {
                    Modifier
                },
            )
            .background(MaterialTheme.colorScheme.surface.copy(alpha = spec.alpha))
            .glassEdge(spec),
        content = content,
    )
}

/** 玻璃切边高光描边。 */
private fun Modifier.glassEdge(spec: GlassSpec): Modifier = drawBehind {
    val radius = spec.cornerRadius.toPx()
    val w = spec.borderWidth.toPx()
    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.55f),
                Color.White.copy(alpha = 0.10f),
                Color.White.copy(alpha = 0.28f),
            ),
            start = Offset(0f, 0f),
            end = Offset(size.width, size.height),
        ),
        topLeft = Offset(w / 2, w / 2),
        size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius, radius),
        style = androidx.compose.ui.graphics.drawscope.Stroke(width = w),
    )
}

/**
 * 柔和彩色 Mesh 渐变背景。
 *
 * 这是玻璃效果能否"惊艳"的**前提**：模糊需要背后有色彩与结构才能被折射。
 * 四个大半径径向渐变色块叠加，形成 iOS 壁纸式的柔和彩雾。
 */
@Composable
fun MeshGradientBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .drawBehind {
                    val w = size.width
                    val h = size.height
                    val blobs = listOf(
                        // 左上 靛蓝
                        Brush.radialGradient(
                            colors = listOf(Color(0xFF3D5AFE).copy(alpha = 0.42f), Color.Transparent),
                            center = Offset(w * 0.16f, h * 0.10f),
                            radius = w * 0.72f,
                        ),
                        // 右上 青碧
                        Brush.radialGradient(
                            colors = listOf(Color(0xFF00E5C7).copy(alpha = 0.30f), Color.Transparent),
                            center = Offset(w * 0.92f, h * 0.24f),
                            radius = w * 0.66f,
                        ),
                        // 左下 品红
                        Brush.radialGradient(
                            colors = listOf(Color(0xFFFF4D9D).copy(alpha = 0.26f), Color.Transparent),
                            center = Offset(w * 0.06f, h * 0.78f),
                            radius = w * 0.70f,
                        ),
                        // 右下 琥珀
                        Brush.radialGradient(
                            colors = listOf(Color(0xFFFFB300).copy(alpha = 0.22f), Color.Transparent),
                            center = Offset(w * 0.86f, h * 0.92f),
                            radius = w * 0.62f),
                    )
                    blobs.forEach { drawRect(it) }
                },
        )
        content()
    }
}

/**
 * 标记「此处内容可被玻璃采样」。
 * 背景与内容整体作为 haze source，底栏据此模糊出真实透视。
 */
fun Modifier.hazeSourceOf(state: HazeState): Modifier = hazeSource(state)
