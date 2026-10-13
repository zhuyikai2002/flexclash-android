package com.flexclash.android.ui

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.flexclash.android.core.Connection
import com.flexclash.android.core.CoreLogLine
import com.flexclash.android.core.CoreState
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.core.LogLine
import com.flexclash.android.core.ProxyGroup
import com.flexclash.android.core.RuleItem
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface
import com.flexclash.android.ui.glass.MeshGradientBackground
import com.flexclash.android.ui.glass.hazeSourceOf
import com.flexclash.android.core.MemoryUsage
import com.flexclash.android.core.ProfileImporter
import com.flexclash.android.ui.screens.ConnectionsScreen
import com.flexclash.android.ui.screens.CoreLogsScreen
import com.flexclash.android.ui.screens.HomeScreen
import com.flexclash.android.ui.screens.LogsScreen
import com.flexclash.android.ui.screens.ProfileItem
import com.flexclash.android.ui.screens.ProfilesScreen
import com.flexclash.android.ui.screens.ProxyConsoleScreen
import com.flexclash.android.ui.screens.RulesScreen
import com.flexclash.android.ui.screens.SplitTunnelScreen
import com.flexclash.android.ui.screens.SettingsScreen
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState

/** 底栏视觉常量（ADR-016 视觉契约）。 */
@androidx.compose.material3.ExperimentalMaterial3Api
object GlassBar {
    val cornerRadius = 28.dp
    val horizontalMargin = 18.dp
    val bottomMargin = 14.dp
    val height = 68.dp

    /** 内容底部留白：栏高 + 外边距，保证末项能滚到栏上方而非被遮挡。 */
    val contentBottomPadding = height + bottomMargin + 32.dp

    val topInset: androidx.compose.ui.unit.Dp
        @Composable get() = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    val bottomInset: androidx.compose.ui.unit.Dp
        @Composable get() = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
}

