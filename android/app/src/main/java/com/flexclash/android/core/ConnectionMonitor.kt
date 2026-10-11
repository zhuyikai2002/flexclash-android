package com.flexclash.android.core

import android.util.Log
import com.flexclash.android.ui.model.TrafficSnapshot
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * 连接池监控数据源：订阅 external-controller 的 `/connections`。
 *
 * ## 为什么降级到 /connections（ADR-014）
 * `/traffic` 读的是 `tunnel/statistic.DefaultManager`，该计数器在 mihomo v1.19.32
 * 下**恒为 0**（gVisor 与 system 栈均已实测）。而 `/connections` 里每条活跃连接
 * 都带有**自身累计的 `upload` / `download`**（实测非零，如 `"upload":54,"download":54`），
 * 来源是 Tracker 私有计数器，是另一条能工作的数据通路。
 *
 * ## 为什么不能直接对求和值做差
 * 连接不断新建与关闭，`connections` 数组的求和值是**波动的**：一次快速下载
 * 会在两次采样之间完成并从数组中消失，直接做差永远读到 0。
 * 故本类维护**只增不减**的单调累加器：只把相对上一帧的新增计入总量，
 * 求和回落时不动基准，从而不丢失已观测到的字节。
 *
 * ## 安全
 * - 监听地址由 Go 侧强制绑定 `127.0.0.1:9090`；
 * - 鉴权用每次进程启动生成的随机 UUID，走 `?token=`；
 * - **token 绝不进日志**。
 *
 * ## 生命周期
 * 仅在「内核运行 + 应用在前台」时连接，否则主动断开。
 */
class ConnectionMonitor(
    private val onStats: (ConnectionStats) -> Unit,
) {

    private var client: OkHttpClient? = null
    private var socket: WebSocket? = null

    /** 本次进程的控制面密钥，由宿主生成并注入内核。 */
    val secret: String = UUID.randomUUID().toString()

    // 单调累加器：见类注释「为什么不能直接对求和值做差」
    private var accUp = 0L
    private var accDown = 0L
    private var lastSumUp = -1L
    private var lastSumDown = -1L
    private var reportedUp = 0L
    private var reportedDown = 0L

    /** 把密钥注册进内核。必须在任何 Start / Reload 之前调用。 */
    fun registerSecret() {
        runCatching { com.flexclash.core.mobile.Mobile.setControllerSecret(secret) }
            .onFailure { Log.w(TAG, "register controller secret failed: ${it.message}") }
    }

    val isConnected: Boolean get() = socket != null

    /** 建立连接。重复调用安全 —— 先断开旧连接。 */
    fun connect() {
        disconnect()
        val ok = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
        client = ok

        val url = "ws://127.0.0.1:$CONTROLLER_PORT/connections?token=$secret"
        socket = ok.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i(TAG, "connection stream connected")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    parse(text)?.let(onStats)
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    if (response?.code == 401 || response?.code == 403) {
                        Log.w(TAG, "connection stream unauthorized (${response.code})")
                    } else {
                        Log.w(TAG, "connection stream failed: ${t.message}")
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.i(TAG, "connection stream closed: $code")
                }
            },
        )
    }

    /** 主动断开。幂等。 */
    fun disconnect() {
        socket?.close(NORMAL_CLOSURE, "lifecycle")
        socket = null
        client?.dispatcher?.executorService?.shutdown()
        client?.connectionPool?.evictAll()
        client = null
        // 重连后首帧只记基准，避免算出巨大的假速率
        lastSumUp = -1L
        lastSumDown = -1L
        accUp = 0L
        accDown = 0L
        reportedUp = 0L
        reportedDown = 0L
    }

    /**
     * 解析 `/connections` 推送：
     * `{"downloadTotal":N,"uploadTotal":N,"connections":[{"upload":N,"download":N}, ...]}`
     *
     * 顶层 `uploadTotal`/`downloadTotal` 来自失效的 DefaultManager（恒 0），不予采信；
     * 只累加每条连接自身的 `upload`/`download`。
     */
    private fun parse(text: String): ConnectionStats? = runCatching {
        val root = JSONObject(text)
        // 内核尚未建立任何连接时 connections 可能为 null
        val array = root.optJSONArray("connections")
        val count = array?.length() ?: 0

        var sumUp = 0L
        var sumDown = 0L
        if (array != null) {
            for (i in 0 until count) {
                val c = array.optJSONObject(i) ?: continue
                sumUp += max(0L, c.optLong("upload", 0L))
                sumDown += max(0L, c.optLong("download", 0L))
            }
        }

        // 首帧只记基准，不产出速率
        if (lastSumUp < 0) {
            lastSumUp = sumUp
            lastSumDown = sumDown
            return ConnectionStats(count, TrafficSnapshot(0, 0))
        }

        // 只累加正向增量；求和回落（连接关闭）时基准保持不变，字节不丢失
        if (sumUp > lastSumUp) accUp += sumUp - lastSumUp
        if (sumDown > lastSumDown) accDown += sumDown - lastSumDown
        lastSumUp = maxOf(lastSumUp, sumUp)
        lastSumDown = maxOf(lastSumDown, sumDown)

        val deltaUp = accUp - reportedUp
        val deltaDown = accDown - reportedDown
        reportedUp = accUp
        reportedDown = accDown

        ConnectionStats(count, TrafficSnapshot(deltaUp, deltaDown))
    }.getOrNull()

    private companion object {
        const val TAG = "ConnectionMonitor"
        const val CONTROLLER_PORT = 9090
        const val NORMAL_CLOSURE = 1000
    }
}

/** 一次采样的完整结果。 */
data class ConnectionStats(
    val activeCount: Int,
    val traffic: TrafficSnapshot,
)
