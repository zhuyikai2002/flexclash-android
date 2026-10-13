package com.flexclash.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.Rule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * 应用导航目的地（蓝图 §7.4）。
 *
 * Logs 不是一级Tab —— 它是 Home 的二级页面（从状态卡右上角进入），
 * 避免占用底部主导航。
 */
sealed class Destination(val route: String) {
    data object Home : Destination("home")
    data object Profiles : Destination("profiles")
    data object Connections : Destination("connections")
    data object ProxyConsole : Destination("proxy-console")
    data object Rules : Destination("rules")
    data object SplitTunnel : Destination("split-tunnel")
    data object Settings : Destination("settings")
    data object Logs : Destination("logs")
    data object CoreLogs : Destination("core-logs")
}

/** 底部导航栏配置。 */
data class BottomNavItem(
    val destination: Destination,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

val bottomNavItems: List<BottomNavItem> = listOf(
    BottomNavItem(Destination.Home, "首页", Icons.Filled.Home, Icons.Outlined.Home),
    BottomNavItem(Destination.Profiles, "节点", Icons.Filled.Person, Icons.Outlined.Person),
    BottomNavItem(Destination.Connections, "连接", Icons.Filled.Cable, Icons.Outlined.Cable),
    BottomNavItem(
        Destination.ProxyConsole,
        "策略",
        Icons.Filled.AccountTree,
        Icons.Outlined.AccountTree,
    ),
    BottomNavItem(Destination.Rules, "规则", Icons.AutoMirrored.Filled.Rule, Icons.AutoMirrored.Outlined.Rule),
    BottomNavItem(Destination.Settings, "设置", Icons.Filled.Settings, Icons.Outlined.Settings),
)