/**
 * 应用根骨架 —— **沉浸式悬浮液态玻璃**（ADR-016）。
 *
 * 布局契约要点：
 * - 不再使用 `Scaffold(bottomBar = …)`。MD3 的 Scaffold 是**截断式**的，
 *   bottomBar 会占据布局高度，内容永远无法从其下方穿过；
 * - 这里用 `Box` 叠放：内容 `fillMaxSize()` 铺满，底栏以 `Alignment.BottomCenter`
 *   **覆盖**在上层，内容因此能真正从玻璃栏下方滚过。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(
    state: CoreState,
    logs: List<LogLine>,
    profiles: List<ProfileItem>,
    activeConnections: Int,
    memory: MemoryUsage,
    uptime: String,
    connections: List<Connection>,
    proxyGroups: List<ProxyGroup>,
    proxyDelays: Map<String, Int>,
    proxyTesting: Set<String>,
    rules: List<RuleItem>,
    onSelectNode: (ProxyGroup, String) -> Unit,
    onTestGroup: (ProxyGroup) -> Unit,
    onToggleConnection: () -> Unit,
    onClearLogs: () -> Unit,
    // ── V2.3（ADR-033）──
    onCoreLogsVisibleChange: (Boolean) -> Unit,
    // ── 内核日志（ADR-033）──
    coreLogs: List<CoreLogLine>,
    coreLogLevel: String,
    onCoreLogLevelChange: (String) -> Unit,
    onClearCoreLogs: () -> Unit,
    traffic: TrafficSnapshot?,
    trafficHistory: List<Long>,
    onForceGC: () -> Unit,
    importBusy: Boolean,
    importState: ProfileImporter.ImportState,
    onImportProfile: (name: String, url: String) -> Unit,
    onImportLocal: (name: String, uri: android.net.Uri) -> Unit,
    onImportManual: (name: String, yaml: String) -> Unit,
    onSelectProfile: (ProfileItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val hazeState = rememberHazeState()

    // ★ 状态驱动的背景活跃度（ADR-022）：未连接 0 / 已连接 1，600ms 平滑过渡。
    // 连接瞬间整屏色彩"涌上来"，玻璃的折射质感随之变化。纯装饰层。
    val connected = state.status == CoreStatus.RUNNING && state.vpn
    val activeTarget = if (connected) 1f else 0f
    val active by animateFloatAsState(
        targetValue = activeTarget,
        animationSpec = tween(600),
        label = "meshActive",
    )

    val showBottomBar = bottomNavItems.any { item ->
        currentDestination?.hierarchy?.any { it.route == item.destination.route } == true
    }

    Box(modifier.fillMaxSize()) {
        // ★ hazeSource 必须同时包住「Mesh 彩雾」与「滚动内容」。
        //
        // V1.4 首版的层级是 MeshGradientBackground { Box(hazeSource) { NavHost } }，
        // 即彩雾落在 source **之外** —— 玻璃采样到的只有列表本身，
        // 大片区域是透明空白，模糊无从发生，视觉上退化为半透明色板。
        // 玻璃要折射的是「彩雾 + 内容」的合成结果，二者缺一不可。
        //
        // 底栏刻意留在 source **之外**：否则玻璃会采样到自身，形成反馈。
        Box(Modifier.fillMaxSize().hazeSourceOf(hazeState)) {
            MeshGradientBackground(active = active) {
                NavHost(
                    navController = navController,
                    startDestination = Destination.Home.route,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    composable(Destination.Home.route) {
                        HomeScreen(
                            hazeState = hazeState,
                            state = state,
                            activeConnections = activeConnections,
                            memory = memory,
                            uptime = uptime,
                            onToggleConnection = onToggleConnection,
                            onOpenLogs = { navController.navigate(Destination.Logs.route) },
                            traffic = traffic,
                            trafficHistory = trafficHistory,
                        )
                    }

                    composable(Destination.Profiles.route) {
                        ProfilesScreen(
                            hazeState = hazeState,
                            profiles = profiles,
                            busy = importBusy,
                            importState = importState,
                            onImport = onImportProfile,
                            onImportLocal = onImportLocal,
                            onImportManual = onImportManual,
                            onSelect = onSelectProfile,
                        )
                    }

                    composable(Destination.Connections.route) {
                        ConnectionsScreen(
                            hazeState = hazeState,
                            connections = connections,
                        )
                    }

                    composable(Destination.ProxyConsole.route) {
                        ProxyConsoleScreen(
                            hazeState = hazeState,
                            groups = proxyGroups,
                            delays = proxyDelays,
                            testing = proxyTesting,
                            onSelect = onSelectNode,
                            onTestGroup = onTestGroup,
                        )
                    }

                    composable(Destination.SplitTunnel.route) {
                        SplitTunnelScreen(
                            hazeState = hazeState,
                            onBack = { navController.popBackStack() },
                        )
                    }

                    composable(Destination.Rules.route) {
                        RulesScreen(hazeState = hazeState, rules = rules)
                    }

                    composable(Destination.Settings.route) {
                        SettingsScreen(
                            hazeState = hazeState,
                            state = state,
                            onForceGC = onForceGC,
                            onOpenSplitTunnel = {
                                navController.navigate(Destination.SplitTunnel.route)
                            },
                            // 导航由 AppRoot 内部的 navController 完成
                            onOpenCoreLogs = {
                                navController.navigate(Destination.CoreLogs.route)
                            },
                        )
                    }

                    // 内核日志（ADR-033）：数据源是 mihomo /logs WebSocket，
                    // 与上面的宿主日志（appendHostLog）完全不同，故独立路由。
                    composable(Destination.CoreLogs.route) {
                        // ★ 订阅生命周期绑定路由可见性（ADR-033）：
                        // 进入才建立，离开立即关闭 —— /logs 是永不结束的无限流。
                        DisposableEffect(Unit) {
                            onCoreLogsVisibleChange(true)
                            onDispose { onCoreLogsVisibleChange(false) }
                        }
                        CoreLogsScreen(
                            lines = coreLogs,
                            level = coreLogLevel,
                            onLevelChange = onCoreLogLevelChange,
                            onClear = onClearCoreLogs,
                            onBack = { navController.popBackStack() },
                        )
                    }

                    composable(Destination.Logs.route) {
                        LogsScreen(
                            hazeState = hazeState,
                            logs = logs,
                            onClear = onClearLogs,
                            onForceGC = onForceGC,
                            onBack = { navController.popBackStack() },
                        )
                    }
                }
            }
        }

        // ── 悬浮玻璃底栏：覆盖在内容之上 ──
        if (showBottomBar) {
            FloatingGlassBar(
                hazeState = hazeState,
                currentRoute = currentDestination?.route,
                onNavigate = { route ->
                    navController.navigate(route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        // ── 导入 Loading 浮层（V2.1，ADR-026）──────────────────────
        // ★ 必须与 FloatingGlassBar **同级**（都在这个 BoxScope 里）。
        // 之前放在 ProfilesScreen（NavHost 内部）时，遮罩被外部的
        // FloatingGlassBar 完全盖住 —— zIndex 无法跨父容器生效。
        ImportLoadingOverlay(
            hazeState = hazeState,
            state = importState,
            modifier = Modifier.matchParentSize(),
        )
    }
}

/**
 * 导入 Loading 浮层（V2.1，ADR-026）。
 *
 * 液态玻璃 Loading 卡片 + 全屏压暗遮罩。
 * 遮罩不可省：深色玻璃 tint 仅半透明黑 0.16，压不住背后高对比文字。
 */
