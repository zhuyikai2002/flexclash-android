package com.flexclash.android.core

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 一个节点（策略组成员）的静态信息。 */
data class ProxyNode(
    val name: String,
    val type: String,
    val alive: Boolean,
    /** 内层节点自身是否可被手动选中 —— 内嵌的子组由内核自动决策。 */
    val selectable: Boolean = true,
)

/**
 * 一个策略组（Selector / URLTest / Fallback / LoadBalance…）。
 *
 * @param now 当前选中的成员名；非 Selector 组由内核自行决策，值为空。
 */
data class ProxyGroup(
    val name: String,
    val type: String,
    val nodes: List<ProxyNode>,
    val now: String?,
) {
    /** 仅 Selector 支持手动切换 —— 与内核 `SelectAble` 判定一致。 */
    val selectable: Boolean get() = type.equals("Selector", ignoreCase = true)
}

/** 一条路由规则（`GET /rules`）。 */
data class RuleItem(
    val index: Int,
    val type: String,
    val payload: String,
    val proxy: String,
    /** 运行时累计命中次数 —— 直接反映「这条规则处理了多少流量」。 */
    val hitCount: Long,
)

/** 内核内存占用（`GET /memory`，字节）。 */
data class MemoryUsage(val inuseBytes: Long, val osLimitBytes: Long)

/** 单节点测速结果。 */
/**
 * 一条内核日志（ADR-033）。
 *
 * @param level 已归一化的小写级别（"debug" / "info" / "warn" / "error"）
 * @param text mihomo 的 payload 原文（含其自带的时间戳前缀）
 */
data class CoreLogLine(val level: String, val text: String)

sealed interface LatencyResult {
    /** 成功，`delay` 为毫秒数。 */
    data class Ok(val delay: Int) : LatencyResult

    /** 超时（控制面返回 504）。 */
    data object Timeout : LatencyResult

    /** 失败（503 / 网络异常 / 节点不通）。 */
    data class Failed(val reason: String) : LatencyResult
}

/**
 * 控制面策略树与测速客户端（ADR-019）。
 *
 * ## 数据源纠正
 * 策略组来自 **`GET /proxies`**，而非 `/providers/proxies` ——
 * 后者是「订阅 provider」列表（配置里的 `proxy-providers`），
 * 与运行时策略组是两回事，用错会拿到空列表。
 *
 * ## 测速语义
 * 失败是**常态而非异常**（节点不通就是不通），因此 504/503 被解析成
 * [LatencyResult.Timeout] / [LatencyResult.Failed] 而不是抛异常 ——
 * 否则批量测速会因一个坏节点导致整批失败。
 *
 * ## 线程模型（硬约束）
 * 所有方法都是 `suspend` 且内部 `withContext(Dispatchers.IO)`，
 * 绝不阻塞主线程。批量测速用 [Semaphore] 限流（默认 8），
 * 无上限会让中低端机同时建立几十条连接而卡死。
 *
 * ## 安全
 * 复用 [ConnectionWsClient] 注入内核的同一个 secret，
 * 走 `?token=` 查询参数（mihomo 对 HTTP 请求同样支持，见 hub/route/server.go:340 附近的鉴权中间件）。
 * **token 绝不进日志。**
 */
