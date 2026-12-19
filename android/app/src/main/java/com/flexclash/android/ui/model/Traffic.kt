package com.flexclash.android.ui.model

import java.util.Locale

/**
 * 实时上下行速率快照。
 *
 * 数据源：[com.flexclash.android.core.ConnectionWsClient] 订阅
 * `/connections` 时对相邻两帧的累计字节求差，经
 * [com.flexclash.android.core.CoreBridge.traffic] 暴露给 UI。
 * 内核未运行、或应用退到后台时该流为 null，UI 显示占位符。
 */
data class TrafficSnapshot(
    val upBytesPerSecond: Long,
    val downBytesPerSecond: Long,
)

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
