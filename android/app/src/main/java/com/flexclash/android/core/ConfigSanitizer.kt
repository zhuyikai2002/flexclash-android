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
     * 相对路径前缀（ADR-029）。
     *
     * V2.2.2 新增：真实用户配置里 14 个 rule-provider 全写成 `./rules/xxx.mrs`。
     * [EXTERNAL_PREFIXES] 只覆盖**绝对路径**，相对路径一律放行 →
     * `http` 类型 provider 会把下载结果写到内核工作目录下的 `./rules/`，
     * 而该目录**在 Android 沙盒里并不存在** → fswatch 报
     * `no such file or directory` → **规则集静默缺失**。
     *
     * 「静默缺失」比崩溃更危险：程序不报错，但分流行为不对，
     * 用户只会觉得「代理时好时坏」。
     *
     * 判定范围刻意保守：只处理明确以 `./` 或 `rules/` 开头的相对路径，
     * 避免误伤 url 与其他自由文本（已用 JVM 离线验证：
     * `url: ./x.txt`、`- name: "节点 ./rules/x"` 均不命中）。
     */
    private val RELATIVE_PREFIXES = listOf(
        "./rules/",
        "./providers/",
        "./proxy-providers/",
        "rules/",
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
        // ★ ADR-032：这一条曾长期缺席，直接导致真机 TUN 起不来。
        // 上游 server.go:437-443 强校验 AutoRedirect 必须配 AutoRoute，
        // 而我们为了绕开 netlink 禁令把 auto-route 强制成了 false ——
        // 两个改动叠加 ⇒ `auto-route is required by auto-redirect`。
        // auto-redirect 依赖 netlink/nftables，Android 上本就无法工作。
        "auto-redirect",
        "auto-detect-interface",
        "strict-route",
    )

    /**
     * 需要**区别对待**的键的日志文案（ADR-032）。
     *
     * `auto-redirect` 与 `auto-route` 都要置false，但**原因不同**：
     * - auto-route：netlink 在 Android 被 Google 封禁；
     * - auto-redirect：与 auto-route 的强校验冲突，留着会让 TUN 完全起不来。
     *
     * 混用文案会让人以为只是「netlink 被禁」，看不出「不修就完全不能用」。
     */
    private val FALSE_REASONS = mapOf(
        "auto-redirect" to "与 auto-route 强校验冲突（server.go:441），" +
            "且依赖 netlink/nftables，Android 下必须禁用",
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
                // ADR-032：不同键给不同理由，避免把「强校验冲突」误读成「netlink 禁令」
                val reason = FALSE_REASONS[key]
                    ?: "netlink 在 Android 被禁，必须由 VpnService 接管"
                actions += "$key → false（$reason）"
            }
        }

        // ── ② stack 强制 gvisor ──────────────────────────────────────
        // 工程以 `-tags with_gvisor` 编译（ADR-009）。订阅若写
        // `stack: system` / `stack: mixed`，内核会走需要 netlink 的实现。
        val stackPattern = Regex("""^([ \t]*stack\s*:\s*)["']?([A-Za-z_-]+)["']?(\s*(#.*)?)$""", RegexOption.MULTILINE)
        stackPattern.find(text)?.let { hit ->
            val before = hit.groupValues[2]
            // ★ 已经是 gvisor 就**不要报改写** —— 「gvisor → gvisor」会让人
            // 误以为配置被动了，也会污染「已改写 N 项」的计数。
            if (!before.equals("gvisor", ignoreCase = true)) {
                text = stackPattern.replace(text) { m -> "${m.groupValues[1]}gvisor${m.groupValues[3]}" }
                actions += "tun.stack: $before → gvisor（工程仅编译 with_gvisor，其他实现需 netlink）"
            }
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
        // ★★ V2.0.4（ADR-025）：**不再锚定行首**。
        //
        // V2.0.3 用 `^([ \t]*(?:-[ \t]+)?path…` 逐行匹配，实测漏网两类真实写法：
        //   ① YAML 流式 map：`- {name: xx, path: /sdcard/rules/a.yaml}`
        //      —— path 不在行首，整行被跳过；
        //   ② 同一行多个键值：`proxy-providers: {x: {path: /sdcard/...}}`
        // 改为「键名 + 可选引号 + 冒号 + 空白」的**上下文匹配**，
        // 用 `(?<![\w-])` 排除更长标识符（如 `geodata-path` 的 `path` 部分
        // 会被 `\w` 前缀挡住，避免重复匹配），既覆盖流式写法又不误伤节点名。
        //
        // ★ 必须用原始字符串（"""..."""）：普通字符串里的 "\t" 会变成
        // 字面反斜杠+t，正则语义完全跑偏（本项目已栽过一次）。
        // ★★ 组号必须用**非捕获组** (?:...) 写键名！
        //
        // V2.0.4 初版把键名写成捕获组 `(path|...)` 再整体套括号，
        // 导致组号右移：Kotlin 侧读 groupValues[2] 拿到的是**键名 'path'**
        // 而不是路径值 → 外部前缀判定永远失败 → 所有 path 改写全部失效
        // （实测日志里path 改写从 6 项掉到 0 项，用户报告的
        //「/sdcard 路径未被净化」正是这个 bug）。
        val pathKeyPattern =
            """(?<![\w-])(?:path|geodata-path|geoip-path|mmdb-path|cache-file|asn-path|override)"""
        // 分组：1=前缀(key:)  2=整值(含引号)  3=行尾注释
        //
        // 前置断言 `(?m)(?<![#/])` 排除注释行（`# path: /sdcard/...`），
        // 同时不锚定行首 —— 这样 YAML 流式map
        //（`- {name: x, path: /sdcard/...}`）也能命中。
        val pathLinePattern = Regex(
            // ★★ 前缀**只捕获 key: 本身，绝不含任何前导空白** ★★
            //
            // 本轮连踩两次：先是用 `\s*` 把「上一行换行 + 下一行缩进」一起吞进
            // group(1)，改写后 `behavior: domain` 与 `path:` 黏成一行，mihomo 报
            // `line 49: mapping values are not allowed`；改成 `[ \t]*` 后缩进又被
            // 吃掉，`path:` 变成顶格 → `did not find expected key`。
            // 两次都是「改写结果看起来正常，只有结构坏了」，靠肉眼无法发现 ——
            // 最终靠**JVM 等价复现 + mihomo 同款 yaml 解析器逐行验证**才定位。
            //
            // 正确形态：前缀 = `key:`（不含空白），行首缩进由replace 原样保留。
            //
            // 这是本轮最隐蔽的 bug：前缀用 `\s*` 会把「上一行末尾的换行 +下一行
            // 缩进」一起吃进 group(1)，替换时原样写回 → `behavior: domain` 与
            // `path:` 被黏成同一行 → mihomo 报
            //   `yaml: line 49: mapping values are not allowed in this context`
            // 且整个订阅导入失败。用 JVM 等价复现 + 逐行打印才定位到，
            // 因为肉眼看「改写结果」完全正常（只有换行没了）。
            """($pathKeyPattern[ \t]*:[ \t]*)("(?:[^"\n]*)"|'(?:[^'\n]*)'|(?:[^\s,#}]+))([ \t]*(?:#[^\n]*)?)"""
        )

        text = pathLinePattern.replace(text) { m ->
            val prefix = m.groupValues[1]
            val suffix = m.groupValues[3]
            // ★ 取 group(2)（整值），**不能**取 group(3)/… ——
            // 键名已改为非捕获组，组号才稳定。
            var value = m.groupValues[2]
            // ★ 引号剥离必须**容错**：正则的引号分支要求成对，
            // 但裸值分支（`[^\s,#}]+`）可能匹配到「以引号开头却不以引号结尾」
            // 的残缺形态。若只剥起始符号，落盘配置就会带上多余的引号
            // ——实测产生 `path: /data/.../single.yaml'`，
            // 该行仍被 YAML 解析成含引号的非法值，
            // 导致 **line 49 mapping values are not allowed**、整个订阅导入失败。
            val quote = when {
                value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") -> {
                    value = value.substring(1, value.length - 1); "\""
                }
                value.length >= 2 && value.startsWith("'") && value.endsWith("'") -> {
                    value = value.substring(1, value.length - 1); "'"
                }
                // 单侧引号：剥掉孤立的那个，不把它写回配置
                value.length >= 1 && (value.startsWith("\"") || value.startsWith("'")) -> {
                    value = value.substring(1); ""
                }
                value.endsWith("\"") || value.endsWith("'") -> {
                    value = value.dropLast(1); ""
                }
                else -> ""
            }

            val external = EXTERNAL_PREFIXES.firstOrNull { p -> value == p || value.startsWith("$p/") }
            // ★ ADR-029：相对路径也要兜底 —— `./rules/x.mrs` 在沙盒里无处可落。
            // 只取**文件名**落进 providers/，丢弃相对目录前缀，
            // 因为「作者机器上的相对目录」在本机必然不存在。
            val isRelative = external == null &&
                RELATIVE_PREFIXES.any { p -> value.startsWith(p) }
            if (external == null && !isRelative) return@replace m.value // 无需改写

            val relative = if (external == null) {
                // 相对路径：一律按文件名落进 providers/（ADR-029）
                "/providers/${value.substringAfterLast('/')}"
            } else {
                // 保留订阅作者追加的子路径（如 .config/rules/geosite.dat）
                val rest = value.removePrefix(external).trimEnd('/')
                when {
                    rest.startsWith("/.config") || rest.startsWith(".config") -> rest
                    // `/storage/emulated/0/Android/data/<包名>/files/x.yaml` 只取**文件名**。
                    // ★ 不能保留 `<包名>/files/` 那段（订阅作者的机器目录，本机不存在）
                    // → mihomo fswatch 报 no such file or directory，规则集加载失败。
                    else -> "/providers/${value.substringAfterLast('/')}"
                }.trimEnd('/')
            }

            val target = filesDir.absolutePath + relative
            // ★ 父目录必须真实存在：mihomo 用 fswatch 监听该路径，
            // 目录不存在会直接报 no such file or directory 而加载失败。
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
