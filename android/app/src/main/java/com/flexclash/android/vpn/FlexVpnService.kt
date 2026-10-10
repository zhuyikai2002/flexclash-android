package com.flexclash.android.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.CoreStatus
import com.flexclash.core.mobile.SocketProtector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * TUN / VPN 模式宿主服务（蓝图 §7.6、M5）。
 *
 * 三条不可让步的契约：
 *
 * 1. **防回环**（ADR-004）：必须在内核启动**之前**通过 [CoreBridge.attachVpnProtector]
 *    注入回调，否则内核出站 socket 不被 protect，流量会在隧道里自我循环。
 *
 * 2. **fd 移交**（ADR-007）：sing-tun 接管传入的 fd 并在 `Close()` 中主动关闭它。
 *    因此这里用 [Os.dup] 复制出**专用 fd** 交给 Go ——
 *    Go 负责关闭副本，本服务只负责关闭 `establish()` 返回的原始
 *    [ParcelFileDescriptor]。任一时刻每个 fd 只有一个关闭责任方，
 *    杜绝"fd 号被系统复用后误关无关 socket"的灾难。
 *
 * 3. **销毁顺序**：必须先 `Stop()` 内核（Go 关闭副本），再关闭原始 PFD。
 *    顺序颠倒会导致内核继续向已失效的隧道写数据。
 */
class FlexVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var startJob: Job? = null

    /** `establish()` 返回的原始描述符，由本服务负责关闭。 */
    private var tunnel: ParcelFileDescriptor? = null

    /**
     * 移交给 Go 的 fd（已 `detachFd()`，Java 侧无所有者）。
     *
     * 成功移交后置为 -1，宿主侧不再持有任何引用 ——
     * 从结构上排除「宿主与内核双重关闭同一 fd」的可能性。
     * 仅在移交失败时由本服务用裸 `close(2)` 回收。
     */
    private var goFd: Int = -1

    private val protector = object : SocketProtector {
        override fun protect(fd: Int): Boolean = this@FlexVpnService.protect(fd)
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> establishAndStart()
        }
        return START_STICKY
    }

    /** 用户从系统设置撤销 VPN 授权时回调。 */
    override fun onRevoke() {
        Log.w(TAG, "VPN revoked by user")
        teardown()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardown()
        scope.cancel()
        super.onDestroy()
    }

    private fun establishAndStart() {
        if (tunnel != null) return

        val builder = Builder()
            .setSession("FlexClash")
            .setMtu(MTU)
            .addAddress(VPN_ADDRESS, VPN_PREFIX)
            .addRoute("0.0.0.0", 0)
            // DNS 以普通 UDP 流量经隧道转发，由内核出站 socket 统一 protect，
            // 不在 mihomo 侧开启 dns-hijack，避免引入第二条不受保护的出站路径（ADR-008）。
            .addDnsServer(DNS_SERVER)

        val descriptor = builder.establish()
        if (descriptor == null) {
            Log.e(TAG, "Builder.establish() returned null (未授权或被其他 VPN 抢占)")
            CoreBridge.appendHostLog("ERROR", "establish() 失败：VPN 未授权")
            stopSelf()
            return
        }
        tunnel = descriptor

        // ★ ADR-007：复制专用 fd 并**立即 detachFd()** 交给 Go。
        //
        // 为何必须 detach：detach 后该 fd 在 Java 侧无任何所有者，
        // Go 才能安全地用裸 close(2) 关闭它。
        // 若只是把 dup 出来的 ParcelFileDescriptor 留在宿主手里让内核去关，
        // Android 的 fdsan 会发现「fd 已被关闭、却仍被 unique_fd 登记为所有者」
        // 而直接 abort 进程：
        //     fdsan: failed to exchange ownership of file descriptor:
        //             fd 117 is owned by unique_fd ..., was expected to be unowned
        val fd = runCatching {
            ParcelFileDescriptor.dup(descriptor.fileDescriptor).detachFd()
        }.getOrElse { error ->
            Log.e(TAG, "dup/detachFd failed", error)
            CoreBridge.appendHostLog("ERROR", "fd 复制失败：${error.message}")
            closeTunnel()
            stopSelf()
            return
        }

        // sing-tun 以 FileDescriptor == 0 判定「未提供」，必须在移交前拦截，
        // 否则会静默回退到自建 TUN 设备（无 root 权限必然失败）。
        if (fd <= 0) {
            Log.e(TAG, "duplicated fd is $fd, sing-tun would treat it as unset")
            if (fd > 0) closeRawFd(fd)
            closeTunnel()
            stopSelf()
            return
        }

        goFd = fd

        // 防回环：必须在 StartWithTun 之前注入，否则内核出站 socket 不被 protect。
        CoreBridge.attachVpnProtector(protector)

        startJob = scope.launch {
            CoreBridge.startTun(fd)
            if (CoreBridge.state.value.status == CoreStatus.RUNNING) {
                // 移交成功 → fd 所有权归 Go（由 sing-tun 关闭）。
                // 置为 -1 使宿主侧不再持有任何引用，从结构上排除双重关闭。
                goFd = -1
                CoreBridge.appendHostLog("INFO", "TUN 已接管全局流量（fd=$fd，由内核托管）")
            } else {
                // 移交失败 → 本服务回收该副本
                Log.e(TAG, "core failed to start with tun")
                closeGoFd()
                closeTunnel()
                stopSelf()
            }
        }
    }

    private fun teardown() {
        startJob?.cancel()
        startJob = null

        // 先停内核：Go 侧会经 sing-tun 关闭移交的 fd 副本。
        // 顺序不可颠倒 —— 否则内核会继续向已失效的隧道写数据。
        if (CoreBridge.state.value.status != CoreStatus.STOPPED) {
            scope.launch {
                CoreBridge.stop()
                closeGoFd()
                closeTunnel()
            }
        } else {
            closeGoFd()
            closeTunnel()
        }

        // 清除 socket 保护回调，避免后续调用已失效的 VpnService。
        CoreBridge.attachVpnProtector(null)
    }

    /**
     * 回收仍由宿主持有的裸 fd（仅移交失败路径）。
     *
     * 该 fd 已经 `detachFd()`，Java 侧无所有者，必须用 `adoptFd()` 临时重新接管后关闭。
     * `adoptFd` 需要 API 30；更低版本上此失败路径会遗留 1 个 fd（已记录为已知取舍），
     * 因为 `android.system.Os` 在 SDK 桩中只暴露 `close(FileDescriptor)`，
     * 没有可直接传入裸 int 的重载。
     */
    private fun closeGoFd() {
        if (goFd < 0) return
        closeRawFd(goFd)
        goFd = -1
    }

    private fun closeRawFd(fd: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                .onFailure { Log.w(TAG, "adoptFd+close fd=$fd failed: ${it.message}") }
        } else {
            Log.w(TAG, "API<30 无法安全回收裸 fd=$fd，将遗留（见 ADR-007 已知取舍）")
        }
    }

    /** 关闭 `establish()` 返回的原始描述符。 */
    private fun closeTunnel() {
        runCatching { tunnel?.close() }
            .onFailure { Log.w(TAG, "close tunnel failed: ${it.message}") }
        tunnel = null
    }

    companion object {
        private const val TAG = "FlexVpnService"
        private const val MTU = 1500
        private const val VPN_ADDRESS = "198.18.0.1"
        private const val VPN_PREFIX = 32
        private const val DNS_SERVER = "1.1.1.1"
        const val ACTION_STOP = "com.flexclash.android.vpn.action.STOP"

        /** 启动 VPN 隧道（调用前须已通过 [VpnService.prepare] 获得用户授权）。 */
        fun start(context: Context) {
            context.startService(Intent(context, FlexVpnService::class.java))
        }

        /** 停止 VPN 隧道。 */
        fun stop(context: Context) {
            context.startService(
                Intent(context, FlexVpnService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}