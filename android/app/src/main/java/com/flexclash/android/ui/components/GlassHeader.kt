package com.flexclash.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import dev.chrisbanes.haze.HazeState

/**
 * 玻璃质感页面标题栏。
 *
 * 沉浸式布局下需自行避开状态栏（`GlassBar.topInset`），这是改用覆盖式布局的代价。
 */
@Composable
fun ScreenHeader(
    hazeState: HazeState,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    GlassSurface(
        hazeState = hazeState,
        spec = GlassSpec(cornerRadius = 22.dp, tintAlpha = 0.12f, blurRadius = 28.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 13.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
