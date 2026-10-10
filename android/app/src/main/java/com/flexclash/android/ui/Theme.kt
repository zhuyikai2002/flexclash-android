package com.flexclash.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val BrandBlue = Color(0xFF2E6BE6)
private val BrandBlueDark = Color(0xFF9DBBFF)

private val LightScheme = lightColorScheme(
    primary = BrandBlue,
    secondary = Color(0xFF56618A),
)

private val DarkScheme = darkColorScheme(
    primary = BrandBlueDark,
    secondary = Color(0xFFB9C4EC),
)

@Composable
fun FlexClashTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        content = content,
    )
}