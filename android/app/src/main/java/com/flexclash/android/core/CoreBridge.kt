package com.flexclash.android.core

import android.content.Context
import android.util.Log
import com.flexclash.core.mobile.LogSink
import com.flexclash.core.mobile.Mobile
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.core.mobile.SocketProtector
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 内核生命周期状态。 */
enum class CoreStatus { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

/** 对外暴露的不可变状态快照。 */
data class CoreState(
    val status: CoreStatus = CoreStatus.STOPPED,
    val version: String = "-",
    val detail: String = "内核未启动",
    val vpn: Boolean = false,
)

/** 单条内核日志。 */
data class LogLine(
    val seq: Long,
    val level: String,
    val message: String,
)

/**
 * L3 跨语言门面 —— 全工程**唯一**允许 import `com.flexclash.core.mobile.*` 的类。
 *
 * 架构约束（蓝图 §3.2）：
 *  - UI 层（L5）只消费本类的 [state] 与 [logs]，不得直接持有 [Mobile] 引用。
 *  - 这样在 M2 阶段可用 Mock 替换真实内核做 UI 开发。
 *  - 后续如需替换内核实现，爆炸半径被限制在本文件内。
 *
 * 线程模型：
 *  - [start] / [stop] 均为挂起函数，必须在后台线程调用（由 [CoreService] 的
 *    `Dispatchers.Default` 作用域驱动），内部用 [Mutex] 串行化，绝不阻塞 UI。
 *  - 日志回调来自 Go 的任意 goroutine，写入路径由 [logLock] 保护。
 */
object CoreBridge {

    private const val LOG_CAPACITY = 500
    private const val SAMPLE_INTERVAL_MS = 1000L
    /**
 * 控制面重建后的等待时长。
 *
 * 模式切换会触发 Go 侧 `route.ReCreateServer`，此刻监听端口刚被销毁重建，
 * 立即请求 `/proxies` 会得到 `unexpected end of stream`。留一拍再拉最稳妥。
 */
private const val CONTROL_PLANE_SETTLE_MS = 800L


private const val CONFIG_PROXY = "config.yaml"
    private const val CONFIG_VPN = "config-vpn.yaml"
    private const val MIXED_PORT = 7890

    private val opMutex = Mutex()
    private val appContext = AtomicReference<Context?>(null)
    private val logLock = Any()
    private val logBuffer = ArrayDeque<LogLine>(LOG_CAPACITY)
    private var logSeq = 0L

    /** 速率采样协程。仅在 initialize() 启动一次，随进程存活。 */
    private val trafficScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var trafficJob: Job? = null
    /** 当前生效的配置档绝对路径；null 表示使用内置最小配置。 */
    @Volatile
    private var activeProfilePath: String? = null

