package com.flexclash.android.core

import android.annotation.SuppressLint
import android.util.Log
import java.io.File

/**
 * 订阅 YAML 配置净化器（V2.0.3，ADR-024）。
 *
 * ## 为什么必须有
 *
 * 桌面端可用的机场订阅，放到 Android 上几乎必然踩两类**系统级**坑：
 *
 * **① Netlink 被 Google 封禁**
 * mihomo 的 tun 默认值是 `auto-route: true` / `auto-detect-interface: true`
 * （`config/config.go:549-550`）。机场订阅普遍自带 `tun:` 段，于是：
 * - `auto-route` 要往系统路由表注入 netlink 规则 → Android 报
 *   `netlink socket in Android is banned by Google`；
 * - `auto-detect-interface` 会把出站 socket 绑到 tun0 自身 → 回环。
 *
 * ⚠️ 宿主的 `config-vpn.yaml` 兜底**救不了这个场景**：
 * `core/mobile.go:start()` 走 `ParseWithPath(订阅) → ApplyConfig(cfg, true)`，
 * 订阅的 tun 段会完整生效。ADR-015 的「整体继承 `gen.Tun`」只发生在
 * `Reload` 路径，而 One-Tap 冷启动走 `StartWithTun` —— 那里订阅是权威。
 *
 * **② Scoped Storage 路径越权**
 * 订阅常在 `rule-providers` / `proxy-providers` / `geox-url` 里硬编码
 * `path: /sdcard/.config/...`。现代 Android 下应用无权读写该路径 →
 * `permission denied`，规则集与 ASN 数据库全部落空，
 * 表现为「策略树没节点 + 规则不生效」。
 *
 * ## 设计原则：宁可漏改，不可误伤
 *
 * 订阅里混有节点名、URL、Base64 片段，任何粗暴的全局 `replace` 都可能改坏内容。
 * 因此：
 * - **布尔开关**只在行首形如 `  auto-route: true` 的**键值位置**替换；
 * - **路径**只替换以 `/sdcard/`、`/storage/emulated/` 等**前缀开头且处于
 *   引号内**的值（YAML 路径几乎总是带引号或为独立标量）；
 * - 每条改写都记入 [Result.actions]，用户可在 logcat 里逐条核对。
 */
// 本类唯一职责就是**识别并改写**订阅里硬编码的外部存储路径，
// 因此必须字面量匹配 "/sdcard"——用 Environment.getExternalStorageDirectory()
// 既拿不到那台"配机场时用的开发机"的路径，也违背 ADR-024 的意图。
@SuppressLint("SdCardPath")
object ConfigSanitizer {

    private const val TAG = "ConfigSanitizer"

    /** 净化结果。 */
    data class Result(
        /** 净化后的 YAML 文本。 */
        val text: String,
        /** 逐条改写说明，供 [Probe] 日志与用户自查。 */
        val actions: List<String>,
        /** 原始字节数。 */
        val originalBytes: Int,
        /** 净化后字节数。 */
        val sanitizedBytes: Int,
    ) {
        val changed: Boolean get() = actions.isNotEmpty()
    }

    /**
     * 外部存储前缀 → 应用私有目录的子目录名。
     *
     * 之所以要按前缀分别映射而非一刀切：机场订阅可能写
     * `path: /sdcard/.config/...`（clash 生态惯例），也可能写
     * `path: /storage/emulated/0/Android/data/...`。两者都要落到沙盒内，
     * 但保留的相对目录不同，便于与订阅作者的原意对齐。
     */
    private val EXTERNAL_PREFIXES = listOf(
        "/sdcard",
        "/storage/emulated",
        "/storage/self/primary",
        "/mnt/sdcard",
        "/data/local/tmp",
    )

    /**
     * 需要强制为 `false` 的 tun 布尔开关。
     *
     * - `auto-route` / `auto-detect-interface`：mihomo 默认 true，Android 上必炸；
     * - `strict-route`：会额外要求严格策略路由规则，同样依赖 netlink。
     *
     * 强制 `false` 而非删除，是为了让订阅的 `tun:` 结构保持完整 ——
     * 删除键会退回 mihomo 默认值（又是 true）。
     */
    private val FORCE_FALSE_KEYS = listOf(
        "auto-route",
        "auto-detect-interface",
        "strict-route",
    )

