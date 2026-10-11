package com.flexclash.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.flexclash.android.core.CoreState
import com.flexclash.android.core.LogLine
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.screens.HomeScreen
import com.flexclash.android.ui.screens.LogsScreen
import com.flexclash.android.ui.screens.ProfileItem
import com.flexclash.android.ui.screens.ProfilesScreen
import com.flexclash.android.ui.screens.SettingsScreen

/**
 * 应用根骨架：底部导航 + Navigation Compose（蓝图 §7.4）。
 *
 * 日志页是二级页面（从首页右上角进入），不占用底部主导航 —— 保持主导航稳定。
 */
@Composable
fun AppRoot(
    state: CoreState,
    logs: List<LogLine>,
    profiles: List<ProfileItem>,
    traffic: TrafficSnapshot?,
    activeConnections: Int,
    uptime: String,
    onToggleCore: () -> Unit,
    onToggleVpn: () -> Unit,
    onClearLogs: () -> Unit,
    onForceGC: () -> Unit,
    importBusy: Boolean,
    onImportProfile: (name: String, url: String) -> Unit,
    onSelectProfile: (ProfileItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    // 日志页为二级页：出现时隐藏底部导航，避免"返回"目标歧义。
    val showBottomBar = bottomNavItems.any { item ->
        currentDestination?.hierarchy?.any { it.route == item.destination.route } == true
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        bottomBar = {
            AnimatedVisibility(
                visible = showBottomBar,
                enter = slideInVertically { it },
                exit = slideOutVertically { it },
            ) {
                NavigationBar {
                    bottomNavItems.forEach { item ->
                        val selected =
                            currentDestination?.hierarchy?.any { it.route == item.destination.route } == true
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                navController.navigate(item.destination.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) {
                                        item.selectedIcon
                                    } else {
                                        item.unselectedIcon
                                    },
                                    contentDescription = item.label,
                                )
                            },
                            label = { Text(item.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Destination.Home.route,
            // 仅施加底部栏内边距；每个页面自持 Scaffold 负责 TopAppBar 与状态栏
            modifier = Modifier.padding(
                bottom = if (showBottomBar) padding.calculateBottomPadding() else 0.dp,
            ),
        ) {
            composable(Destination.Home.route) {
                HomeScreen(
                    state = state,
                    traffic = traffic,
                    activeConnections = activeConnections,
                    uptime = uptime,
                    onToggleCore = onToggleCore,
                    onToggleVpn = onToggleVpn,
                    onOpenLogs = { navController.navigate(Destination.Logs.route) },
                )
            }

            composable(Destination.Profiles.route) {
                ProfilesScreen(
                    profiles = profiles,
                    busy = importBusy,
                    onImport = onImportProfile,
                    onSelect = onSelectProfile,
                )
            }

            composable(Destination.Settings.route) {
                SettingsScreen(state = state, onForceGC = onForceGC)
            }

            composable(Destination.Logs.route) {
                LogsScreen(
                    logs = logs,
                    onClear = onClearLogs,
                    onForceGC = onForceGC,
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
