package com.flexclash.android.core

import android.content.Context
import com.flexclash.core.mobile.LogSink
import com.flexclash.core.mobile.Mobile
import com.flexclash.core.mobile.SocketProtector
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private const val CONFIG_PROXY = "config.yaml"
    private const val CONFIG_VPN = "config-vpn.yaml"
    private const val MIXED_PORT = 7890

    private val opMutex = Mutex()
    private val appContext = AtomicReference<Context?>(null)
    private val logLock = Any()
    private val logBuffer = ArrayDeque<LogLine>(LOG_CAPACITY)
    private var logSeq = 0L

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
     */
    fun attachVpnProtector(protector: SocketProtector?) {
        Mobile.setProtector(protector)
        _state.value = _state.value.copy(vpn = protector != null)
    }

    private suspend fun startInternal(configName: String, tunFd: Int): Unit {
        opMutex.withLock {
            if (_state.value.status == CoreStatus.RUNNING) return@withLock

            val context = appContext.get()
            if (context == null) {
                fail("Context 未初始化")
                return@withLock
            }

            _state.value = _state.value.copy(
                status = CoreStatus.STARTING,
                detail = if (tunFd > 0) "正在启动内核（TUN 模式）…" else "正在启动内核…",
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
                    vpn = tunFd > 0,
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