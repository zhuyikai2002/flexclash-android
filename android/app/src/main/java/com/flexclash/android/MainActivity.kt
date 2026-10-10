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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flexclash.android.core.CoreBridge
import com.flexclash.android.core.CoreService
import com.flexclash.android.core.CoreStatus
import com.flexclash.android.ui.FlexClashTheme
import com.flexclash.android.ui.HomeScreen
import com.flexclash.android.vpn.FlexVpnService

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

                HomeScreen(
                    state = state,
                    logs = logs,
                    busy = state.status == CoreStatus.STARTING ||
                        state.status == CoreStatus.STOPPING,
                    // 生命周期调度统一委托给 CoreService，UI 不直接操作内核。
                    onToggle = ::dispatchToggle,
                    onToggleVpn = ::dispatchVpn,
                    onClearLogs = CoreBridge::clearLogs,
                    onForceGC = CoreBridge::forceGC,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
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

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}