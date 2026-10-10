package com.flexclash.android.core

import android.content.Context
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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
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
    /** TUN 是否真正激活。与 `_state.vpn` 等价但独立，避免被 protector 注入提前改写。 */
    private var tunActive = false

    /** 速率来源（TrafficStats 按 UID 统计，无需权限）。 */
    private val trafficCounter = TrafficCounter()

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

        startTrafficMonitor()
    }

    /**
     * 单次采样。
     *
     * TUN 模式走 tun 网卡计数（实测 mihomo v1.19.32 的 statistic.DefaultManager
     * 在该路径下恒为 0，见 [TunInterfaceCounter] 的说明）；
     * 代理模式走内核计数器。两者的差值与时间基准都在宿主侧计算。
     */
    private fun sampleTraffic() {
        val (down, up) = trafficCounter.delta() ?: return
        _traffic.value = TrafficSnapshot(up, down)
    }

    /**
     * 速率采样器：内核处于 RUNNING 时每秒轮询一次累计流量，算出这一秒的增量。
     *
     * 三个关键处理：
     *  1. 只在 RUNNING 时采样 —— 停止时内核计数不再增长，采样无意义；
     *  2. 每次启动内核后**重置基准**，否则首帧会算出「进程启动至今」的巨大假速率；
     *  3. Go 侧无状态（ADR-011），差值与时间基准都在这里。
     */
    private fun startTrafficMonitor() {
        if (trafficJob?.isActive == true) return
        trafficJob = trafficScope.launch {
            while (isActive) {
                if (_state.value.status == CoreStatus.RUNNING) {
                    runCatching { sampleTraffic() }
                        .onFailure { error ->
                            appendLog("WARN", "[flexclash] traffic sample failed: ${error.message}")
                        }
                } else if (_traffic.value != null) {
                    _traffic.value = null
                }
                delay(SAMPLE_INTERVAL_MS)
            }
        }
    }

    /** 启动内核（代理模式，由 CoreService 调用）。 */
    suspend fun start(): Unit = startInternal(CONFIG_PROXY, 0)

    /**
     * 启动内核并挂载 VpnService 建立的隧道（VPN 模式）。
     *
     * @param goTunFd **必须**是通过 `Os.dup()` 复制出的专用 fd（蓝图 ADR-007）。
     *   sing-tun 会主动关闭该 fd，因此成功移交后宿主绝不可再关闭它；
     *   宿主只负责关闭 `establish()` 返回的原始 `ParcelFileDescriptor`。
     */
    suspend fun startTun(goTunFd: Int): Unit = startInternal(CONFIG_VPN, goTunFd)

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

    private suspend fun startInternal(configName: String, tunFd: Int): Unit {
        opMutex.withLock {
            val wantVpn = tunFd > 0
            val current = _state.value

            // 同模式已在运行 → 幂等返回。
            if (current.status == CoreStatus.RUNNING && tunActive == wantVpn) return@withLock

            // ★ 模式不同（如代理模式运行中又请求 VPN）必须先停后起。
            // 否则 startWithTun 会被上面的幂等判断静默吞掉，表现为
            // 「VPN 已授权、tun0 也建立了，但内核仍是 mixed 代理模式，流量不进隧道」。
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
                // G-4：Go 无法自行获知 Android 沙盒路径，必须由宿主显式传递。
                val homeDir = context.filesDir.absolutePath
                val configPath = ensureConfig(context, homeDir, configName)

                if (tunFd > 0) {
                    Mobile.startWithTun(homeDir, configPath, tunFd)
                } else {
                    Mobile.start(homeDir, configPath)
                }

                _state.value = CoreState(
                    status = CoreStatus.RUNNING,
                    version = Mobile.version(),
                    detail = if (tunFd > 0) {
                        "运行中 · TUN 模式，全局流量已接管"
                    } else {
                        "运行中 · mixed 监听 127.0.0.1:$MIXED_PORT"
                    },
                    vpn = wantVpn,
                )
                tunActive = wantVpn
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
            trafficCounter.reset()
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
                resetTrafficBaseline()
                appendLog("INFO", "[flexclash] config reloaded: ${File(configPath).name}")
                null
            } catch (error: Exception) {
                appendLog("ERROR", "[flexclash] reload failed: ${error.message}")
                error.message ?: "重载失败"
            }
        }
    }

    /** 速率采样基准重置：下次采样直接取当前累计值作为新基准。 */
    private fun resetTrafficBaseline() {
        trafficCounter.reset()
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