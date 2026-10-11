package com.flexclash.android.ui.model

import java.util.Locale

/**
 * 实时上下行速率快照（V1.1 预留）。
 *
 * **当前状态**：数据源尚未接入，UI 以占位形态呈现。
 *
 * **接入计划**：mihomo 的流量计数位于 `hub/executor` 的 traffic 环形统计中，
 * 官方仅通过 external-controller 的 `/traffic` WebSocket 暴露，
 * 而当前内核未启用 external-controller（无监听端口 = 少一个攻击面）。
 * 因此 V1.2 计划新增第8 个导出函数（见蓝图 ADR-010）：
 * ```go
 * // 返回自上次调用以来的上/下行字节数；宿主按秒轮询即可算出速率
 * func TrafficSince() (up int64, down int64)
 * ```
 * 届时只需实现 [TrafficProvider] 并在 HomeViewModel 中按秒轮询，
 * UI 层无需改动 —— 这正是把速率抽象成接口的原因。
 */
data class TrafficSnapshot(
    val upBytesPerSecond: Long,
    val downBytesPerSecond: Long,
)

/** 速率数据源。可插拔，便于 V1.2 接入真实内核计数而无需改动 UI。 */
fun interface TrafficProvider {
    /** 返回当前速率；返回 null 表示数据源不可用，UI 应显示占位符。 */
    fun current(): TrafficSnapshot?
}

/** 字节速率格式化为人类可读文本，如 `1.2 MB/s`。 */
fun formatRate(bytesPerSecond: Long): String = when {
    bytesPerSecond <= 0 -> "0 B/s"
    bytesPerSecond < 1024 -> "$bytesPerSecond B/s"
    bytesPerSecond < 1024 * 1024 -> String.format(Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
    bytesPerSecond < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1024.0 / 1024)
    else -> String.format(Locale.US, "%.2f GB/s", bytesPerSecond / 1024.0 / 1024 / 1024)
}
/**
 * 累计字节格式化（**不是**速率）。
 *
 * 与 [formatRate] 严格区分：连接卡上的 `upload`/`download` 是该连接建立以来的
 * **累计**字节数，若按速率渲染会误导用户（单位带 /s 但实为总量）。
 */
fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024)
    else -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
}
