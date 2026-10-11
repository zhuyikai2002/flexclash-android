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
 * 单条活跃连接的不可变快照（ADR-017：不可变 data class，最小化重组）。
 */
data class Connection(
    val id: String,
    val network: String,
    val host: String,
    val destination: String,
    val rule: String,
    val rulePayload: String,
    val chains: List<String>,
    val upload: Long,
    val download: Long,
    val start: String,
) {
    /** 展示用目标：优先 host（域名），回退到 IP。 */
    val target: String get() = host.ifBlank { destination }

    /** 是否走代理链（chains 里含真实节点名）。 */
    val viaProxy: Boolean get() = chains.isNotEmpty()
}

/**
 * 实时连接状态源：订阅 external-controller 的 `/connections`。
 *
 * `/connections` 每秒推送**全量**连接数组（非增量），因此：
 * - 每帧都整体替换 `StateFlow<List<Connection>>`，让 Compose 依 key 做差量刷新（ADR-017）；
 * - 解析只取 UI 需要的字段，避免把整个 JSON 传给重组层。
 */
class ConnectionWsClient(
    private val onConnections: (List<Connection>) -> Unit,
    private val onTraffic: (TrafficSnapshot) -> Unit,
) {

    private var client: OkHttpClient? = null
    private var socket: WebSocket? = null

    /** 本次进程的控制面密钥，由宿主生成并注入内核。 */
    val secret: String = UUID.randomUUID().toString()

    // 单调累加的字节基准：连接会不断新建关闭，求和值是波动的，
    // 直接做差会在连接消失时把已观测到的字节丢掉。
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
                    parse(text)?.let { (list, up, down) ->
                        onConnections(list)
                        onTraffic(TrafficSnapshot(up, down))
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    Log.w(TAG, "connection stream failed: ${t.message}")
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
        lastSumUp = -1L
        lastSumDown = -1L
        accUp = 0L
        accDown = 0L
        reportedUp = 0L
        reportedDown = 0L
    }

    /**
     * 解析 `/connections` 推送。
     * @return 连接列表与本帧的上下行增量字节；解析失败返回 null。
     */
    private fun parse(text: String): Triple<List<Connection>, Long, Long>? = runCatching {
        val root = JSONObject(text)
        val array = root.optJSONArray("connections")

        var sumUp = 0L
        var sumDown = 0L
        val result = ArrayList<Connection>(array?.length() ?: 0)

        if (array != null) {
            for (i in 0 until array.length()) {
                val c = array.optJSONObject(i) ?: continue
                val meta = c.optJSONObject("metadata")

                val up = max(0L, c.optLong("upload", 0L))
                val down = max(0L, c.optLong("download", 0L))
                sumUp += up
                sumDown += down

                val chains = ArrayList<String>(2)
                val chainsArr = c.optJSONArray("chains")
                if (chainsArr != null) {
                    for (k in 0 until chainsArr.length()) chainsArr.optString(k)?.let { chains.add(it) }
                }

                result.add(
                    Connection(
                        id = c.optString("id"),
                        network = meta?.optString("network").orEmpty(),
                        host = meta?.optString("host").orEmpty(),
                        destination = meta?.optString("destinationIP")
                            .orEmpty() + portSuffix(meta),
                        rule = c.optString("rule"),
                        rulePayload = c.optString("rulePayload"),
                        chains = chains,
                        upload = up,
                        download = down,
                        start = c.optString("start"),
                    ),
                )
            }
        }

        // 单调累加（见类注释）
        if (lastSumUp < 0) {
            lastSumUp = sumUp
            lastSumDown = sumDown
        } else {
            if (sumUp > lastSumUp) accUp += sumUp - lastSumUp
            if (sumDown > lastSumDown) accDown += sumDown - lastSumDown
            lastSumUp = maxOf(lastSumUp, sumUp)
            lastSumDown = maxOf(lastSumDown, sumDown)
        }
        val deltaUp = accUp - reportedUp
        val deltaDown = accDown - reportedDown
        reportedUp = accUp
        reportedDown = accDown

        Triple(result, deltaUp, deltaDown)
    }.getOrNull()

    private fun portSuffix(meta: JSONObject?): String {
        val port = meta?.optInt("destinationPort", 0) ?: 0
        return if (port > 0) ":$port" else ""
    }

    private companion object {
        const val TAG = "ConnectionWsClient"
        const val CONTROLLER_PORT = 9090
        const val NORMAL_CLOSURE = 1000
    }
}
