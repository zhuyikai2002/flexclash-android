package com.flexclash.android

import androidx.compose.runtime.mutableStateListOf
import com.flexclash.android.core.CoreLogLine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.CoreService
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.core.ProfileImporter
import com.flexclash.android.core.SplitTunnelStore
import com.flexclash.android.core.ProfileStore
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.AppRoot
import com.flexclash.android.ui.FlexClashTheme
import com.flexclash.android.ui.screens.ProfileItem
import com.flexclash.android.ui.screens.ProfileSource
import com.flexclash.android.vpn.FlexVpnService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 磁贴 → Activity 的传参约定（ADR-027）。
 *
 * 放在顶层而非 companion：磁贴通过 `MainActivity.VpnConsent.EXTRA` 访问，
 * 无需持有 Activity 实例。
 */
object VpnConsent {
    /** 磁贴缺少 VPN 授权时携带此 extra。 */
    const val EXTRA = "flexclash.needs_vpn_consent"
}

/**
 * 内核日志保留上限（ADR-033）。
 *
 * 500 行足够回溯近期事件，又不会因为长时间开着控制台把内存吃满。
 */
private const val MAX_CORE_LOG_LINES = 500

class MainActivity : ComponentActivity() {

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 从磁贴拉起：提示用户完成授权后点击一键连接
        if (intent.getBooleanExtra(VpnConsent.EXTRA, false)) {
            intent.removeExtra(VpnConsent.EXTRA)
            toast("请点击「一键连接」完成 VPN 授权")
        }
    }

    /** 应用启动时载入分应用代理配置（ADR-027）。 */
    private fun bootstrapSplitTunnel() {
        SplitTunnelStore.load(applicationContext)
    }


    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 可拒绝，不影响 FGS 运行 */ }

    /**
     * VPN 授权回调。`VpnService.prepare()` 弹出的系统对话框由用户决定，
     * 只有 RESULT_OK 才允许建立隧道 —— 这是 Android 的强制安全模型，不可绕过。
     */
    private val vpnAuthorization =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                FlexVpnService.start(this)
            } else {
                CoreBridge.appendHostLog("WARN", "用户拒绝了 VPN 授权")
                Toast.makeText(this, R.string.vpn_denied, Toast.LENGTH_SHORT).show()
            }
        }

    /**
     * 内核日志订阅（ADR-033）。
     *
     * ★ 生命周期纪律：日志只在 [coreLogsVisible] 为 true 时建立，
     * 离开页面立即 [WebSocket.cancel] —— mihomo 的 `/logs` 是**永不结束**的
     * 无限流，若不关闭会一直占着一条连接与一个后台读取协程。
     *
     * 用 Activity 字段而非 Composable 局部变量：Activity 生命周期更长，
     * 句柄能可靠地跨重组存活，且 onDestroy 时能兜底关闭。
     */
    private var coreLogSocket: okhttp3.WebSocket? = null
    private var coreLogsVisible = false
    private val _coreLogs = MutableStateFlow<List<CoreLogLine>>(emptyList())
    private val coreLogs: StateFlow<List<CoreLogLine>> = _coreLogs.asStateFlow()
    private val _coreLogLevel = MutableStateFlow("info")

    /** 日志上限：防止长时间开着控制台把内存吃满。 */
    private fun appendCoreLog(line: CoreLogLine) {
        val next = _coreLogs.value + line
        _coreLogs.value = if (next.size > MAX_CORE_LOG_LINES) {
            next.takeLast(MAX_CORE_LOG_LINES)
        } else {
            next
        }
    }

    /**
     * 切换日志页可见性 —— 可见才订阅，离开必关闭（ADR-033）。
     *
     * 级别变化时也要重订阅：level 是**服务端过滤参数**，
     * 写进 URL，不重连改不了。
     */
    private fun setCoreLogsVisible(visible: Boolean, level: String = _coreLogLevel.value) {
        coreLogsVisible = visible
        _coreLogLevel.value = level
        // 先关旧的，避免重复订阅造成日志翻倍
        runCatching { coreLogSocket?.cancel() }
        coreLogSocket = null
        if (!visible) return
        coreLogSocket = CoreBridge.proxyController.rawClient.subscribeLogs(level) { line ->
            appendCoreLog(line)
        }
    }

    private fun clearCoreLogs() {
        _coreLogs.value = emptyList()
    }

    override fun onDestroy() {
        // ★ 兜底：Activity 销毁时务必关闭，否则连接泄漏
        runCatching { coreLogSocket?.cancel() }
        coreLogSocket = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()

        bootstrapSplitTunnel()

        setContent {
            FlexClashTheme {
                val state by CoreBridge.state.collectAsStateWithLifecycle()
                val logs by CoreBridge.logs.collectAsStateWithLifecycle()
                val memory by CoreBridge.proxyController.memory.collectAsStateWithLifecycle()
                val rules by CoreBridge.proxyController.rules.collectAsStateWithLifecycle()
                val activeConns by CoreBridge.connectionCount.collectAsStateWithLifecycle()
                val liveConns by CoreBridge.connections.collectAsStateWithLifecycle()
                // V1.5 策略树与测速状态（ADR-019）
                val proxyGroups by CoreBridge.proxyController.groups.collectAsStateWithLifecycle()
                val proxyDelays by CoreBridge.proxyController.delays.collectAsStateWithLifecycle()
                val proxyTesting by CoreBridge.proxyController.testing.collectAsStateWithLifecycle()
                val uptime by rememberUptime(state.status == CoreStatus.RUNNING)
                // ── V2.3 控制面三面板（ADR-033）──
                val traffic by CoreBridge.traffic.collectAsStateWithLifecycle()
                val coreLogsFlow by coreLogs.collectAsStateWithLifecycle()
                val coreLogLevel by _coreLogLevel.collectAsStateWithLifecycle()
                // 网速历史：每次快照追加，保留最近 48 点（Sparkline 窗口）
                val trafficHistory = remember { mutableStateListOf<Long>() }
                LaunchedEffect(traffic) {
                    val down = traffic?.downBytesPerSecond ?: return@LaunchedEffect
                    trafficHistory.add(down)
                    while (trafficHistory.size > 48) {
                        trafficHistory.removeAt(0)
                    }
                }

                val store = remember { ProfileStore(this@MainActivity) }
                // ★ 进程重启后 CoreBridge 的 activeProfilePath 是空的，
                // 必须从持久化的 ProfileStore 恢复，否则「开 VPN 不带节点」
                // —— 用户选好的配置在重启后凭空失效。
                LaunchedEffect(Unit) {
                    store.activeId?.let { id ->
                        store.list().firstOrNull { it.id == id }?.let { record ->
                            CoreBridge.setActiveProfile(
                                java.io.File(
                                    this@MainActivity.filesDir,
                                    "profiles/${record.fileName}",
                                ).absolutePath,
                            )
                        }
                    }
                }
                var profiles by remember { mutableStateOf(store.list().toUiItems(store.activeId)) }
                var importBusy by remember { mutableStateOf(false) }
                // V2.1 导入阶段（ADR-026）：驱动玻璃 Loading 与 Toast
                val importState by ProfileImporter.importState.collectAsStateWithLifecycle()

                /**
                 * 三通道导入的统一执行器（ADR-026）。
                 *
                 * 成功后的收尾完全一致：写入 ProfileStore、记录 activeId、
                 * **记录配置路径**（下次开 VPN 直接加载，见 ADR-015）、刷新列表、Toast。
                 * URL / 本地文件 / 手写配置**共用**此函数，
                 * 因此三条通道的净化（ConfigSanitizer）与错误处理必然一致。
                 */
                fun runImport(block: suspend () -> ProfileImporter.Outcome) {
                    importBusy = true
                    lifecycleScope.launch {
                        val outcome = runCatching {
                            withContext(Dispatchers.IO) { block() }
                        }.getOrElse { error ->
                            ProfileImporter.Outcome.Failure(
                                "导入异常：${error.message ?: "未知错误"}",
                            )
                        }
                        importBusy = false
                        when (outcome) {
                            is ProfileImporter.Outcome.Success -> {
                                store.upsert(outcome.profile)
                                store.activeId = outcome.profile.id
                                // ★ 记录路径：下次开启 VPN 时直接加载该配置档，
                                // 从而「启动即带节点」，无需运行期热切换（见 ADR-015）。
                                CoreBridge.setActiveProfile(
                                    java.io.File(
                                        this@MainActivity.filesDir,
                                        "profiles/${outcome.profile.fileName}",
                                    ).absolutePath,
                                )
                                profiles = store.list().toUiItems(store.activeId)
                                CoreBridge.appendHostLog(
                                    "INFO",
                                    "配置「${outcome.profile.name}」已导入并生效（已自动净化）",
                                )
                                toast("导入成功：${outcome.profile.name}")
                            }

                            is ProfileImporter.Outcome.Failure -> {
                                CoreBridge.appendHostLog("WARN", "导入失败：${outcome.reason}")
                                toast(outcome.reason)
                            }
                        }
                    }
                }



                AppRoot(
                    state = state,
                    logs = logs,
                    profiles = profiles,
                    activeConnections = activeConns,
                    memory = memory,
                    connections = liveConns,
                    proxyGroups = proxyGroups,
                    proxyDelays = proxyDelays,
                    proxyTesting = proxyTesting,
                    rules = rules,
                    onSelectNode = { group, node ->
                        CoreBridge.proxyController.select(group, node)
                    },
                    onTestGroup = { group ->
                        CoreBridge.proxyController.testGroup(group)
                    },
                    uptime = uptime,
                    onToggleConnection = ::toggleConnection,
                    onClearLogs = CoreBridge::clearLogs,
                    // ── V2.3 控制面三面板（ADR-033）──
                    onCoreLogsVisibleChange = { visible ->
                        setCoreLogsVisible(visible)
                    },
                    // ── V2.3 控制面三面板（ADR-033）──
                    coreLogs = coreLogsFlow,
                    coreLogLevel = coreLogLevel,
                    onCoreLogLevelChange = { level ->
                        // level 是服务端过滤参数，改它必须重连（ADR-033）
                        setCoreLogsVisible(coreLogsVisible, level)
                    },
                    onClearCoreLogs = ::clearCoreLogs,
                    traffic = traffic,
                    trafficHistory = trafficHistory,
                    onForceGC = CoreBridge::forceGC,
                    importBusy = importBusy,
                    importState = importState,
                    onImportProfile = { name, url ->
                        runImport { ProfileImporter.import(this@MainActivity, url, name) }
                    },
                    // ★ ADR-026：本地文件与手写配置同样必须经 ProfileImporter，
                    // 由其统一过 ConfigSanitizer 净化网关。
                    onImportLocal = { name, uri ->
                        runImport {
                            ProfileImporter.importLocal(this@MainActivity, uri, name)
                        }
                    },
                    onImportManual = { name, yaml ->
                        runImport {
                            ProfileImporter.importManual(this@MainActivity, name, yaml)
                        }
                    },
                    onSelectProfile = { item ->
                        lifecycleScope.launch {
                            val outcome = withContext(Dispatchers.IO) {
                                store.list()
                                    .firstOrNull { it.id == item.id }
                                    ?.let { ProfileImporter.activate(this@MainActivity, it) }
                            }
                            if (outcome is ProfileImporter.Outcome.Success) {
                                store.activeId = item.id
                                // 配置已热切换：策略组与节点全部改变，需重拉（ADR-019）
                                CoreBridge.reloadPolicyTree()
                                CoreBridge.setActiveProfile(
                                    java.io.File(
                                        this@MainActivity.filesDir,
                                        "profiles/${outcome.profile.fileName}",
                                    ).absolutePath,
                                )
                                profiles = store.list().toUiItems(store.activeId)
                                toast("已切换到「${item.name}」")
                            } else if (outcome is ProfileImporter.Outcome.Failure) {
                                toast(outcome.reason)
                            }
                        }
                    },
                )
            }
        }
    }

    /**
     * 运行时长计时器。仅在运行中每秒递增，停止时归零 —— 避免无意义的重组。
     */
    @Composable
    private fun rememberUptime(running: Boolean): State<String> {
        var elapsed by remember { mutableLongStateOf(0L) }
        LaunchedEffect(running) {
            if (!running) {
                elapsed = 0L
                return@LaunchedEffect
            }
            val startedAt = System.currentTimeMillis()
            while (true) {
                elapsed = (System.currentTimeMillis() - startedAt) / 1000
                delay(1000)
            }
        }
        return remember(elapsed) { mutableStateOf(formatDuration(elapsed)) }
    }

    private fun formatDuration(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }

    /**
     * ★ One-Tap 连接（ADR-022）。
     *
     * 合并了原来的「启动内核」+「启用 VPN」两个按钮 —— 用户不该需要理解
     * 「内核」与「VPN」的区别，更不该需要按正确顺序点两次。
     *
     * 连接顺序有**硬依赖**，不可调换：
     * 1. [VpnService.prepare] 授权 —— 没有授权就无法建立 TUN；
     * 2. [CoreService] 前台服务 —— 保证内核进程存活；
     * 3. [FlexVpnService] 建立隧道并把 fd 交给 Go 启动内核。
     *
     * 断开则严格逆序：先停内核（Go 经 sing-tun 关闭 fd，ADR-007），
     * 再撤 VPN，最后停前台服务 —— 顺序颠倒会让内核向已失效的隧道写数据而耗尽 fd。
     */
    private fun toggleConnection() {
        val state = CoreBridge.state.value
        val connected = state.status == CoreStatus.RUNNING && state.vpn

        if (connected || state.status == CoreStatus.STOPPING) {
            // 断开：逆序拆除
            CoreService.stop(this)
            FlexVpnService.stop(this)
            return
        }
        if (state.status == CoreStatus.STARTING) return

        // 连接：正向编排
        CoreService.start(this)
        val consent = VpnService.prepare(this)
        if (consent == null) {
            FlexVpnService.start(this)
        } else {
            // 未授权：先弹授权。授权成功后现有回调会启动 FlexVpnService，
            // 拒绝则有明确提示并保持未连接态（此时前台服务空转，用户可再次点击）。
            vpnAuthorization.launch(consent)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/** 配置档记录 → UI 模型，并标记当前生效项。 */
private fun List<ProfileImporter.ProfileRecord>.toUiItems(activeId: String?): List<ProfileItem> =
    map { record ->
        ProfileItem(
            id = record.id,
            name = record.name,
            source = if (record.originUrl.isNotBlank()) ProfileSource.SUBSCRIPTION else ProfileSource.FILE,
            updatedAt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                .format(Date(record.updatedAtMillis)),
            active = record.id == activeId,
        )
    }
