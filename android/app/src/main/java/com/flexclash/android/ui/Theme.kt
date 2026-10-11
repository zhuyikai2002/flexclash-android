package com.flexclash.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val BrandBlue = Color(0xFF2E6BE6)
private val BrandBlueDark = Color(0xFF9DBBFF)

private val LightScheme = lightColorScheme(
    primary = BrandBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE5FF),
    onPrimaryContainer = Color(0xFF00174B),
    secondary = Color(0xFF56618A),
    secondaryContainer = Color(0xFFDAE2FF),
    onSecondaryContainer = Color(0xFF131C3B),
    tertiary = Color(0xFF00696E),
    surfaceVariant = Color(0xFFE1E2EC),
    onSurfaceVariant = Color(0xFF44474F),
    outlineVariant = Color(0xFFC5C6D0),
    background = Color(0xFFF9F9FF),
    surface = Color(0xFFF9F9FF),
)

/**
 * 深色配色。
 *
 * 背景与 surface 都取**深邃靛蓝**而非纯黑：玻璃需要背后有色彩才能折射，
 * 纯黑背景下模糊结果与背景完全一致，玻璃会彻底失去通透感（V1.6 实测重点）。
 */
private val DarkScheme = darkColorScheme(
    primary = BrandBlueDark,
    onPrimary = Color(0xFF002A78),
    primaryContainer = Color(0xFF23408F),
    onPrimaryContainer = Color(0xFFDCE5FF),
    secondary = Color(0xFFB9C4EC),
    secondaryContainer = Color(0xFF39445C),
    onSecondaryContainer = Color(0xFFDAE2FF),
    tertiary = Color(0xFF4FD9E1),
    surfaceVariant = Color(0xFF39445C),
    onSurfaceVariant = Color(0xFFBFC6DC),
    outlineVariant = Color(0xFF4A5573),
    background = Color(0xFF0B1220),
    surface = Color(0xFF0B1220),
    onSurface = Color(0xFFE6EAF6),
)

private val FlexTypography = Typography(
    headlineMedium = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium),
)

/**
 * 液态玻璃在当前配色下的参数（V1.6 深色适配）。
 *
 * ## 为什么需要独立的一套而不是直接用颜色推导
 * 玻璃的三个参数——着色（tint）、模糊半径、切边反光——在明暗两种背景下
 * 的**最佳取值方向相反**，无法用同一个 `Color.White.copy(alpha=…)` 表达：
 *
 * - 浅色背景：白色 tint 提亮玻璃，与背景形成层次；
 * - 深色背景：白色 tint 会把玻璃「提亮成灰板」，反而丢失通透感，
 *   必须改用**低透明度黑色**压暗，让被模糊的深色背景透上来。
 *
 * ## 深色下的取值理由
 * | 参数 | 浅色 | 深色 | 理由 |
 * |---|---|---|---|
 * | tint | 白 0.13 | **黑 0.16** | 压暗而非提亮；实测 0.28 会压成灰板，0.16 才通透 |
 * | blurRadius | 30dp | 32dp | 深色下对比度更低，需要更大半径才能看出「揉开」 |
 * | edgeHighlight | 白 0.50 | **白 0.32** | 深色下白色反光过亮会显得刺眼 |
 * | specular | 白 0.26 | **白 0.14** | 同上，压到「几乎察觉不到」的程度 |
 */
@Immutable
data class GlassTuning(
    val tint: Color,
    val blurRadius: Dp,
    val edgeHighlight: Float,
    val specular: Float,
)

/** 当前配色对应的玻璃参数。 */
val LocalGlassTuning = staticCompositionLocalOf {
    GlassTuning(
        tint = Color.White.copy(alpha = 0.13f),
        blurRadius = 30.dp,
        edgeHighlight = 0.50f,
        specular = 0.26f,
    )
}

/** 便捷访问当前玻璃参数。 */
object FlexGlass {
    val current: GlassTuning
        @Composable @ReadOnlyComposable get() = LocalGlassTuning.current
}

@Composable
fun FlexClashTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    // ★ 关键：深色下用「半透明黑」而非白色，否则玻璃在深色背景上会发灰。
    val tuning = if (darkTheme) {
        GlassTuning(
            // ★ 实测校准：0.28 会把玻璃压成"深灰板"、失去通透感；
            // 0.16 才能让背后的深色彩雾透上来。玻璃在深色下应是"几乎透明的一层"。
            tint = Color.Black.copy(alpha = 0.16f),
            blurRadius = 32.dp,
            edgeHighlight = 0.34f,
            specular = 0.16f,
        )
    } else {
        GlassTuning(
            tint = Color.White.copy(alpha = 0.13f),
            blurRadius = 30.dp,
            edgeHighlight = 0.50f,
            specular = 0.26f,
        )
    }

    CompositionLocalProvider(LocalGlassTuning provides tuning) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkScheme else LightScheme,
            typography = FlexTypography,
            content = content,
        )
    }
}