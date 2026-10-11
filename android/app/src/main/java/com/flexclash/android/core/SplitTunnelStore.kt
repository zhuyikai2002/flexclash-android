package com.flexclash.android.core

import android.content.Context
import androidx.core.content.edit
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * 分应用代理（Split Tunneling）配置（ADR-027）。
 *
 * ## 为什么用黑名单（`addDisallowedApplication`）而不是白名单
 *
 * 本项目默认 `addRoute("0.0.0.0", 0)` 全局接管（ADR-016）。
 * - **黑名单**：默认全部走 VPN，用户勾选的应用绕过 → 漏选的后果是
 *   「本该代理的应用直连」，用户能立刻察觉；
 * - 白名单：默认全部直连，漏选一个浏览器就意味着它完全不代理 ——
 *   **静默失败，更危险**。
 *
 * 且 `Builder` **不允许**同时指定允许与禁止列表，混用会抛
 * `IllegalArgumentException`导致 VPN 起不来。
 */
object SplitTunnelStore {

    private const val TAG = "SplitTunnel"
    private const val PREFS = "flexclash_split_tunnel"
    private const val KEY_EXCLUDED = "excluded_packages"

    /** 一个可启动的第三方应用。 */
    data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
    ) {
        // Drawable 不参与 data class 相等性比较会触发 lint，且跨进程无意义
        override fun equals(other: Any?): Boolean =
            other is AppEntry && other.packageName == packageName

        override fun hashCode(): Int = packageName.hashCode()
    }

    private val _excluded = MutableStateFlow<Set<String>>(emptySet())

    /** 被排除（直连）的包名集合。 */
    val excluded: StateFlow<Set<String>> = _excluded.asStateFlow()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 从磁盘载入（应用启动时调用一次）。 */
    fun load(context: Context) {
        _excluded.value = prefs(context).getStringSet(KEY_EXCLUDED, emptySet())
            ?: emptySet()
    }

    /** 覆盖式写入并立即刷新内存态。 */
    fun setExcluded(context: Context, packages: Set<String>) {
        prefs(context).edit { putStringSet(KEY_EXCLUDED, packages) }
        _excluded.value = packages
        Log.i(TAG, "split tunnel updated: ${packages.size} app(s) bypass VPN")
    }

    fun toggle(context: Context, packageName: String, excluded: Boolean) {
        val next = _excluded.value.toMutableSet()
        if (excluded) next += packageName else next -= packageName
        setExcluded(context, next)
    }

    /**
     * 列出可启动的**第三方**应用。
     *
     * ⚠️ 必须在 IO 线程调用：`queryIntentActivities` + `loadLabel/loadIcon`
     * 会读 APK 与资源，数百个应用时足以卡住主线程数秒（ANR 风险）。
     *
     * ⚠️ Android 11+ 包可见性：需要 `QUERY_ALL_PACKAGES` 权限，
     * 否则这里只能查到极少数应用（用户会看到列表几乎为空）。
     */
    suspend fun loadInstalledApps(context: Context): List<AppEntry> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = runCatching {
                pm.queryIntentActivities(intent, 0)
            }.getOrElse { error ->
                Log.w(TAG, "queryIntentActivities failed: ${error.message}")
                return@withContext emptyList()
            }

            activities.asSequence()
                .mapNotNull { info ->
                    val pkg = info.activityInfo.packageName
                    val appInfo = runCatching {
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            pm.getApplicationInfo(
                                pkg,
                                PackageManager.ApplicationInfoFlags.of(0L),
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getApplicationInfo(pkg, 0)
                        }
                    }.getOrNull() ?: return@mapNotNull null

                    // 过滤系统应用：它们不由用户安装，也不该被分流
                    if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0) {
                        return@mapNotNull null
                    }

                    AppEntry(
                        packageName = pkg,
                        label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                            .getOrDefault(pkg),
                        icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull(),
                    )
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
                .toList()
        }
}
