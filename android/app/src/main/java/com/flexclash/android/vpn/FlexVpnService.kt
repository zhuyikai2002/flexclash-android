package com.flexclash.android.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.flexclash.core.mobile.Mobile
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.SplitTunnelStore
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

    /** 拆除协程；非空表示拆除进行中（防重复触发）。 */
    private var teardownJob: Job? = null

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
                // ★ 这里**不能**再 stopSelf()。
                //
                // 根因：teardown() 里的停内核 + 关 PFD 是**异步协程**，而
                // stopSelf() 会同步触发 onDestroy() → scope.cancel()，
                // 于是协程在 closeTunnel() 之前就被取消 ——
                // 虚拟网卡（PFD）永远不关闭，系统路由表里 tun0 不消失，
                // 表现就是「点击停止但 VPN 仍在运行」（状态栏钥匙图标不消）。
                // 更糟的是：内核已停而 PFD 仍开着 → 所有流量进隧道无人转发 → 彻底断网。
                //
                // 正确做法：stopSelf() 移到 teardown 协程的**末尾**，
                // 确保 PFD 已关闭、服务才会停。onDestroy 另有同步兜底。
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
        // ★ 同步兜底：无论协程跑完与否，PFD 必须在此刻关闭。
        // 这是「虚拟网卡不消失」的最后一道保险 —— closeTunnel() 本身是同步的
        // （只是 close 一个 fd），放这里不会有任何时序风险。
        closeGoFd()
        closeTunnel()
        CoreBridge.attachVpnProtector(null)
        teardownJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun establishAndStart() {
        if (tunnel != null) return

        val builder = Builder()
            .setSession("FlexClash")
            .setMtu(MTU)
            .addAddress(VPN_ADDRESS, VPN_PREFIX)
            // 全局接管 IPv4。系统据此把所有 IPv4 流量（含 DNS 查询）导入 tun0，
            // 这是「全局流量已接管」的真实来源（ADR-016）。
            .addRoute("0.0.0.0", 0)
            // ★★ V2.0.1 热修复（ADR-023）：DNS 指向内核 fake-ip 地址。
            //
            // 旧实现填的是真实公网 DNS（1.1.1.1），后果是：
            //   系统所有域名解析被强制走这**唯一**一条路径；
            //   1.1.1.1 在实机/受限网络常不可达或被污染 → 解析全超时
            //   → 域名全失败 =「完全无法上网」，而 TCP/IP 层其实正常。
            //
            // 现改为 fake-ip：198.18.0.2 是 mihomo DNS 的虚拟入口，
            // 查询进隧道后由内核 DNS 模块统一处理，可按规则选择上游。
            .addDnsServer(DNS_SERVER)

        // ── 分应用代理（ADR-027）────────────────────────────────────────
        // 勾选的应用绕过隧道直连，其余全部走代理（黑名单语义，理由见
        // [SplitTunnelStore] 的说明）。
        //
        // ⚠️ 两个必须 try/catch 的理由：
        //   ① 应用可能已被卸载/停用 → addDisallowedApplication 抛
        //      NameNotFoundException，**单个失效包名不能让整个 VPN 起不来**；
        //   ② 与 addAllowedApplication 混用会抛 IllegalArgumentException ——
        //      本项目只用黑名单，不存在混用，但保留兜底防止将来改动引入。
        val bypassed = SplitTunnelStore.excluded.value
        if (bypassed.isNotEmpty()) {
            var applied = 0
            bypassed.forEach { pkg ->
                runCatching { builder.addDisallowedApplication(pkg) }
                    .onSuccess { applied++ }
                    .onFailure {
                        Log.w(TAG, "skip unavailable package: $pkg (${it.javaClass.simpleName})")
                    }
            }
            Log.i(TAG, "split tunneling: $applied/${bypassed.size} app(s) bypass VPN")
            CoreBridge.appendHostLog(
                "INFO",
                "分应用代理：$applied 个应用绕过隧道",
            )
        }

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

        // ★★ V2.0.4（ADR-025）：向内核登记「宿主持有 fd」。
        //
        // 内核侧 Reload 靠这个判据判断隧道是否存在（ADR-025根因二）：
        // Stop() 的空配置降级会让内核态 fd 归零，若只看内核 fd，
        // 宿主明明持有隧道也会被判定为「无隧道」→ 强制 tun.enable=false
        // → 全设备流量进tun0 黑洞。
        //
        // 必须**在 StartWithTun 之前**登记：任何先于内核启动到达的 Reload
        // 都应看到真实状态。
        runCatching { Mobile.setHeldFD(fd) }
            .onFailure { Log.w(TAG, "setHeldFD failed: ${it.message}") }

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

    /**
     * 拆除隧道。
     *
     * ★ 时序（V2.0.1 热修复）：
     * 旧实现把「停内核 + 关 PFD」放进协程，然后在 [onStartCommand] 里同步
     * `stopSelf()`。这会导致：
     *   stopSelf() → onDestroy() → scope.cancel()
     * 协程在 `closeTunnel()` **之前**被取消，PFD 永不关闭，
     * 系统侧 tun0 不消失 → 「停止失效」+「流量掉进黑洞」。
     *
     * 现在：`stopSelf()` 移到协程末尾，PFD 确认关闭后才停服务；
     * 同时 [onDestroy] 用同步的 `closeTunnel()` 兜底，双保险。
     */
    private fun teardown() {
        // 防重入：重复点停止不应启动多个拆除协程
        if (teardownJob?.isActive == true) return

        teardownJob = scope.launch {
            try {
                // 先停内核：Go 侧经 sing-tun 关闭移交的 fd 副本（ADR-007）。
                // 顺序不可颠倒 —— 否则内核会继续向已失效的隧道写数据。
                if (CoreBridge.state.value.status != CoreStatus.STOPPED) {
                    CoreBridge.stop()
                }
                closeGoFd()
                // ★ 关闭 establish() 返回的原始 PFD —— 这一步才真正让系统
                // 撤销虚拟网卡与路由。必须发生在 stopSelf() 之前。
                closeTunnel()
                // 清除 socket 保护回调，避免后续调用已失效的 VpnService。
                CoreBridge.attachVpnProtector(null)
                CoreBridge.appendHostLog("INFO", "VPN 隧道已完全拆除")
            } finally {
                teardownJob = null
                // ★ 全部清理完成后才停服务
                stopSelf()
            }
        }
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
        // ★★ V2.0.4（ADR-025）：隧道拆除后必须清空内核侧的「宿主持有 fd」，
        // 否则后续 Reload 会误判为「隧道仍在」而强行继承一个已失效的配置。
        runCatching { Mobile.setHeldFD(0) }
            .onFailure { Log.w(TAG, "clearHeldFD failed: ${it.message}") }
        runCatching { tunnel?.close() }
            .onFailure { Log.w(TAG, "close tunnel failed: ${it.message}") }
        tunnel = null
    }

    companion object {
        private const val TAG = "FlexVpnService"
        private const val MTU = 1500
        private const val VPN_ADDRESS = "198.18.0.1"
        private const val VPN_PREFIX = 32
        /**
         * 系统 DNS 指向内核 fake-ip 入口（ADR-023）。
         *
         * 198.18.0.2 落在 mihomo 的 fake-ip-range(198.18.0.1/16) 内，
         * 内核 DNS 监听该网段的 53 端口并应答，fake-ip 映射由内核维护。
         */
        private const val DNS_SERVER = "198.18.0.2"
        const val ACTION_STOP = "com.flexclash.android.vpn.action.STOP"

        /** 启动 VPN 隧道（调用前须已通过 [VpnService.prepare] 获得用户授权）。 */
        fun start(context: Context) {
            context.startService(Intent(context, FlexVpnService::class.java))
        }

        /**
         * 停止 VPN 隧道。
         *
         * ★ 为什么不直接用 `startForegroundService`（实测踩过坑）：
         * 用它发 ACTION_STOP 会触发 **ForegroundServiceDidNotStartInTimeException**
         * 并导致进程崩溃 —— 因为该分支只做拆除、从不调用 `startForeground()`，
         * 而系统要求凡是经 startForegroundService 启动的服务必须在 5 秒内前台化。
         * 拆除完成时 `stopSelf()` 已经太晚，异常已抛出。
         *
         * ★ 采用的安全策略：**前台用 startService（快、可靠），后台用兜底**。
         * VPN 运行时本服务已在后台可启动状态（它是前台服务），
         * 因此 stopService 在绝大多数场景下都能送达；
         * 万一被系统拒绝（BackgroundServiceStartNotAllowedException），
         * 立即走 [CoreBridge.emergencyStop] 强制停内核，并主动撤销 TUN。
         */
        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, FlexVpnService::class.java).setAction(ACTION_STOP),
                )
            }.onFailure {
                Log.w(TAG, "stop intent rejected (${it.javaClass.simpleName}), fallback")
                // 兜底路径：Intent 送不到时，必须由外部把内核与 TUN 一起拆掉，
                // 否则 tun0 仍在系统路由表里接管全部流量却无人转发 → 彻底断网。
                CoreBridge.emergencyStop()
            }
        }
    }
}