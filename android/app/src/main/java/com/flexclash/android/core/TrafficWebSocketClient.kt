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
 * 通过 mihomo external-controller 的 `/traffic` WebSocket 获取实时速率。
 *
 * ## 为什么走 WebSocket 而不是内核计数器
 * 见 ADR-012：本版本下 `tunnel/statistic.DefaultManager` 在 TUN 路径恒返回 0，
 * 而 `/proc/net/dev` 被 SELinux 拒绝、`TrafficStats.getUidStats` 是 @hide、
 * `NetworkInterface.getBytesReceived` Android 根本未实现。
 * `/traffic` 是 mihomo 官方唯一的对外速率出口。
 *
 * ## 安全
 * - 监听地址由 Go 侧**强制**绑定 `127.0.0.1:9090`（见 `forceController`），
 *   配置里的值会被覆盖，外部设备无法探测；
 * - 鉴权用每次进程启动生成的随机 UUID，走 `?token=` 查询参数
 *   （mihomo 对 WebSocket 升级请求专门支持该方式，hub/route/server.go:340）；
 * - 本类**永不在日志中打印 token**。
 *
 * ## 生命周期
 * 仅在内核 RUNNING 时连接；停止或退到后台即主动断开，避免空转耗电与协程泄漏。
 */
class TrafficWebSocketClient(
    private val onSnapshot: (TrafficSnapshot) -> Unit,
    private val onClosed: () -> Unit,
) {

    private var client: OkHttpClient? = null
    private var socket: WebSocket? = null

    /** 本次进程的控制面密钥。由宿主生成并注入内核。 */
    val secret: String = UUID.randomUUID().toString()

    /** 把密钥注册进内核。必须在任何 Start / Reload 之前调用。 */
    fun registerSecret() {
        runCatching { com.flexclash.core.mobile.Mobile.setControllerSecret(secret) }
            .onFailure { Log.w(TAG, "register controller secret failed: ${it.message}") }
    }

    val isConnected: Boolean get() = socket != null

    /**
     * 建立连接。重复调用是安全的 —— 会先断开旧连接。
     *
     * @param intervalSeconds mihomo 的推送间隔；1 秒足够且开销最小。
     */
    fun connect(intervalSeconds: Int = 1) {
        disconnect()
        val ok = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket 需要长连接
            .retryOnConnectionFailure(true)
            .build()
        client = ok

        // 注意：token 绝不进日志。
        val url = "ws://127.0.0.1:$CONTROLLER_PORT/traffic" +
            "?token=$secret&interval=${intervalSeconds}s"
        val request = Request.Builder().url(url).build()

        socket = ok.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "traffic stream connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                parse(text)?.let(onSnapshot)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // 鉴权失败（401/403）说明 secret 与内核不一致，属不可恢复错误。
                if (response?.code == 401 || response?.code == 403) {
                    Log.w(TAG, "traffic stream unauthorized (${response.code}) — 检查 secret 注入")
                } else {
                    Log.w(TAG, "traffic stream failed: ${t.message}")
                }
                onClosed()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "traffic stream closed: $code")
                onClosed()
            }
        })
    }

    /** 主动断开。幂等。 */
    fun disconnect() {
        socket?.close(NORMAL_CLOSURE, "lifecycle")
        socket = null
        client?.dispatcher?.executorService?.shutdown()
        client?.connectionPool?.evictAll()
        client = null
    }

    /** 解析 `{"up":123,"down":456}`。 */
    private fun parse(text: String): TrafficSnapshot? = runCatching {
        val json = JSONObject(text)
        val up = max(0L, json.optLong("up", 0L))
        val down = max(0L, json.optLong("down", 0L))
        TrafficSnapshot(upBytesPerSecond = up, downBytesPerSecond = down)
    }.getOrNull()

    private companion object {
        const val TAG = "TrafficWsClient"
        const val CONTROLLER_PORT = 9090
        const val NORMAL_CLOSURE = 1000
    }
}