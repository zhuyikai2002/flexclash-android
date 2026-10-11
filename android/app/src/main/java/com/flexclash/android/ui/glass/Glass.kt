package com.flexclash.android.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.flexclash.android.ui.FlexGlass
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource

/** 玻璃配方的统一参数（ADR-016「视觉契约」，V1.4 视觉调优修订）。 */
@Immutable
data class GlassSpec(
    val cornerRadius: Dp = 24.dp,
    /**
     * 显式指定玻璃着色；null 表示跟随当前配色的 [GlassTuning]。
     *
     * 深色模式必须用半透明黑而非白色（见 [GlassTuning] 说明），
     * 故此处的默认值改为 null 走CompositionLocal。
     */
    val tintOverride: Color? = null,
    /**
     * HazeStyle 的着色浓度。
     *
     * ⚠️ 玻璃的颜色**只能**由它控制 —— 组件自身不得再叠背景色（见 [GlassSurface]）。
     * 上限 0.25：超过就成了一块白板，反而丢掉通透感。
     */
    val tintAlpha: Float? = null,
    /** 切边描边宽度。0.5dp 足够画出反光，又不会显得像描了边框。 */
    val borderWidth: Dp = 0.5.dp,
    /** 描边最亮处（左上受光面）。 */
    val edgeHighlight: Float? = null,
    /** 是否启用真实背景模糊（haze）。 */
    val blurred: Boolean = true,
    /**
     * 模糊半径 —— 玻璃质感的**核心参数**。
     *
     * 18dp 实测完全出不来质感（肉眼只看到一块半透明色板）；
     * 24–32dp 才开始有 iOS 那种「背景被高斯揉开」的通透感。
     */
    val blurRadius: Dp? = null,
    /** 极轻微的噪点，模拟玻璃表面的微观颗粒，消除数字渐变带来的塑料感。 */
    val noiseFactor: Float = 0.05f,
    /** 顶部内高光强度；null 表示跟随当前配色。 */
    val specular: Float? = null,
)

/**
 * 液态玻璃表面。
 *
 * ## 分层配方（由内到外，顺序不可调换）
 * 1. `Modifier.clip(shape)` —— 先裁圆角，模糊才不会溢出到卡片外；
 * 2. `Modifier.hazeEffect(state, HazeStyle(...))` —— **唯一的着色与模糊来源**；
 * 3. `Modifier.glassEdge()` —— 0.5dp 渐变描边，画在模糊之上，模拟玻璃切边反光。
 *
 * ## ★ 为什么组件自身绝不能有背景色
 * V1.4 首版的写法是：
 * ```
 * .clip(shape)
 * .hazeEffect(state, HazeStyle(tint = HazeTint(surface), blurRadius = 18.dp))
 * .background(surface.copy(alpha = 0.28f))   // ★ 元凶
 * ```
 * `background` 排在 `hazeEffect` **之后**，等于在模糊结果之上盖了一层
 * 28% 不透明的暗色 surface —— 模糊被整体压暗压平，视觉上就退化成
 * 「一块半透明的纯色板」，正是 iOS 液态玻璃与它的本质差别。
 * 叠加 `HazeTint(surface)`（暗色主题下近乎纯黑）后更是雪上加霜。
 *
 * 现在玻璃颜色**只**来自 `HazeStyle.tint`（白色低透明度），
 * 组件自身保持 `Color.Transparent`，模糊结果得以完整透出。
 *
 * ## 前提
 * 毛玻璃必须有**可折射的内容**。背景需为 [MeshGradientBackground]，
 * 且它必须落在同一个 `hazeSource` 之内（见 `AppRoot`）——
 * 否则采样到的是空白，模糊再大也只是灰板。
 */
@Composable
fun GlassSurface(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    spec: GlassSpec = GlassSpec(),
    content: @Composable BoxScope.() -> Unit,
) {
    // ★ 深浅色自动切换玻璃参数（V1.6）。
    // 深色下 tint 必须是半透明黑 —— 用白色会把玻璃提亮成灰板，丢掉通透感。
    val tuning = FlexGlass.current
    val tint = spec.tintOverride ?: tuning.tint
    val blur = spec.blurRadius ?: tuning.blurRadius
    val edge = spec.edgeHighlight ?: tuning.edgeHighlight
    val specular = spec.specular ?: tuning.specular

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(spec.cornerRadius))
            .then(
                if (spec.blurred) {
                    Modifier.hazeEffect(
                        hazeState,
                        HazeStyle(
                            tint = HazeTint(tint),
                            blurRadius = blur,
                            noiseFactor = spec.noiseFactor,
                        ),
                    )
                } else {
                    Modifier
                },
            )
            // ★ 此处刻意不加 .background()：着色全部交给 HazeStyle.tint。
            .glassSpecular(specular)
            .glassEdge(edge, spec.borderWidth, spec.cornerRadius),
        content = content,
    )
}

