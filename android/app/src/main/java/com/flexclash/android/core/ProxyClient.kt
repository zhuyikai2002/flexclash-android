package com.flexclash.android.core

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 一个节点（策略组成员）的静态信息。 */
data class ProxyNode(
    val name: String,
    val type: String,
    val alive: Boolean,
) {
    /** 该节点本身是否可被手动选中（Selector 才有意义）。 */
    val selectable: Boolean get() = true
}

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

/** 单节点测速结果。 */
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
            .build()
    }

    /** 批量测速的并发上限。 */
    private val gate = Semaphore(MAX_CONCURRENCY)

    /**
     * 拉取策略树。
     *
     * 响应形如 `{"proxies":{"<name>":{"name":..,"type":..,"all":[..],"now":..}}}`，
     * 其中每个策略组同时也是它自己成员列表里的一项，故需按名字去重。
     */
    suspend fun fetchProxyGroups(): List<ProxyGroup> = withContext(Dispatchers.IO) {
        val body = get("$BASE/proxies") ?: return@withContext emptyList()
        runCatching {
            val root = JSONObject(body)
            val proxies = root.optJSONObject("proxies") ?: return@runCatching emptyList()

            val groups = mutableListOf<ProxyGroup>()
            val names = proxies.keys()
            while (names.hasNext()) {
                val name = names.next()
                val obj = proxies.optJSONObject(name) ?: continue

                // 「有成员」即策略组；单个节点没有 all 字段。
                val all = obj.optJSONArray("all") ?: continue

                val type = obj.optString("type", "Selector")
                val nodes = mutableListOf<ProxyNode>()
                for (i in 0 until all.length()) {
                    val memberName = all.optString(i).takeIf { it.isNotBlank() } ?: continue
                    // 成员自身也可能是组（GLOBAL 里套着 PROXY），此处只取名字与类型。
                    val memberObj = proxies.optJSONObject(memberName)
                    nodes += ProxyNode(
                        name = memberName,
                        type = memberObj?.optString("type") ?: type,
                        alive = memberObj?.optBoolean("alive", true) ?: true,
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
            // GLOBAL 通常排在最后且包含全部组，UI 上放最前面更像「总览」。
            groups.sortedByDescending { it.name.equals("GLOBAL", ignoreCase = true) }
        }.getOrElse { error ->
            Log.w(TAG, "parse /proxies failed: ${error.message}")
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

    /** 关闭连接池。内核停止时调用。 */
    fun shutdown() {
        runCatching {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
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

    private companion object {
        const val TAG = "ProxyClient"
        const val BASE = "http://127.0.0.1:9090"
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
