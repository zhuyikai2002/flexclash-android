package com.flexclash.android.ui.screens

import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.flexclash.android.core.SplitTunnelStore
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import kotlinx.coroutines.launch

/**
 * 分应用代理配置页（V2.2，ADR-027）。
 *
 * 黑名单语义：**勾选 = 绕过隧道直连**，其余全部走代理。
 *
 * ## 加载状态为什么必须处理
 *
 * `queryIntentActivities` + `loadIcon` 会读 APK 与资源，
 * 数百个应用时足以卡住主线程数秒 → 必须放IO 线程并在 UI 上给明确反馈。
 * 否则用户会看到「一片空白」，误以为功能坏了。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SplitTunnelScreen(
    hazeState: dev.chrisbanes.haze.HazeState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loading by remember { mutableStateOf(true) }
    var apps by remember { mutableStateOf<List<SplitTunnelStore.AppEntry>>(emptyList()) }
    var excluded by remember { mutableStateOf(SplitTunnelStore.excluded.value) }
    var loadError by remember { mutableStateOf<String?>(null) }

    // 订阅存储变化（可能来自其他入口）
    LaunchedEffect(Unit) { excluded = SplitTunnelStore.excluded.value }

    // ★ 后台加载：绝不在主线程查包
    suspend fun reload() {
        loading = true
        loadError = null
        runCatching { SplitTunnelStore.loadInstalledApps(context) }
            .onSuccess {
                apps = it
                if (it.isEmpty()) {
                    loadError = "未查到可用的第三方应用。Android 11+ 需要「QUERY_ALL_PACKAGES」权限，" +
                        "请在系统设置中允许 FlexClash 查询已安装应用。"
                }
            }
            .onFailure { loadError = "加载失败：${it.message}" }
        loading = false
    }

    LaunchedEffect(Unit) { reload() }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("分应用代理") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { reload() } }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "重新扫描")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(bottom = GlassBar.contentBottomPadding),
        ) {
            // ── 说明卡（玻璃）──────────────────────────────────────────
            GlassSurface(
                hazeState = hazeState,
                spec = GlassSpec(cornerRadius = 20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        "勾选的应用将绕过隧道直连，其余全部走代理",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "当前已排除 ${excluded.size} 个应用 · 下次一键连接时生效",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            when {
                loading -> LoadingState()
                loadError != null -> ErrorState(loadError!!) { scope.launch { reload() } }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(apps, key = { it.packageName }) { app ->
                        AppRow(
                            hazeState = hazeState,
                            app = app,
                            excluded = excluded.contains(app.packageName),
                            onToggle = { on ->
                                val next = excluded.toMutableSet().apply {
                                    if (on) add(app.packageName) else remove(app.packageName)
                                }
                                excluded = next
                                SplitTunnelStore.setExcluded(context, next)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRow(
    hazeState: dev.chrisbanes.haze.HazeState,
    app: SplitTunnelStore.AppEntry,
    excluded: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    GlassSurface(
        hazeState = hazeState,
        spec = GlassSpec(cornerRadius = 16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { onToggle(!excluded) }
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(app)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    app.label,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                )
                Text(
                    app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Switch(
                checked = excluded,
                onCheckedChange = onToggle,
            )
        }
    }
}

/**
 * 应用图标。
 *
 * ⚠️ `loadIcon` 可能返回 **AdaptiveIconDrawable**（Android 8+），
 * 直接 `toBitmap` 在部分设备上会得到空白或抛异常，
 * 故固定 48dp 尺寸并对异常做兜底。
 */
@Composable
private fun AppIcon(app: SplitTunnelStore.AppEntry) {
    val bitmap = remember(app.packageName) {
        runCatching {
            app.icon?.toBitmap(96, 96)?.asImageBitmap()
        }.getOrNull()
    }
    Box(
        Modifier
            .size(40.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .graphicsLayer { alpha = 0.95f },
            )
        } else {
            Text(
                text = app.label.take(1).uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LoadingState() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(14.dp))
            Text(
                "正在扫描已安装应用…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "首次扫描可能需要几秒",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ErrorState(message: String, onRetry: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp),
        ) {
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            androidx.compose.material3.TextButton(onClick = onRetry) { Text("重试") }
        }
    }
}
