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
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.CoreService
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.ui.AppRoot
import com.flexclash.android.ui.FlexClashTheme
import com.flexclash.android.ui.screens.ProfileItem
import com.flexclash.android.vpn.FlexVpnService
import kotlinx.coroutines.delay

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
                val uptime by rememberUptime(state.status == CoreStatus.RUNNING)

                // V1.1 骨架：配置档列表为空，待订阅导入链路（ADR-010）落地后接数据源。
                val profiles: List<ProfileItem> = remember { emptyList() }

                AppRoot(
                    state = state,
                    logs = logs,
                    profiles = profiles,
                    traffic = null,
                    uptime = uptime,
                    onToggleCore = ::dispatchToggle,
                    onToggleVpn = ::dispatchVpn,
                    onClearLogs = CoreBridge::clearLogs,
                    onForceGC = CoreBridge::forceGC,
                    onAddProfile = ::onAddProfile,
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

    /** V1.1 占位：订阅导入入口待内核 Reload 导出（ADR-010）就绪后实现。 */
    private fun onAddProfile() {
        CoreBridge.appendHostLog("INFO", "订阅导入将在 V1.2 开放（依赖内核 Reload 导出）")
        Toast.makeText(this, R.string.profile_wip, Toast.LENGTH_SHORT).show()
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