/**
 * 玻璃顶部内高光。
 *
 * 真实玻璃的上缘会因环境光形成一条**内收的亮带**——这是它区别于塑料半透明板的
 * 关键特征，缺了它即使模糊到位也仍显"塑料"。
 * 用一条自上而下迅速衰减的白色渐变叠在模糊之上，仅覆盖顶部约 14%。
 */
private fun Modifier.glassSpecular(strength: Float): Modifier = drawBehind {
    drawRect(
        brush = Brush.verticalGradient(
            0f to Color.White.copy(alpha = strength),
            0.5f to Color.White.copy(alpha = strength * 0.23f),
            1f to Color.Transparent,
            startY = 0f,
            endY = size.height * 0.14f,
        ),
    )
}

/**
 * 玻璃切边高光描边。
 *
 * 无边缘反光的玻璃是没有灵魂的。用线性渐变模拟固定光源：
 * 左上受光面最亮 → 右下背光面最暗，中段近乎透明。
 * 宽度仅 0.5dp —— 画粗了就成了「给卡片描了个框」，反而破坏通透感。
 */
private fun Modifier.glassEdge(
    highlight: Float,
    borderWidth: Dp,
    cornerRadius: Dp,
): Modifier = drawBehind {
    val radius = cornerRadius.toPx()
    val w = borderWidth.toPx()
    if (w <= 0f) return@drawBehind

    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = highlight),
                Color.White.copy(alpha = highlight * 0.18f),
                Color.White.copy(alpha = highlight * 0.55f),
            ),
            start = Offset(0f, 0f),
            end = Offset(size.width, size.height),
        ),
        topLeft = Offset(w / 2, w / 2),
        size = Size(size.width - w, size.height - w),
        cornerRadius = CornerRadius(radius, radius),
        style = Stroke(width = w),
    )
}

/**
 * 柔和彩色 Mesh 渐变背景。
 *
 * 这是玻璃效果能否"惊艳"的**前提**：模糊需要背后有色彩与结构才能被折射。
 * 四个大半径径向渐变色块叠加，形成 iOS 壁纸式的柔和彩雾。
 *
 * ⚠️ 本背景必须与内容一起落在同一个 `hazeSource` 之内（由 `AppRoot` 负责），
 * 否则玻璃采样不到这些色块，模糊无从发生。
 */
@Composable
fun MeshGradientBackground(
    /** 0 = 未连接（静止沉睡），1 = 已连接（通电激活）。ADR-022。 */
    active: Float,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    // ★ 深浅色两套彩雾（V1.6）。深色下**绝不能**沿用浅色的亮斑 ——
    // 那些高饱和亮斑在深色背景上会变成刺眼的"荧光块"，
    // 且会把玻璃的通透感彻底破坏。改为深邃靛蓝/暗紫 + 极暗的折射细节。
    // ★ active 由上层 animate*AsState 平滑驱动：连接时整屏色彩"涌上来"，
    // 玻璃的折射质感随之变化（纯装饰层，不影响任何网络行为）。
    val dark = isSystemInDarkTheme()
    val blobs = if (dark) darkBlobs(active) else lightBlobs(active)

    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .drawBehind {
                    blobs.forEach { drawRect(it) }
                },
        )
        content()
    }
}

/** 浅色彩雾：明亮、高饱和。 */
/** 画布宽高比基准；彩雾按比例分布，手机与平板视觉一致。 */
private const val CANVAS_W = 1080f
private const val CANVAS_H = 2400f

