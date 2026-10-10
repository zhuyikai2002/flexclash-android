package com.flexclash.android.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.flexclash.android.MainActivity
import com.flexclash.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 前台常驻服务（蓝图 §7.3 / M4）。
 *
 * 职责：
 *  1. 承载内核生命周期 —— 启停请求经 Intent 交由本服务串行执行，
 *     UI 只负责发命令与观察状态（[CoreBridge] 仍是唯一跨语言门面）。
 *  2. 通过 [startForeground] 把进程提升为前台服务优先级，
 *     使 App 退到后台或被划掉任务卡片后，进程与内核依旧存活。
 *
 * 关键约束：
 *  - [android:stopWithTask]="false"（Manifest 声明）：保证划掉任务卡片不连带停服。
 *  - `START_STICKY`：进程被系统回收后由系统重建服务（状态为 STOPPED，不自动拉起内核）。
 *  - `foregroundServiceType = specialUse`：代理类应用不属于任何既有 FGS 类型，
 *    按 Android 14+ 要求必须显式声明 subtype 属性。
 */
class CoreService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var coreJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // 通知内容随内核状态实时联动
        serviceScope.launch {
            CoreBridge.state.collectLatest { state ->
                if (state.status == CoreStatus.STOPPED) return@collectLatest
                notify(buildNotification(state))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCore()
                return START_NOT_STICKY
            }
            else -> startCore()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startCore() {
        // 必须在 5 秒内调用 startForeground，否则系统判定为超时并抛 ANR。
        // 三参重载需要 API 29，且 FOREGROUND_SERVICE_TYPE_SPECIAL_USE 常量需API 34，
        // 因此按版本分级调用，避免在低版本设备上触发 NewApi 崩溃。
        val notification = buildNotification(CoreBridge.state.value)
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                startForeground(NOTIFICATION_ID, notification, 0)
            }

            else -> startForeground(NOTIFICATION_ID, notification)
        }

        if (coreJob?.isActive == true) return
        coreJob = serviceScope.launch { CoreBridge.start() }
    }

    private fun stopCore() {
        coreJob?.cancel()
        coreJob = null
        serviceScope.launch { CoreBridge.stop() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.core_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.core_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: CoreState): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CoreService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.core_notification_title))
            .setContentText(state.detail)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.core_stop_action), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun notify(notification: Notification) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL_ID = "flexclash_core"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.flexclash.android.action.STOP_CORE"

        /** 启动内核并把进程提升为前台服务。 */
        fun start(context: Context) {
            val intent = Intent(context, CoreService::class.java)
            context.startForegroundService(intent)
        }

        /** 停止内核并撤销前台服务。 */
        fun stop(context: Context) {
            context.startService(
                Intent(context, CoreService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}