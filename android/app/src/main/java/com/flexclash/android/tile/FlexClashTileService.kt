package com.flexclash.android.tile

import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.flexclash.android.MainActivity
import com.flexclash.android.VpnConsent
import com.flexclash.android.R
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.CoreService
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.vpn.FlexVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 状态栏快捷磁贴（V2.2，ADR-027）。
 *
 * ## 与 One-Tap 状态机的同步
 *
 * 磁贴独立于 Activity 生命周期，靠 [CoreBridge.state] 的 StateFlow
 * 驱动：连接状态一变就 `updateTile()`，保证磁贴与首页显示一致。
 *
 * ## ★ 为什么点击磁贴不能自己调 `VpnService.prepare`
 *
 * `prepare()` 需要**前台 Activity 上下文**才能弹系统授权框，
 * 在 TileService（无 UI 上下文）中调用会抛异常或静默失败。
 * 因此点击分支是：
 * - 已在连接 → 直接断开（无需授权）；
 * - 未连接 → 尽力直连；失败则**拉起 App** 由用户完成授权。
 */
class FlexClashTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listenJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTile()

        // ★ 每次进入下拉面板都重新订阅，避免 service 被回收后监听失效。
        listenJob?.cancel()
        listenJob = scope.launch {
            CoreBridge.state.collectLatest { updateTile() }
        }
    }

    override fun onStopListening() {
        listenJob?.cancel()
        listenJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val connected = CoreBridge.state.value.status == CoreStatus.RUNNING &&
            CoreBridge.state.value.vpn

        if (connected) {
            // 断开不需要授权，可直接执行（与 One-Tap 的逆序一致）
            CoreService.stop(this)
            FlexVpnService.stop(this)
            return
        }

        // 未连接：先拉起内核；若缺少 VPN 授权，前台服务会因无隧道而空转，
        // 此时引导用户到 App 授权（ADR-022 的状态机不允许静默失败）。
        CoreService.start(this)
        scope.launch {
            // 给内核一点时间起��，再看是否已建立隧道
            kotlinx.coroutines.delay(1500)
            if (CoreBridge.state.value.status != CoreStatus.RUNNING ||
                !CoreBridge.state.value.vpn
            ) {
                openAppForAuthorization()
            }
        }
    }

    /**
     * 拉起 App 走标准授权流程。
     *
     * 用 `FLAG_ACTIVITY_NEW_TASK` 是必须的 —— TileService 没有自己的任务栈。
     */
    private fun openAppForAuthorization() {
        Log.i(TAG, "VPN 未授权，从磁贴引导用户打开 App")
        // startActivityAndCollapse 已弃用；面板收起由系统处理，
        // 这里只需 FLAG_ACTIVITY_NEW_TASK（TileService 无自己的任务栈）。
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(VpnConsent.EXTRA, true)
        }
        runCatching { startActivity(intent) }.onFailure { error ->
            Log.w(TAG, "launch MainActivity failed: ${error.message}")
            // 兜底：至少把 App 拉起来，让用户自己点一键连接
            runCatching {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val connected = CoreBridge.state.value.status == CoreStatus.RUNNING &&
            CoreBridge.state.value.vpn

        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (connected) "FlexClash · 已连接" else "FlexClash"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_tun)
        tile.updateTile()
    }

    private companion object {
        const val TAG = "FlexClashTile"
    }
}
