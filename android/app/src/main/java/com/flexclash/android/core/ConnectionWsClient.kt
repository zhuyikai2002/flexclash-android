package com.flexclash.android.core

import android.os.SystemClock
import android.util.Log
import com.flexclash.android.ui.model.TrafficSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 *
 * 断线自愈：`connect()` 之后，`onFailure` / `onClosed` 都会按指数退避
 * （500 ms → 10 s）自动重连，直到 `disconnect()`；存活 ≥5 s 的连接会把
 * 退避复位到最小值。策略与桌面 `core/ingest.rs` 一致。是否应该连接完全由
 * [wantConnected] 决定 —— 内核停止或应用退到后台时 CoreBridge 会调用
 * `disconnect()`，因此不会在后台空转重连。
 */
class ConnectionWsClient(
    private val onConnections: (List<Connection>) -> Unit,
    private val onTraffic: (TrafficSnapshot) -> Unit,
) {

    /**
     * One client for the whole process.
     *
     * This used to be built inside `connect()` and shut down in `disconnect()`,
     * so every foreground/background cycle allocated a new dispatcher and
     * thread pool only to tear it down again. The client is stateless with
     * respect to the socket; only [socket] changes per connection.
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var socket: WebSocket? = null

    /** 重连调度器的作用域；由 CoreBridge 持有，生命周期与进程一致。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * `connect()` 置 true，`disconnect()` 置 false。它既表示“应该保持连接”，
     * 也是唯一允许安排重连的闸门：主动断开（内核停止 / 退到后台）后，
     * 迟到的 onFailure 不得再拉起新连接。
     */
    @Volatile
    private var wantConnected = false

    private var reconnectJob: Job? = null
    private var backoffMs = RECONNECT_MIN_MS

    /** `onOpen` 时刻（elapsedRealtime）；0 表示当前 socket 尚未连上。 */
    @Volatile
    private var openedAtMs = 0L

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

    /** 建立连接并保持。重复调用安全 —— 会替换现有连接并取消待执行的重连。 */
    @Synchronized
    fun connect() {
        wantConnected = true
        reconnectJob?.cancel()
        reconnectJob = null
        backoffMs = RECONNECT_MIN_MS
        openSocketLocked()
    }

    /**
     * 建 socket 并挂上监听器。调用方必须持有本对象监视器。
     *
     * 计数器在每次（重）连时重置：内核重启后 `/connections` 的累计字节会
     * 从 0 重新开始，沿用旧基准会让速率停在最后一帧，直到新值反超旧值。
     */
    private fun openSocketLocked() {
        socket?.cancel()
        socket = null
        resetRateCounters()
        openedAtMs = 0L

        val url = "ws://127.0.0.1:$CONTROLLER_PORT/connections?token=$secret"
        socket = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openedAtMs = SystemClock.elapsedRealtime()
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
                    onSocketLost(webSocket)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.i(TAG, "connection stream closed: $code")
                    onSocketLost(webSocket)
                }
            },
        )
    }

    /** 主动断开并停止重连。幂等。 */
    @Synchronized
    fun disconnect() {
        wantConnected = false
        reconnectJob?.cancel()
        reconnectJob = null
        backoffMs = RECONNECT_MIN_MS
        openedAtMs = 0L

        val current = socket
        socket = null
        current?.close(NORMAL_CLOSURE, "lifecycle")
        // Drop idle sockets from the shared pool; the WebSocket itself is
        // already upgraded and not pooled, so the client stays usable.
        // Guarded so an idle disconnect never creates the lazy client.
        if (current != null) client.connectionPool.evictAll()
        resetRateCounters()
    }

    /**
     * 单个 socket 丢失后的统一入口。
     *
     * - 只有当前 socket 的事件可以清空字段：旧 socket 的迟到回调不得影响
     *   新建立的连接；
     * - 只有 [wantConnected] 为 true 时才安排重连（主动断开不重连）；
     * - 存活 ≥ [STABLE_SESSION_MS] 的连接视为健康，退避复位；
     *   否则指数翻倍（`interval` 语义与桌面 ingest 一致）。
     */
    private fun onSocketLost(dead: WebSocket) {
        val livedMs = openedAtMs.let {
            if (it == 0L) null else SystemClock.elapsedRealtime() - it
        }

        synchronized(this) {
            // A late callback from a replaced socket must not disturb the
            // connection that replaced it. `socket == null` still counts as
            // "this one died", because it may be cleared just before a
            // replacement is assigned.
            if (socket !== dead && socket != null) return
            socket = null
            openedAtMs = 0L
            if (!wantConnected) return
            scheduleReconnectLocked(livedMs)
        }
    }

    /**
     * 安排一次重连。调用方必须持有本对象监视器。
     *
     * 退避的翻倍放在这里而不是 [onSocketLost]：同一 socket 的重复事件在
     * job 已排队时会直接被丢弃，退避不会被翻倍两次。
     */
    private fun scheduleReconnectLocked(livedMs: Long?) {
        if (socket != null) return
        if (reconnectJob?.isActive == true) return

        backoffMs = if (livedMs != null && livedMs >= STABLE_SESSION_MS) {
            RECONNECT_MIN_MS
        } else {
            (backoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)
        }

        val waitMs = backoffMs
        reconnectJob = scope.launch {
            delay(waitMs)
            synchronized(this@ConnectionWsClient) {
                if (!wantConnected || socket != null) return@launch
                openSocketLocked()
            }
        }
    }

    /** 重置帧间字节基准。调用方持有监视器或处于 socket 丢失回调中。 */
    private fun resetRateCounters() {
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

        /** 重连退避下限 / 上限（与桌面 `core/ingest.rs` 对齐）。 */
        const val RECONNECT_MIN_MS = 500L
        const val RECONNECT_MAX_MS = 10_000L

        /** 连接存活超过该时长，下一次重连从退避下限重新开始。 */
        const val STABLE_SESSION_MS = 5_000L
    }
}
