package com.flexclash.android.core

import android.util.Log
import com.flexclash.android.ui.model.TrafficSnapshot
import com.flexclash.android.ui.model.TrafficProvider
import com.flexclash.core.mobile.Mobile

/**
 * 速率数据源。
 *
 * ## 候选方案实测结论（2026-10-10，API 36 模拟器 / mihomo v1.19.32 / cmfa 标签）
 *
 * 流量确实穿过隧道 —— 内核日志可见 `[TCP] 198.18.0.1 --> 10.0.2.2:8899 using DIRECT`，
 * 且从 adb 侧观测到 tun0 计数从 5 KB 涨到 1.6 MB。
 * 但**应用进程内**取不到这些字节数，四条路径逐一被证伪：
 *
 * | 方案 | 结论 |
 * |---|---|
 * | mihomo `tunnel/statistic.DefaultManager.Total()` | 恒返回 0（本构建的 TUN 路径未喂入该计数器） |
 * | 读 `/proc/net/dev` | SELinux 拒绝：`EACCES (Permission denied)` |
 * | `TrafficStats.getUidStats(uid)` | SDK 隐藏 API（@hide），应用不可调用 |
 * | `NetworkInterface.getBytesReceived()` | Android stub 完全未实现该方法（javap 验证为 0 个） |
 *
 * ## 当前策略
 * 保留内核计数器作为唯一数据源。若 mihomo 后续版本修复了 TUN 路径的统计喂入，
 * 本类无需改动即可恢复显示。
 * 若必须在当前版本取值，唯一可靠路径是启用 external-controller 订阅 `/traffic`
 * WebSocket —— 但那会新增监听端口，与「少一个攻击面」的安全基线冲突，
 * 故列为待决项而非默认开启。
 *
 * 语义：本类**无状态**，只报告累计字节；差值与时间基准由 CoreBridge 计算
 * （延续 ADR-011「时间基准留在宿主」的决策）。
 */
class TrafficCounter {

    private var lastRx = -1L
    private var lastTx = -1L

    /** 返回自上次采样以来的 (下行, 上行) 字节增量。 */
    fun delta(): Pair<Long, Long>? {
        val (rx, tx) = runCatching {
            // gomobile 不支持多返回值，故拆为两次单值读取
            Mobile.queryTrafficDown() to Mobile.queryTrafficUp()
        }.getOrElse { error ->
            Log.w(TAG, "read traffic counters failed: ${error.message}")
            return null
        }

        // 首帧只记录基准，避免出现一个巨大的假速率
        if (lastRx < 0) {
            lastRx = rx
            lastTx = tx
            return 0L to 0L
        }

        val deltaRx = (rx - lastRx).coerceAtLeast(0L)
        val deltaTx = (tx - lastTx).coerceAtLeast(0L)
        lastRx = rx
        lastTx = tx
        return deltaRx to deltaTx
    }

    /** 复位基准（内核重启 / 模式切换后调用，避免跨模式累积出假速率）。 */
    fun reset() {
        lastRx = -1L
        lastTx = -1L
    }

    private companion object {
        const val TAG = "TrafficCounter"
    }
}

/** 适配为 UI 层的 [TrafficProvider]（供预览/测试；App 实际走 CoreBridge）。 */
class UidTrafficProvider(
    private val counter: TrafficCounter = TrafficCounter(),
) : TrafficProvider {
    override fun current(): TrafficSnapshot? {
        val (down, up) = counter.delta() ?: return null
        return TrafficSnapshot(upBytesPerSecond = up, downBytesPerSecond = down)
    }
}