private fun lightBlobs(active: Float): List<Brush> {
    val w = CANVAS_W to CANVAS_H
    // 活跃度提升饱和度：静止时低饱和冷调，通电时高饱和极光
    val boost = 0.45f + 0.55f * active
    fun sat(v: Double) = (v * boost).coerceAtMost(0.85).toFloat()
    return listOf(
        Brush.radialGradient(
            colors = listOf(Color(0xFF3D5AFE).copy(alpha = sat(0.62)), Color.Transparent),
            center = Offset(w.first * 0.14f, w.second * 0.08f),
            radius = w.first * 0.68f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFF00E5C7).copy(alpha = sat(0.46)), Color.Transparent),
            center = Offset(w.first * 0.94f, w.second * 0.22f),
            radius = w.first * 0.60f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFFFF4D9D).copy(alpha = sat(0.42)), Color.Transparent),
            center = Offset(w.first * 0.04f, w.second * 0.80f),
            radius = w.first * 0.64f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFFFFB300).copy(alpha = sat(0.38)), Color.Transparent),
            center = Offset(w.first * 0.88f, w.second * 0.94f),
            radius = w.first * 0.58f),
        // 高频细节：玻璃要「看得见模糊」，背后必须有锐利结构（ADR-018 ③）
        Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = sat(0.5)), Color.Transparent),
            center = Offset(w.first * 0.32f, w.second * 0.36f),
            radius = w.first * 0.10f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFF7C4DFF).copy(alpha = sat(0.55)), Color.Transparent),
            center = Offset(w.first * 0.70f, w.second * 0.52f),
            radius = w.first * 0.08f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFF00E5C7).copy(alpha = sat(0.5)), Color.Transparent),
            center = Offset(w.first * 0.18f, w.second * 0.62f),
            radius = w.first * 0.07f,
        ),
    )
}

/**
 * 深色彩雾：深邃靛蓝 / 暗紫 / 极暗青。
 *
 * 关键取舍：
 * 1. **不用纯黑**——纯黑背景下模糊结果与背景完全一致，玻璃会失去通透感；
 * 2. 高频亮斑降到 0.10~0.18 alpha，只提供「折射细节」而不喧宾夺主；
 * 3. 色相整体偏冷偏暗，与深色 ColorScheme 的 onSurface(#E6EAF6) 形成对比。
 */
private fun darkBlobs(active: Float): List<Brush> {
    val w = CANVAS_W to CANVAS_H
    // 活跃度提升饱和度：静止时低饱和冷调，通电时高饱和极光
    val boost = 0.40f + 0.60f * active
    fun sat(v: Double) = (v * boost).coerceAtMost(0.85).toFloat()
    return listOf(
        // 左上 深靛蓝
        Brush.radialGradient(
            colors = listOf(Color(0xFF1E3A8A).copy(alpha = sat(0.55)), Color.Transparent),
            center = Offset(w.first * 0.14f, w.second * 0.08f),
            radius = w.first * 0.68f,
        ),
        // 右上 暗紫
        Brush.radialGradient(
            colors = listOf(Color(0xFF4C1D95).copy(alpha = sat(0.42)), Color.Transparent),
            center = Offset(w.first * 0.94f, w.second * 0.22f),
            radius = w.first * 0.60f,
        ),
        // 左下 暗青
        Brush.radialGradient(
            colors = listOf(Color(0xFF0E7490).copy(alpha = sat(0.34)), Color.Transparent),
            center = Offset(w.first * 0.04f, w.second * 0.80f),
            radius = w.first * 0.64f,
        ),
        // 右下 品红余韵（暗）
        Brush.radialGradient(
            colors = listOf(Color(0xFF9D174D).copy(alpha = sat(0.28)), Color.Transparent),
            center = Offset(w.first * 0.88f, w.second * 0.94f),
            radius = w.first * 0.58f),
        // ★ 高频折射细节：极暗，只在模糊时提供"揉开"的质感
        Brush.radialGradient(
            colors = listOf(Color(0xFF60A5FA).copy(alpha = sat(0.16)), Color.Transparent),
            center = Offset(w.first * 0.32f, w.second * 0.36f),
            radius = w.first * 0.10f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFFA78BFA).copy(alpha = sat(0.14)), Color.Transparent),
            center = Offset(w.first * 0.70f, w.second * 0.52f),
            radius = w.first * 0.08f,
        ),
        Brush.radialGradient(
            colors = listOf(Color(0xFF22D3EE).copy(alpha = sat(0.12)), Color.Transparent),
            center = Offset(w.first * 0.18f, w.second * 0.62f),
            radius = w.first * 0.07f,
        ),
    )
}

/**
 * 标记「此处内容可被玻璃采样」。
 *
 * 由 `AppRoot` 打在**同时包裹 Mesh 背景与内容**的那一层 ——
 * 玻璃要折射的正是「彩雾 + 滚动列表」的合成结果，缺一不可。
 */
fun Modifier.hazeSourceOf(state: HazeState): Modifier = hazeSource(state)