class ProxyClient(
    private val secretProvider: () -> String,
) {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // 测速是短请求：连接/读超时都收紧，避免坏节点拖住整批。
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            // ★ 显式放大每主机并发。默认 5 在「内存轮询 + 批量测速 + 策略树」
            // 同时发生时会被瞬间占满并饿死其余请求（实测导致 /memory 永不返回）。
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply { maxRequests = 16; maxRequestsPerHost = 16 })
            .build()
    }

    /**
     * 长连接专用客户端，进程内复用。
     *
     * 与 [http] 分开的原因：长连接不能有读超时，且不该占用 REST 的连接池
     * （否则一条永不关闭的流会饿死所有普通请求 —— ADR-016 实测踩过）。
     * 每次订阅都新建 client 会反复创建线程池；复用同一个实例后，关闭某条
     * socket 不影响其他流。
     */
    private val streamClientLazy = lazy { newStreamClient() }
    private val streamClient: OkHttpClient by streamClientLazy

    /** 批量测速的并发上限。 */
    private val gate = Semaphore(MAX_CONCURRENCY)

    /**
     * 拉取策略树。
     *
     * 响应形如 `{"proxies":{"<name>":{"name":..,"type":..,"all":[..],"now":..}}}`，
     * 其中每个策略组同时也是它自己成员列表里的一项，故需按名字去重。
     */
    suspend fun fetchProxyGroups(): List<ProxyGroup> = withContext(Dispatchers.IO) {
        val raw = get("$BASE/proxies") ?: return@withContext emptyList()
        // ★ 必须同时拉 provider：真实订阅用 proxy-providers 定义节点，
        // 这些节点只在 provider 里注册，只查 /proxies 会漏掉（ADR-021）。
        val providerNodes = fetchProviderNodes()
        parseGroupTree(raw, providerNodes)
    }

    /**
     * 拉取订阅源（`GET /providers/proxies`）中的全部节点，作为类型查表的补充。
     *
     * 失败不致命 —— 没有 provider 的配置（本地 YAML）依然可用 `/proxies` 正常渲染。
     */
    private fun fetchProviderNodes(): JSONObject = runCatching {
        val body = get("$BASE/providers/proxies")
        if (body == null) {
            // ── [Probe] Provider 监控 ──────────────────────────────────
            // 机场订阅几乎必然依赖 proxy-providers。若这里拿不到，
            // 策略树就是空的（V2.0.2 用户反馈的现象）。
            Log.w(TAG, "[Probe] /providers/proxies 为空/失败 —— " +
                "若订阅依赖 proxy-providers，节点列表将为空")
            return@runCatching JSONObject()
        }
        val providers = JSONObject(body).optJSONObject("providers")
        if (providers == null) {
            Log.w(TAG, "[Probe] /providers/proxies 无 providers 字段")
            return@runCatching JSONObject()
        }
        val merged = JSONObject()
        val names = providers.keys()
        while (names.hasNext()) {
            val key = names.next()
            val obj = providers.optJSONObject(key) ?: continue
            val arr = obj.optJSONArray("proxies")
            val count = arr?.length() ?: 0
            // 每个 provider 的加载状态（updatedAt 为空通常意味着从未成功拉取）
            Log.i(
                TAG,
                "[Probe] provider '$key' type=${obj.optString("type", "?")} " +
                    "nodes=$count vehicle=${obj.optString("vehicle", "?")} " +
                    "updatedAt=${obj.optString("updatedAt", "<never>")}",
            )
            if (count == 0) {
                Log.w(
                    TAG,
                    "[Probe] ★ provider '$key' 节点数为 0 —— " +
                        "通常是机场订阅 URL 在 provider 内再次拉取失败（鉴权/超时/被墙）",
                )
                continue
            }
            for (i in 0 until arr!!.length()) {
                val node = arr.optJSONObject(i) ?: continue
                val name = node.optString("name").takeIf { it.isNotBlank() } ?: continue
                merged.put(name, node)
            }
        }
        Log.i(TAG, "[Probe] providers 总数=${namesLength(providers)} 合并节点=${merged.length()}")
        merged
    }.getOrElse { error ->
        Log.w(TAG, "[Probe] /providers/proxies 解析异常: ${error.message}")
        JSONObject()
    }

    /**
     * 二层策略树解析（ADR-021）。
     *
     * ★ 外层判定用「**有非空 all 数组**」而非 `type` 白名单：
     * 内置的 Direct / Reject 没有 `all`，而某些 provider 条目的 type
     * 不在 Selector/URLTest/Fallback 列表里，用白名单会漏。
     *
     * ★ 内层必须**回到 map 查类型**：`all` 里只有名字，
     * 不知道类型就无法区分「组内嵌组」与「单体节点」。
     */
    private fun parseGroupTree(raw: String, providerNodes: JSONObject): List<ProxyGroup> =
        runCatching {
            val root = JSONObject(raw)
            val proxies = root.optJSONObject("proxies") ?: return emptyList()

            val groups = mutableListOf<ProxyGroup>()
            val keys = proxies.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val obj = proxies.optJSONObject(name) ?: continue
                val all = obj.optJSONArray("all") ?: continue
                if (all.length() == 0) continue

                val type = obj.optString("type", "Selector")
                val nodes = mutableListOf<ProxyNode>()
                for (i in 0 until all.length()) {
                    val memberName = all.optString(i).takeIf { it.isNotBlank() } ?: continue
                    val meta = proxies.optJSONObject(memberName) ?: providerNodes.optJSONObject(memberName)
                    nodes += ProxyNode(
                        name = memberName,
                        type = meta?.optString("type") ?: "—",
                        alive = meta?.optBoolean("alive", true) ?: true,
                        // 内嵌组（自身也有 all）由内核自动决策，不可手动切换
                        selectable = meta?.optJSONArray("all") == null,
                    )
                }
                if (nodes.isEmpty()) continue

                groups += ProxyGroup(
                    name = obj.optString("name", name),
                    type = type,
                    nodes = nodes,
                    now = obj.optString("now").takeIf { it.isNotBlank() },
                )
            }
            // ── [Probe] 策略树构成诊断 ──────────────────────────────
            // 告诉用户「到底解析出了什么」，而不是只说「没有节点」。
            val totalNodes = groups.sumOf { it.nodes.size }
            val direct = proxies.optJSONObject("DIRECT")
            val reject = proxies.optJSONObject("REJECT")
            Log.i(
                TAG,
                "[Probe] proxies 总条目=${namesLength(proxies)} 识别为组=${groups.size} " +
                    "组内节点合计=$totalNodes DIRECT=${direct != null} REJECT=${reject != null}",
            )
            groups.forEach { g ->
                Log.i(
                    TAG,
                    "[Probe]   组 '${g.name}' type=${g.type} nodes=${g.nodes.size} " +
                        "now=${g.now ?: "<none>"} " +
                        "样例节点=${g.nodes.take(3).joinToString(", ") { "${it.name}(${it.type})" }}",
                )
            }
            if (totalNodes <= 2) {
                Log.w(
                    TAG,
                    "[Probe] ★ 组内节点几乎为 0 —— 说明订阅未生效或节点都在 " +
                        "proxy-providers 里（provider 未拉到）",
                )
            }
            // GLOBAL 含全部组，放最前面更像"总览"
            groups.sortedByDescending { it.name.equals("GLOBAL", ignoreCase = true) }
        }.getOrElse { error ->
            Log.w(TAG, "parse group tree failed: ${error.message}")
            emptyList()
        }

    /** 拉取路由规则（`GET /rules`）。 */
    suspend fun fetchRules(): List<RuleItem> = withContext(Dispatchers.IO) {
        val body = get("$BASE/rules") ?: return@withContext emptyList()
        runCatching {
            val arr = JSONObject(body).optJSONArray("rules") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    add(
                        RuleItem(
                            index = r.optInt("index", i),
                            type = r.optString("type", "—"),
                            payload = r.optString("payload"),
                            proxy = r.optString("proxy", "—"),
                            hitCount = r.optLong("hitCount", 0L),
                        ),
                    )
                }
            }
        }.getOrElse { error ->
            Log.w(TAG, "parse /rules failed: ${error.message}")
            emptyList()
        }
    }

    /**
     * 对单个节点测真实延迟。
     *
     * 走 mihomo 自己的 `URLTest`：由内核经该节点发一次 HTTP 请求测往返，
     * 比在宿主侧 ping 准确得多（ping 常被 ICMP 策略挡住，且 M5 已证实不可用）。
     */
    suspend fun testLatency(nodeName: String): LatencyResult = withContext(Dispatchers.IO) {
        gate.withPermit {
            val url = "$BASE/proxies/${encode(nodeName)}/delay" +
                "?timeout=$TIMEOUT_MS&url=${encode(TEST_URL)}"
            request(url, null).toLatencyResult()
        }
    }

    /**
     * 并发测速一组节点。
     *
     * 每个节点是**独立协程**且用 [supervisorScope] 包裹 ——
     * 单个节点抛异常不会取消其余（`coroutineScope` 会，首个失败即整批中断）。
     *
     * @param onEach 每完成一个节点即回调，用于实时刷新 UI（不等待整批结束）。
     */
    suspend fun testGroupLatency(
        nodes: List<String>,
        onEach: suspend (String, LatencyResult) -> Unit,
    ): List<Pair<String, LatencyResult>> = supervisorScope {
        nodes.map { node ->
            async {
                val result = testLatency(node)
                onEach(node, result)
                node to result
            }
        }.awaitAll()
    }

    /**
     * 手动切换 Selector 的选中节点。
     *
     * `PUT /proxies/{group}`，body `{"name":"<node>"}`，成功返回 204。
     */
    suspend fun selectNode(groupName: String, nodeName: String): Boolean =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().put("name", nodeName).toString()
            val req = Request.Builder()
                .url("$BASE/proxies/${encode(groupName)}")
                .put(payload.toRequestBody(JSON_MEDIA))
                .header("Authorization", "Bearer ${secretProvider()}")
                .build()
            runCatching {
                http.newCall(req).execute().use { it.isSuccessful }
            }.getOrElse { error ->
                Log.w(TAG, "selectNode failed: ${error.message}")
                false
            }
        }

    /**
     * 订阅内核内存（`ws://127.0.0.1:9090/memory`），并自行维持连接。
     *
     * ★★ 为什么必须用 WebSocket 而不是 HTTP GET（实测踩过的坑）：
     * mihomo 的 `/memory` **不是查询端点，而是每秒 flush 一次的无限流**
     * （hub/route/server.go 的 `memory()`：内部 `for range tick.C` 永不退出）。
     * 用普通 GET 请求它，响应体**永远不会结束**，OkHttp 的 readTimeout 也救不了
     * ——因为连接始终在正常传输数据，「读超时」条件不成立。
     * 实测症状：`fetchMemory()` 永久阻塞，并把整个 OkHttp 连接池占死。
     *
     * 控制面重建（模式切换、内核重启）会让这条流断开。返回的
     * [MemoryStream] 按 500 ms → 10 s 指数退避自动重连，连接存活 ≥5 s
     * 后退避复位；[MemoryStream.close] 之后不再重连。调用方只需在生命周期
     * 结束时 close，不需要感知重连。
     */
    fun subscribeMemory(onUpdate: (MemoryUsage) -> Unit): MemoryStream =
        MemoryStream(onUpdate)

    /**
     * `/memory` 推送流的自愈订阅。
     *
     * 线程模型与 [ConnectionWsClient] 一致：OkHttp 回调线程只做调度，
     * 实际建连在 [scope] 的 IO 线程上，因此不会阻塞监听器。
     */
    inner class MemoryStream(
        private val onUpdate: (MemoryUsage) -> Unit,
    ) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var socket: WebSocket? = null
        private var reconnectJob: Job? = null
        private var backoffMs = RECONNECT_MIN_MS

        /** `onOpen` 时刻（elapsedRealtime）；0 表示当前 socket 尚未连上。 */
        @Volatile
        private var openedAtMs = 0L

        /** `true` 表示应当保持连接；[close] 之后为 `false`，迟到的回调不再重连。 */
        @Volatile
        private var wantConnected = true

        private val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                openedAtMs = SystemClock.elapsedRealtime()
                Log.i(TAG, "memory stream connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val obj = JSONObject(text)
                    onUpdate(
                        MemoryUsage(
                            inuseBytes = obj.optLong("inuse", 0L),
                            osLimitBytes = obj.optLong("oslimit", 0L),
                        ),
                    )
                }
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: okhttp3.Response?,
            ) {
                Log.w(TAG, "memory stream failed: ${t.message}")
                onLost(webSocket)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "memory stream closed: $code")
                onLost(webSocket)
            }
        }

        // Must run after `listener` is initialized: property initializers and
        // `init` blocks execute in declaration order, and openLocked() reads it.
        init {
            synchronized(this) { openLocked() }
        }

        /** 建立连接；调用方必须持有本对象监视器。 */
        private fun openLocked() {
            socket?.cancel()
            socket = null
            openedAtMs = 0L
            socket = streamClient.newWebSocket(
                Request.Builder().url("$WS_BASE/memory?token=${secretProvider()}").build(),
                listener,
            )
        }

        private fun onLost(dead: WebSocket) {
            val livedMs = openedAtMs.let {
                if (it == 0L) null else SystemClock.elapsedRealtime() - it
            }
            synchronized(this) {
                // 旧 socket 的迟到回调不得干扰已经替换它的新连接。
                if (socket !== dead && socket != null) return
                socket = null
                openedAtMs = 0L
                if (!wantConnected) return
                scheduleReconnectLocked(livedMs)
            }
        }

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
                synchronized(this@MemoryStream) {
                    if (!wantConnected || socket != null) return@launch
                    openLocked()
                }
            }
        }

        /** 主动停止订阅。幂等；之后不再重连。 */
        override fun close() {
            synchronized(this) {
                wantConnected = false
                reconnectJob?.cancel()
                reconnectJob = null
                val current = socket
                socket = null
                openedAtMs = 0L
                current?.close(NORMAL_CLOSURE, "lifecycle")
            }
            scope.cancel()
        }
    }

    /**
     * 订阅内核日志（`ws://127.0.0.1:9090/logs?level=`）（ADR-033）。
     *
     * 同样是无限流，必须走 WebSocket。
     * 帧格式：`{"type":"info"|"warning"|"error"|"debug","payload":"<时间> <级别> <内容>"}`。
     *
     * @param level 最小日志级别（`debug` < `info` < `warning` < `error`），
     *   由 mihomo 侧过滤，比客户端过滤省带宽。
     * @return 关闭句柄。
     */
    fun subscribeLogs(
        level: String,
        onLine: (CoreLogLine) -> Unit,
    ): WebSocket {
        return streamClient.newWebSocket(
            Request.Builder()
                .url("$WS_BASE/logs?level=$level&token=${secretProvider()}")
                .build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    Log.i(TAG, "log stream connected (level=$level)")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching {
                        val obj = JSONObject(text)
                        val payload = obj.optString("payload", "")
                        onLine(
                            CoreLogLine(
                                // mihomo 的 type 字段用 "warning"（单 r），UI 归一为 Warn
                                level = normalizeLevel(obj.optString("type", "info")),
                                text = payload,
                            ),
                        )
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                    Log.w(TAG, "log stream failed: ${t.message}")
                }
            },
        )
    }

    /** mihomo 用 "warning"，UI 统一用 "warn"。 */
    private fun normalizeLevel(raw: String): String = when (raw.lowercase()) {
        "warning" -> "warn"
        else -> raw.lowercase().ifEmpty { "info" }
    }

    /**
     * 流式订阅专用客户端。
     *
     * 与 [http] 分开的原因：长连接不能有读超时，且不该占用 REST 的连接池
     * （否则一条永不关闭的流会饿死所有普通请求 —— ADR-016 实测踩过）。
     */
    private fun newStreamClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // ★ 长连接，必须为 0
        .pingInterval(20, TimeUnit.SECONDS) // 心跳，避免被系统 NAT 静默断开
        .retryOnConnectionFailure(true)
        .build()

    /** 关闭连接池。内核停止时调用。 */
    fun shutdown() {
        runCatching {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
        // Only touch the long-lived client if a stream actually used it: the
        // lazy initializer must not create a thread pool just to shut it down.
        if (streamClientLazy.isInitialized()) {
            runCatching {
                streamClient.dispatcher.executorService.shutdown()
                streamClient.connectionPool.evictAll()
            }
        }
    }

    // ── 内部实现 ──

    /** 返回响应体；任何失败都返回 null（调用方据此解析为空态，不抛异常）。 */
    private fun get(url: String): String? = request(url, null)?.body

    /** 一次控制面请求的结果：状态码 + 响应体。 */
    private class Response(val code: Int, val body: String?)

    /**
     * 统一请求入口。
     *
     * 测速需要区分「超时(504)」「失败(503)」「成功」，
     * 因此不能像普通取值那样把异常状态一律压成 null —— 那会让 UI
     * 无法区分「节点很快」与「节点根本不通」。网络层异常返回 code = 0。
     */
    private fun request(url: String, body: okhttp3.RequestBody?): Response? = runCatching {
        val req = Request.Builder()
            .url(url)
            .apply { if (body != null) post(body) else get() }
            .header("Authorization", "Bearer ${secretProvider()}")
            .build()
        http.newCall(req).execute().use { resp ->
            val text = if (resp.isSuccessful) resp.body.string() else null
            if (!resp.isSuccessful && resp.code != HTTP_TIMEOUT && resp.code != HTTP_UNAVAILABLE) {
                Log.w(
                    TAG,
                    "control plane HTTP ${resp.code} for ${resp.request.url.encodedPath}",
                )
            }
            Response(resp.code, text)
        }
    }.getOrElse { error ->
        Log.w(TAG, "control plane request failed: ${error.message}")
        Response(0, null)
    }

    /** 把 HTTP 结果映射为测速语义。 */
    private fun Response?.toLatencyResult(): LatencyResult {
        if (this == null) return LatencyResult.Failed("无响应")
        return when (code) {
            HTTP_TIMEOUT -> LatencyResult.Timeout
            HTTP_UNAVAILABLE -> LatencyResult.Failed("节点不通")
            0 -> LatencyResult.Failed("控制面不可达")
            in 200..299 -> {
                val ms = body?.let {
                    runCatching { JSONObject(it).optInt("delay") }.getOrNull()
                }
                if (ms != null && ms > 0) {
                    LatencyResult.Ok(ms)
                } else {
                    LatencyResult.Failed("响应异常")
                }
            }
            else -> LatencyResult.Failed("HTTP $code")
        }
    }

    /**
     * 节点名可能含中文、空格、`/`、`#` 等 —— 必须百分号编码，
     * 否则 `香港节点/01` 这类名字会让 URL 结构错乱、请求打到错误路由。
     */
    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private fun namesLength(obj: JSONObject): Int {
        var n = 0
        val k = obj.keys()
        while (k.hasNext()) { k.next(); n++ }
        return n
    }

    private companion object {
        const val TAG = "ProxyClient"
        const val BASE = "http://127.0.0.1:9090"

        const val NORMAL_CLOSURE = 1000

        /** 重连退避下限 / 上限（与 [ConnectionWsClient] 对齐）。 */
        const val RECONNECT_MIN_MS = 500L
        const val RECONNECT_MAX_MS = 10_000L

        /** 连接存活超过该时长，下一次重连从退避下限重新开始。 */
        const val STABLE_SESSION_MS = 5_000L

        /** WebSocket 基址（控制面仅监听环回）。 */
        const val WS_BASE = "ws://127.0.0.1:9090"
        const val TIMEOUT_MS = 5000

        const val MAX_CONCURRENCY = 8

        /** mihomo 约定的测速超时状态码（见 hub/route/proxies.go getProxyDelay）。 */
        const val HTTP_TIMEOUT = 504

        /** 测速失败 / 节点不通。 */
        const val HTTP_UNAVAILABLE = 503

        /**
         * 测速目标 URL。用 Google 的 204 探针 —— 响应体为空但状态码确定，
         * 延迟测量只关心往返时间，因此比下载大文件更稳定。
         */
        const val TEST_URL = "http://www.gstatic.com/generate_204"

        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