@Composable
private fun ImportLoadingOverlay(
    hazeState: dev.chrisbanes.haze.HazeState,
    state: ProfileImporter.ImportState,
    modifier: Modifier = Modifier,
) {
    val title = when (state) {
        is ProfileImporter.ImportState.Downloading -> "正在下载配置…"
        ProfileImporter.ImportState.Processing -> "正在净化与校验…"
        else -> return
    }
    Box(
        modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f)),
        contentAlignment = Alignment.Center,
    ) {
        GlassSurface(
            hazeState = hazeState,
            // 加载中卡片要更「实」：tintOverride 提高不透明度，
            // 否则遮罩后的字与卡片内文字仍会互相干扰。
            spec = GlassSpec(
                cornerRadius = 28.dp,
                tintOverride = if (isSystemInDarkTheme()) {
                    // ★ 不能太高：0.55 时标题文字与玻璃着色叠加后发灰，
                    // 对比度不足（实测「正在下载配置…」几乎看不清）。0.42 兼顾
                    // 遮罩隔离感与文字可读性。
                    Color.Black.copy(alpha = 0.42f)
                } else {
                    Color.White.copy(alpha = 0.45f)
                },
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(32.dp),
        ) {
            Column(
                Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(18.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "自动净化 Android 不兼容项（netlink / 外部存储路径）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 悬浮毛玻璃底栏。
 *
 * 三层配方：外边距（悬浮感）→ haze 真实模糊 + 半透明底 → 渐变切边描边。
 */
@Composable
private fun FloatingGlassBar(
    hazeState: HazeState,
    currentRoute: String?,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = GlassBar.horizontalMargin)
            .padding(bottom = GlassBar.bottomMargin + GlassBar.bottomInset),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GlassSurface(
            hazeState = hazeState,
            spec = GlassSpec(cornerRadius = GlassBar.cornerRadius, tintAlpha = 0.15f, blurRadius = 32.dp),
            modifier = Modifier.fillMaxWidth().height(GlassBar.height),
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                bottomNavItems.forEach { item ->
                    GlassNavItem(
                        item = item,
                        selected = currentRoute == item.destination.route,
                        onClick = { onNavigate(item.destination.route) },
                    )
                }
            }
        }
    }
}

/** 底栏单个导航项。选中时图标与文字做平滑的颜色/缩放过渡。 */
@Composable
private fun GlassNavItem(
    item: BottomNavItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tint by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(220),
        label = "navTint",
    )
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.06f else 1f,
        animationSpec = tween(220),
        label = "navScale",
    )

    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                } else {
                    Color.Transparent
                },
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
            contentDescription = item.label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.height(3.dp))
        Text(item.label, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}
