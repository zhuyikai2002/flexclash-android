package com.flexclash.android.core

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 策略树与测速状态的统一分发层（ADR-019）。
 *
 * ## 为什么延迟结果用独立的 `Map<String, Int>` 而不是塞进 [ProxyGroup]
 * 测速是**逐个完成**的：一次批量测速中，每返回一个结果就刷新一次 UI。
 * 若把 delay 放进 ProxyGroup，则每完成一个节点都要重建整个策略树对象，
 * 所有组、所有行都会重组 —— 一个 20 节点的组会产生 20 次全树重组。
 * 拆成独立 Map 后，只有持有该 key 的那一行重组（ADR-017 同源考量）。
 *
 * ## 线程模型
 * 所有网络调用下沉到 [ProxyClient]（内部 `Dispatchers.IO`），
 * 本类只在 [scope] 里做状态编排，不做任何阻塞操作。
 */
class ProxyController(
    private val client: ProxyClient,
) {
    /**
     * 底层 [ProxyClient]（ADR-033）。
     *
     * 供需要**自行管理生命周期**的订阅使用 —— 本类内部的订阅
     * （策略树、测速、内存）都随内核启停自动收放；但内核日志这种
     * 「只在某个页面可见时才需要」的流，句柄必须由页面侧持有与关闭，
     * 不能塞进本类（否则离开页面仍会继续收日志，白耗电与内存）。
     */
    val rawClient: ProxyClient get() = client

    /** 独立于应用生命周期的作用域：测速不应因某个界面销毁而中断。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _groups = MutableStateFlow<List<ProxyGroup>>(emptyList())

    /** 策略树。空列表表示尚未加载或内核未运行。 */
    val groups: StateFlow<List<ProxyGroup>> = _groups.asStateFlow()

    private val _delays = MutableStateFlow<Map<String, Int>>(emptyMap())

    /**
     * 节点名 → 延迟毫秒。
     *
     * 约定：不存在于 map 中 = 未测速；`[TIMEOUT]` = 超时或不可达。
     */
    val delays: StateFlow<Map<String, Int>> = _delays.asStateFlow()

    private val _testing = MutableStateFlow<Set<String>>(emptySet())

    /** 正在测速的节点名集合，驱动 UI 上的进度指示。 */
    val testing: StateFlow<Set<String>> = _testing.asStateFlow()

    private val _rules = MutableStateFlow<List<RuleItem>>(emptyList())

    /** 路由规则（`GET /rules`）。 */
    val rules: StateFlow<List<RuleItem>> = _rules.asStateFlow()

    private val _memory = MutableStateFlow(MemoryUsage(0L, 0L))

    /** 内存订阅句柄；非 null 表示正在订阅。 */
    private var memorySocket: okhttp3.WebSocket? = null

    /** 内核内存占用（`GET /memory`）。 */
    val memory: StateFlow<MemoryUsage> = _memory.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)

    /** 一次性提示文案（切换失败等），UI 消费后调用 [consumeMessage] 清空。 */
    val message: StateFlow<String?> = _message.asStateFlow()

    private var loaded = false

    /**
     * 拉取策略树。仅在内核运行时调用。
     *
     * @param force 已加载过且非强制时跳过，避免频繁刷新。
     */
    fun refresh(force: Boolean = false) {
        if (loaded && !force) return
        scope.launch {
            val list = client.fetchProxyGroups()
            // ★ 只有拿到非空结果才覆盖并置位 loaded。
            // 失败时保留上一次的策略树，避免"控制面瞬时不可用 → UI 闪空 → 永不恢复"。
            if (list.isNotEmpty()) {
                _groups.value = list
                loaded = true
            }
            Log.i(TAG, "proxy groups loaded: ${list.size}")
            // 规则与内存随策略树一并拉取（同一控制面，避免额外往返）
            _rules.value = client.fetchRules()
        }
    }

    /** 内核停止或配置切换后必须重置，否则会一直显示上一次的策略树。 */
    fun invalidate() {
        loaded = false
        _groups.value = emptyList()
        _delays.value = emptyMap()
        _testing.value = emptySet()
        _rules.value = emptyList()
        unsubscribeMemory()
    }

    /**
     * 订阅内核内存（首页看板数据源）。
     *
     * ★ 用 WebSocket 而非 HTTP 轮询：`/memory` 是每秒推送的**无限流**，
     * 普通的 GET 请求永远不会返回（详见 [ProxyClient.subscribeMemory]）。
     *
     * 内核重启或模式切换后控制面会重建，需重新订阅 —— 由调用方在
     * 控制面可用时再次调用本方法。
     */
    fun subscribeMemory() {
        if (memorySocket != null) return
        memorySocket = client.subscribeMemory { usage ->
            _memory.value = usage
        }
    }

    fun unsubscribeMemory() {
        memorySocket?.close(NORMAL_CLOSURE, "lifecycle")
        memorySocket = null
        _memory.value = MemoryUsage(0L, 0L)
    }

    /**
     * 并发测速一组节点。
     *
     * 逐个回调实时更新 `_delays`，因此用户能看到延迟数字**一个一个跳出来**，
     * 而不是等整批结束后一次性刷新。
     */
    fun testGroup(group: ProxyGroup) {
        val targets = group.nodes.map { it.name }
        if (targets.isEmpty()) return

        _testing.value = _testing.value + targets
        scope.launch {
            try {
                client.testGroupLatency(targets) { node, result ->
                    val ms = when (result) {
                        is LatencyResult.Ok -> result.delay
                        else -> TIMEOUT
                    }
                    _delays.value = _delays.value + (node to ms)
                    _testing.value = _testing.value - node
                }
            } finally {
                _testing.value = _testing.value - targets.toSet()
            }
        }
    }

    /**
     * 手动切换节点。
     *
     * 采用**乐观更新**：先改本地 `now` 让 UI 立即响应，
     * 请求失败再回滚并提示。内核往返有网络延迟，等响应才更新会显得"点了没反应"。
     */
    fun select(group: ProxyGroup, nodeName: String) {
        if (!group.selectable) {
            _message.value = "「${group.name}」是 ${group.type} 组，由内核自动选择"
            return
        }
        if (group.now == nodeName) return

        val previous = group.now
        _groups.value = _groups.value.map {
            if (it.name == group.name) it.copy(now = nodeName) else it
        }

        scope.launch {
            val ok = client.selectNode(group.name, nodeName)
            if (ok) {
                Log.i(TAG, "selected ${group.name} -> $nodeName")
            } else {
                // 回滚
                _groups.value = _groups.value.map {
                    if (it.name == group.name) it.copy(now = previous) else it
                }
                _message.value = "切换「$nodeName」失败"
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun shutdown() {
        unsubscribeMemory()
        client.shutdown()
    }

    companion object {
        private const val TAG = "ProxyController"

        /** 延迟值约定：代表超时或不可达。 */
        const val TIMEOUT = -1

        private const val NORMAL_CLOSURE = 1000
    }
}