    /**
     * 净化订阅 YAML。
     *
     * @param raw 从 HTTP 响应读到的原始文本
     * @param filesDir 应用私有目录（`context.filesDir`）
     */
    fun sanitize(raw: String, filesDir: File): Result {
        val actions = mutableListOf<String>()
        var text = raw

        // ── ① Netlink 禁令：强制布尔开关为 false ──────────────────────
        for (key in FORCE_FALSE_KEYS) {
            // 只匹配「行首 + 可选缩进 + key: true」，避免命中注释、URL 或节点名。
            val pattern = Regex(
                """^([ \t]*${Regex.escape(key)}\s*:\s*)(true|True|TRUE|yes|on)(\s*(#.*)?)$""",
                RegexOption.MULTILINE,
            )
            val hit = pattern.containsMatchIn(text)
            if (hit) {
                text = pattern.replace(text) { m -> "${m.groupValues[1]}false${m.groupValues[3]}" }
                actions += "$key → false（netlink 在 Android 被禁，必须由 VpnService 接管）"
            }
        }

        // ── ② stack 强制 gvisor ──────────────────────────────────────
        // 工程以 `-tags with_gvisor` 编译（ADR-009）。订阅若写
        // `stack: system` / `stack: mixed`，内核会走需要 netlink 的实现。
        val stackPattern = Regex("""^([ \t]*stack\s*:\s*)["']?([A-Za-z_-]+)["']?(\s*(#.*)?)$""", RegexOption.MULTILINE)
        if (stackPattern.containsMatchIn(text)) {
            val before = stackPattern.find(text)!!.groupValues[2]
            text = stackPattern.replace(text) { m -> "${m.groupValues[1]}gvisor${m.groupValues[3]}" }
            actions += "tun.stack: $before → gvisor（工程仅编译 with_gvisor，其他实现需 netlink）"
        }

        // ── ③ Scoped Storage：外部路径重写到沙�� ──────────────────────
        //
        // ★ 必须**逐行**处理并锚定「该行确实是 path 键值」。
        //
        // 第一版用全局正则直接扫全文，实测把**节点名**里的 /sdcard 也改掉了：
        //   - name: "香港节点 /sdcard/路径测试"
        // 被改写后节点名变了，而 proxy-groups 里仍引用旧名 → 内核报
        // ProxyGroup xxx: proxies[x] not found，整个订阅导入失败。
        //
        // 正确做法：只在「行首是 path: 键值」且「值以外部存储前缀开头」时改写。
        val replacedPaths = mutableListOf<String>()

        // 需要重写路径值的键：rule-providers / proxy-providers 的 path，
        // 以及 mihomo 的各类 *-path / cache-file。
        //
        // ★ 必须用原始字符串（"""..."""）。普通字符串里的 "\t" 会被当作转义制表符，
        // 而 "\\s"/"\\t" 会变成**字面反斜杠 + s/t**，正则语义完全跑偏 ——
        // 实测曾因此漏改部分 path 行（这是本项目第二次栽在正则转义上）。
        val pathKeyPattern = """(path|geodata-path|geoip-path|mmdb-path|cache-file|asn-path)"""
        val pathLinePattern = Regex(
            """^([ \t]*(?:-[ \t]+)?$pathKeyPattern[ \t]*:[ \t]*)("[^"]*"|'[^']*'|[^\s#]+)([ \t]*(?:#.*)?)$""",
            RegexOption.MULTILINE,
        )

        text = pathLinePattern.replace(text) { m ->
            val prefix = m.groupValues[1]
            val key = m.groupValues[2]
            val suffix = m.groupValues[4]
            var value = m.groupValues[3]
            val quote = when {
                value.startsWith("\"") && value.endsWith("\"") -> { value = value.trim('"'); "\"" }
                value.startsWith("'") && value.endsWith("'") -> { value = value.trim('\''); "'" }
                else -> ""
            }

            val external = EXTERNAL_PREFIXES.firstOrNull { p -> value == p || value.startsWith("$p/") }
            if (external == null) return@replace m.value // 非外部存储路径，原样保留

            // 保留订阅作者追加的子路径（如 .config/rules/geosite.dat）
            val rest = value.removePrefix(external).trimEnd('/')
            val relative = when {
                rest.startsWith("/.config") || rest.startsWith(".config") -> rest
                // `/storage/emulated/0/Android/data/<包名>/files/xxx` 只取**文件名**。
                // ★ 不能保留 `<包名>/files/` 这段：那是订阅作者机器上的目录结构，
                // 在本机不存在 →内核 fswatch 报
                // `watch .../providers/com.example/files no such file or directory`，
                // 规则集加载失败（实测踩过）。
                rest.contains("/Android/data/") -> "/providers/${value.substringAfterLast('/')}"
                key == "path" -> "/providers"
                // geodata-path 等：保留文件名放进 providers 目录
                else -> "/providers/${value.substringAfterLast('/')}"
            }.trimEnd('/')

            val target = filesDir.absolutePath + relative
            // ★ 目录必须真实存在：mihomo 用 fswatch 监听该路径，
            // 父目录不存在会直接报 no such file or directory 而加载失败。
            runCatching { File(target).parentFile?.mkdirs() }
            replacedPaths += "$value → $target"
            "$prefix$quote$target$quote$suffix"
        }
        if (replacedPaths.isNotEmpty()) {
            actions += replacedPaths.map { "path: $it（Scoped Storage 下外部存储无权限）" }
        }


        val result = Result(
            text = text,
            actions = actions,
            originalBytes = raw.toByteArray(Charsets.UTF_8).size,
            sanitizedBytes = text.toByteArray(Charsets.UTF_8).size,
        )

        // ── [Probe] 净化日志：用户可直接 grep ──────────────────────────
        if (actions.isEmpty()) {
            Log.i(TAG, "[Probe] Sanitize: 无需改写（配置本已兼容 Android）")
        } else {
            Log.i(
                TAG,
                "[Probe] Sanitize: 已改写 ${actions.size} 项 " +
                    "${result.originalBytes}B → ${result.sanitizedBytes}B",
            )
            actions.forEachIndexed { i, a -> Log.i(TAG, "[Probe]   ${i + 1}. $a") }
            Log.w(
                TAG,
                "[Probe] ★ 订阅含 Android 不兼容项（netlink /外部存储），" +
                    "若未净化会导致内核启动失败与规则库加载失败（ADR-024）",
            )
        }
        return result
    }
}