    /**
     * 配置热切换后重拉策略树。
     *
     * ★ 必要性：`Reload` 只换策略与节点，**不改变内核运行状态**，
     * 因此 `observeTrafficLifecycle` 那条 RUNNING 状态流不会触发，
     * 策略控制台会一直显示切换前的旧节点。
     */
    fun reloadPolicyTree() {
        trafficScope.launch {
            delay(CONTROL_PLANE_SETTLE_MS)
            proxyController.refresh(force = true)
        }
    }

    
    /**
     * 紧急停止内核（供无法送达 Intent 时的兜底路径使用）。
     *
     * 用独立的作用域而非实例 [trafficScope]，因为调用方可能是
     * `FlexVpnService` 的 companion object —— 那里拿不到服务实例。
     */
    fun emergencyStop() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { stop() }
                .onFailure { Log.w("CoreBridge", "emergencyStop failed: ${it.message}") }
        }
    }

    /** 记录当前配置档，供 VPN 启动时直接加载。 */
    fun setActiveProfile(path: String?) {
        activeProfilePath = path
    }

    /** TUN 是否真正激活。与 `_state.vpn` 等价但独立，避免被 protector 注入提前改写。 */
    private var tunActive = false

    /** 数据来源：external-controller 的 /connections（ADR-014 / ADR-017）。 */
    private val connectionWs = ConnectionWsClient(
        onConnections = { list ->
            _connections.value = list
            _connectionCount.value = list.size
        },
        onTraffic = { snapshot -> _traffic.value = snapshot },
    )

    /**
     * 策略树与测速控制（ADR-019）。
     *
     * 复用 [ConnectionWsClient] 的 secret：控制面只有一个鉴权密钥，
     * 另生成一份会导致 `/proxies` 全部 401。
     */
    val proxyController: ProxyController by lazy {
        ProxyController(ProxyClient(secretProvider = { connectionWs.secret }))
    }

    private val _connections = MutableStateFlow<List<Connection>>(emptyList())

    /**
     * 实时活跃连接列表。
     *
     * 每次推送**整体替换**（`/connections` 是全量快照而非增量），
     * Compose 依 `key = { it.id }` 做差量刷新（ADR-017）。
     */
    val connections: StateFlow<List<Connection>> = _connections.asStateFlow()

    private val _connectionCount = MutableStateFlow(0)

    /** 活跃连接数（来自 /connections 的连接数组长度）。 */
    val connectionCount: StateFlow<Int> = _connectionCount.asStateFlow()

    /** 应用是否处于前台。退到后台即断开 WebSocket，避免空转耗电。 */
    @Volatile
    private var appForeground = true

    private val _traffic = MutableStateFlow<TrafficSnapshot?>(null)

    /**
     * 实时上下行速率（字节/秒）。
     *
     * 数据源为内核累计流量（ADR-011）：Go 侧只提供无状态的累计值，
     * 差值与时间基准全部由宿主计算，避免两侧各持时钟导致漂移。
     * 内核未运行时为 null，UI 显示占位符。
     */
    val traffic: StateFlow<TrafficSnapshot?> = _traffic.asStateFlow()

    private val _state = MutableStateFlow(CoreState())
    val state: StateFlow<CoreState> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()

    /**
     * 进程级初始化。触发 gomobile 生成的静态块加载 libgojni.so，
     * 并注入日志回调（蓝图 §5.7 / ADR-006）。
     */
    fun initialize(context: Context) {
        if (!appContext.compareAndSet(null, context.applicationContext)) return

        Mobile.setLogSink(
            object : LogSink {
                override fun onLog(level: String, message: String) {
                    appendLog(level, message)
                }
            },
        )

        _state.value = _state.value.copy(version = Mobile.version())

        // ★ 必须早于任何 Start / Reload：内核据此强绑 127.0.0.1:9090 并设置鉴权 secret。
        connectionWs.registerSecret()
        observeTrafficLifecycle()
    }

    /**
     * 按「内核是否运行 + 应用是否在前台」两条线驱动 WebSocket 生命周期。
     *
     * 两条线都是必要的：
     *  - 内核停止 → 控制面不存在，连接必然失败；
     *  - 应用退到后台 → 用户看不见数字，持续接收纯属浪费电量与协程。
     */
    private fun observeTrafficLifecycle() {
        trafficScope.launch {
            _state.map { it.status == CoreStatus.RUNNING }
                .distinctUntilChanged()
                .collect { running -> if (running && appForeground) openStream() else closeStream() }
        }
    }

    private fun openStream() {
        if (!connectionWs.isConnected) connectionWs.connect()
        // ★ 策略树拉取必须**延后**到控制面真正就绪之后。
        //
        // 原因：模式切换（代理↔TUN）会触发 Go 侧 route.ReCreateServer 重建控制面，
        // 此刻任何在途请求都会得到 `unexpected end of stream on .../proxies`。
        // 若此时清空 groups，UI 会闪回空态且因 `loaded` 已置位而不再重试。
        // 故：延迟一拍再拉，且失败时保留旧数据。
        trafficScope.launch {
            delay(CONTROL_PLANE_SETTLE_MS)
            proxyController.refresh(force = true)
            // ★ 内存订阅同样必须等控制面就绪。
            // `/memory` 是 WebSocket 长连接，过早发起会撞上 ReCreateServer 而失败。
            proxyController.subscribeMemory()
        }
    }

    private fun closeStream() {
        connectionWs.disconnect()
        // 控制面已消失，策略树与测速结果一并失效（ADR-019）。
        // 仅在**内核停止**时清空；模式切换导致的控制面重建不清（见 openStream 注释）
        if (_state.value.status != CoreStatus.RUNNING) proxyController.invalidate()
        else proxyController.unsubscribeMemory()
        _traffic.value = null
        _connections.value = emptyList()
        _connectionCount.value = 0
    }

    /** 由 FlexClashApp 的进程生命周期回调。 */
    fun setAppForeground(foreground: Boolean) {
        appForeground = foreground
        if (foreground && _state.value.status == CoreStatus.RUNNING) {
            openStream()
        } else if (!foreground) {
            closeStream()
        }
    }

        /**
     * 注入 / 清除 socket 保护回调（蓝图 ADR-004）。
     * 必须在启动内核**之前**调用，否则内核出站 socket 不会被 protect，
     * 在 VPN 模式下将直接造成流量回环。
     *
     * 注意：**这里不修改 `_state.vpn`**。该字段只反映「TUN 是否真正激活」，
     * 若在此提前置 true，会让 [startInternal] 的同模式判断误判而静默跳过启动。
     */
    fun attachVpnProtector(protector: SocketProtector?) {
        Mobile.setProtector(protector)
    }

    /** 启动内核（代理模式，由 CoreService 调用）。 */
    suspend fun start(): Unit = startInternal(CONFIG_PROXY, 0)

    /**
     * 启动内核并挂载由 VpnService 建立的隧道（VPN 模式）。
     *
     * @param goTunFd **必须**是通过 `dup()+detachFd()` 交出的专用 fd（ADR-007）。
     *   sing-tun 会主动关闭该 fd，成功移交后宿主绝不可再关闭。
     */
    suspend fun startTun(goTunFd: Int): Unit =
        startInternal(activeProfilePath ?: CONFIG_VPN, goTunFd)

    private suspend fun startInternal(configName: String, tunFd: Int): Unit {
        opMutex.withLock {
            val wantVpn = tunFd > 0
            val current = _state.value

            // 同模式已在运行 → 幂等返回。
            if (current.status == CoreStatus.RUNNING && tunActive == wantVpn) return@withLock

            // ★ 模式不同（如代理模式运行中又请求 VPN）必须先停后起。
            // 否则 startWithTun 会被幂等判断静默吞掉，表现为
            //「VPN 已授权、tun0 也建立了，但内核仍是 mixed 代理模式，流量不进隧道」。
            if (current.status == CoreStatus.RUNNING) {
                _state.value = current.copy(status = CoreStatus.STOPPING, detail = "正在切换运行模式…")
                runCatching { Mobile.stop(); Mobile.forceGC() }
                tunActive = false
            }

            val context = appContext.get()
            if (context == null) {
                fail("Context 未初始化")
                return@withLock
            }

            _state.value = _state.value.copy(
                status = CoreStatus.STARTING,
                detail = if (wantVpn) "正在启动内核（TUN 模式）…" else "正在启动内核…",
            )

            try {
                // G-4：沙盒穿透基准只能由宿主显式传入。
                val homeDir = context.filesDir.absolutePath
                // 绝对路径直接使用（配置档已在沙盒内落盘）；否则从 assets 复制内置配置。
                val configPath = if (configName.startsWith("/")) {
                    configName
                } else {
                    ensureConfig(context, homeDir, configName)
                }
                // ── [Probe] 配置覆盖诊断 ──────────────────────────────────
                // 机场订阅常自带 dns / tun 块，可能覆盖 V2.0.1 的 fake-ip 兜底
                // （Builder 固定 addDnsServer("198.18.0.2")，若内核 DNS 没起
                // 或 fake-ip 没开，198.18.0.2 无人应答 → 全设备解析失败 = 断网）。
                probeConfig(configPath, tunFd > 0)
                // ──────────────────────────────────────────────────────────

                if (wantVpn) {
                    Mobile.startWithTun(homeDir, configPath, tunFd)
                } else {
                    Mobile.start(homeDir, configPath)
                }

                tunActive = wantVpn
                _state.value = CoreState(
                    status = CoreStatus.RUNNING,
                    version = Mobile.version(),
                    detail = if (wantVpn) {
                        "运行中 · TUN 模式，全局流量已接管"
                    } else {
                        "运行中 · mixed 监听 127.0.0.1:$MIXED_PORT"
                    },
                    vpn = wantVpn,
                )
            } catch (error: Exception) {
                fail(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    /** 停止内核（空配置降级法）。 */
    suspend fun stop(): Unit {
        opMutex.withLock {
            if (_state.value.status == CoreStatus.STOPPED) return@withLock

            _state.value = _state.value.copy(
                status = CoreStatus.STOPPING,
                detail = "正在停止内核…",
            )

            tunActive = false
            closeStream()
            try {
                // Stop() 会关闭 TUN：Go 侧经 sing-tun 关闭我们移交的 fd 副本，
                // 此处不得触碰该 fd（ADR-007）。
                Mobile.stop()
                Mobile.forceGC()

                _state.value = CoreState(
                    status = CoreStatus.STOPPED,
                    version = Mobile.version(),
                    detail = "已停止",
                )
            } catch (error: Exception) {
                fail(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    /** 清空日志缓冲。 */
    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.clear()
            _logs.value = emptyList()
        }
    }

    /**
     * 主动触发 Go 运行时 GC 并把内存归还操作系统（蓝图 §7.4「ForceGC 手动触发」）。
     * 用于驻留内存观测（M4）与低内存回调场景。
     */
    fun forceGC() {
        Mobile.forceGC()
        appendLog("INFO", "[flexclash] ForceGC requested by host")
    }

    /**
     * 首次启动时把 assets 中的配置释放到沙盒。
     * Mihomo 读取配置依赖真实文件路径，assets 不可直接使用。
     */
    private fun ensureConfig(context: Context, homeDir: String, name: String): String {
        val target = File(homeDir, name)
        if (target.exists() && target.length() > 0) return target.absolutePath

        context.assets.open(name).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return target.absolutePath
    }

    /**
     * [Probe] 打印即将喂给内核的配置里 dns / tun 的实际状态。
     *
     * 只读文本、不解析 YAML（避免引入依赖），用行级扫描判断关键字段是否存在。
     * 目的是让用户在**一次 logcat** 里就能回答：
     * 「内核到底有没有开启 fake-ip？dns-hijack 有没有被订阅覆盖掉？」
     */
    private fun probeConfig(configPath: String, vpnMode: Boolean) {
        runCatching {
            val file = File(configPath)
            if (!file.exists()) {
                Log.w("Probe", "配置文件不存在: $configPath")
                return
            }
            val lines = file.readText().lines()

            // ★ 按**块**定位而不是全文件搜索：机场订阅里 enable:/stack: 可能
            //   在 tun、dns、多个 proxy 里反复出现，全局 firstOrNull 必然取错
            //   （实测曾输出 dns.enable=null 与 "enable=enable: true"）。
            fun block(name: String): List<String>? {
                val startIdx = lines.indexOfFirst { it.trimEnd() == "$name:" }
                if (startIdx < 0) return null
                val out = mutableListOf<String>()
                for (i in startIdx + 1 until lines.size) {
                    val raw = lines[i]
                    // 顶层键（无缩进）或注释行即块结束
                    if (raw.isNotBlank() && !raw.trimStart().startsWith("#") &&
                        !raw.startsWith(" ") && !raw.startsWith("\t")
                    ) break
                    out += raw
                }
                return out
            }

            fun blockValue(b: List<String>?, key: String): String? = b
                ?.firstOrNull { it.trimStart().startsWith("$key:") }
                ?.substringAfter(":")
                ?.trim()
                ?.trim('"')
                ?.trim('\'')

            val dns = block("dns")
            val tun = block("tun")

            val dnsEnable = blockValue(dns, "enable")
            val enhanced = blockValue(dns, "enhanced-mode")
            val fakeRange = blockValue(dns, "fake-ip-range")
            val dnsListen = blockValue(dns, "listen")
            val nsCount = dns?.count {
                val t = it.trim()
                t.startsWith("- https://") || t.startsWith("- 223.") ||
                    t.startsWith("- 119.") || t.startsWith("- 8.") || t.startsWith("- tls")
            } ?: 0

            val tunEnable = blockValue(tun, "enable")
            val tunStack = blockValue(tun, "stack")
            val hijackText = tun?.filter { it.contains("any:") || it.contains("dns-hijack") }
                ?.joinToString(",") { it.trim() }?.trim()

            Log.i(
                "Probe",
                "config=${file.name} size=${file.length()} vpnMode=$vpnMode " +
                    "dns.enable=$dnsEnable enhanced-mode=$enhanced " +
                    "dns.listen=$dnsListen fake-ip-range=$fakeRange upstream≈$nsCount",
            )
            Log.i(
                "Probe",
                "tun.enable=$tunEnable stack=$tunStack dns-hijack=[$hijackText]",
            )

            // ── 断网关键告警（仅 VPN 模式有意义）──────────────────────
            if (vpnMode) {
                val problems = mutableListOf<String>()
                if (dns == null) problems += "订阅完全没有 dns 块（将回退 mihomo 默认：DNS 关闭）"
                if (dnsEnable == "false") problems += "dns.enable=false：内核 DNS 不启动，但 Builder 仍指向 198.18.0.2 → 解析必然失败"
                if (enhanced == null) problems += "缺 enhanced-mode：未启用 fake-ip"
                if (fakeRange != null && !fakeRange.startsWith("198.18.")) problems += "fake-ip-range=$fakeRange 不含 198.18.0.2 → Builder 的 DNS 落在网段外"
                if (hijackText == null || !hijackText.contains("any:")) problems += "dns-hijack 未含 any:53：查询会绕过 fake-ip"
                if (tunEnable == "false") problems += "tun.enable=false"

                if (problems.isEmpty()) {
                    Log.i("Probe", "DNS/隧道配置自洽：fake-ip 已启用且 198.18.0.2 在网段内、DNS 劫持已开")
                } else {
                    problems.forEach { Log.w("Probe", "★ $it") }
                }
            }

            // ── 出站相关 ──────────────────────────────────────────────
            val mode = lines.firstOrNull { it.trimStart().startsWith("mode:") }
                ?.substringAfter(":")?.trim()
            val rulesCount = lines.count { it.contains("MATCH,") || it.trimStart().startsWith("- DOMAIN") ||
                it.contains("FINAL,") }
            val providersBlock = block("proxy-providers")
            Log.i(
                "Probe",
                "mode=$mode MATCH/FINAL规则数=$rulesCount " +
                    "proxy-providers=${providersBlock?.size ?: 0}行 " +
                    "顶层 proxies=${block("proxies")?.size ?: 0}行",
            )
        }.onFailure { Log.w("Probe", "配置探针失败: ${it.message}") }
    }

    private fun fail(reason: String) {
        _state.value = _state.value.copy(status = CoreStatus.ERROR, detail = "失败：$reason")
    }

    /**
     * 热切换配置文件（蓝图 ADR-010）。
     *
     * 与重启内核的关键差异：入站监听与 TUN 均不重建，因此 VPN 隧道不断流。
     * Go 侧先 `ParseWithPath` 校验，解析失败直接返回错误且**不触碰当前配置**，
     * 由此保证「要么全成功，要么原样不动」。
     *
     * @return 成功返回 null，失败返回可展示给用户的原因。
     */
    suspend fun reload(configPath: String): String? {
        opMutex.withLock {
            return try {
                Mobile.reload(configPath)
                // 重载后计数基线失效，下一帧必须重新取基准，否则会算出假速率。
                        appendLog("INFO", "[flexclash] config reloaded: ${File(configPath).name}")
                null
            } catch (error: Exception) {
                appendLog("ERROR", "[flexclash] reload failed: ${error.message}")
                error.message ?: "重载失败"
            }
        }
    }

    /** 写入一条宿主侧日志（不经 Go 内核），用于记录生命周期与授权等宿主事件。 */
    fun appendHostLog(level: String, message: String) = appendLog(level, message)

    private fun appendLog(level: String, message: String) {
        synchronized(logLock) {
            logBuffer.addLast(LogLine(logSeq++, level, message))
            while (logBuffer.size > LOG_CAPACITY) logBuffer.removeFirst()
            _logs.value = logBuffer.toList()
        }
    }
}