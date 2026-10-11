package com.flexclash.android

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.CoreService
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.core.ProfileImporter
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

class MainActivity : ComponentActivity() {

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()

        setContent {
            FlexClashTheme {
                val state by CoreBridge.state.collectAsStateWithLifecycle()
                val logs by CoreBridge.logs.collectAsStateWithLifecycle()
                val traffic by CoreBridge.traffic.collectAsStateWithLifecycle()
                val activeConns by CoreBridge.connectionCount.collectAsStateWithLifecycle()
                val liveConns by CoreBridge.connections.collectAsStateWithLifecycle()
                // V1.5 策略树与测速状态（ADR-019）
                val proxyGroups by CoreBridge.proxyController.groups.collectAsStateWithLifecycle()
                val proxyDelays by CoreBridge.proxyController.delays.collectAsStateWithLifecycle()
                val proxyTesting by CoreBridge.proxyController.testing.collectAsStateWithLifecycle()
                val uptime by rememberUptime(state.status == CoreStatus.RUNNING)

                val store = remember { ProfileStore(this@MainActivity) }
                var profiles by remember { mutableStateOf(store.list().toUiItems(store.activeId)) }
                var importBusy by remember { mutableStateOf(false) }

                AppRoot(
                    state = state,
                    logs = logs,
                    profiles = profiles,
                    traffic = traffic,
                    activeConnections = activeConns,
                    connections = liveConns,
                    proxyGroups = proxyGroups,
                    proxyDelays = proxyDelays,
                    proxyTesting = proxyTesting,
                    onSelectNode = { group, node ->
                        CoreBridge.proxyController.select(group, node)
                    },
                    onTestGroup = { group ->
                        CoreBridge.proxyController.testGroup(group)
                    },
                    uptime = uptime,
                    onToggleCore = ::dispatchToggle,
                    onToggleVpn = ::dispatchVpn,
                    onClearLogs = CoreBridge::clearLogs,
                    onForceGC = CoreBridge::forceGC,
                    importBusy = importBusy,
                    onImportProfile = { name, url ->
                        importBusy = true
                        lifecycleScope.launch {
                            val outcome = withContext(Dispatchers.IO) {
                                ProfileImporter.import(this@MainActivity, url, name)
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
                                        "订阅「${outcome.profile.name}」已导入并生效",
                                    )
                                    toast("订阅导入成功")
                                }

                                is ProfileImporter.Outcome.Failure -> toast(outcome.reason)
                            }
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

    private fun dispatchToggle() {
        when (CoreBridge.state.value.status) {
            CoreStatus.RUNNING, CoreStatus.STARTING -> CoreService.stop(this)
            else -> CoreService.start(this)
        }
    }

    /**
     * VPN 模式开关。必须先经 [VpnService.prepare] 获取用户授权，
     * 再启动 [FlexVpnService] 建立隧道。
     */
    private fun dispatchVpn() {
        if (CoreBridge.state.value.vpn) {
            FlexVpnService.stop(this)
            return
        }
        // prepare() 返回 null 表示已获得授权；否则返回需要弹出的授权 Intent。
        val consent = VpnService.prepare(this)
        if (consent == null) {
            FlexVpnService.start(this)
        } else {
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
