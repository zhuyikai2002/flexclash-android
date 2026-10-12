package com.flexclash.android.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * 配置档（订阅 / 本地配置）的导入器 —— 蓝图 ADR-010。
 *
 * ## 职责切分
 * 网络抓取放在宿主（Kotlin）而非 Go：TLS、UA 伪装、重定向、缓存策略都属宿主关注点，
 * 而**配置是否合法**只有 `config.Parse` 说了算，故校验与生效交给内核。
 *
 * ## 事务性流程（任一步失败都不留半成品）
 * ```
 *  1. 下载 → profiles/<uuid>.yaml.tmp      （临时后缀，kernel 永远不会看到半个文件）
 *  2. Reload(tmp)  校验并生效              （Go 侧先 ParseWithPath，失败则内核原样不动）
 *  3. 原子 rename → profiles/<uuid>.yaml   （tmp 与 final 同目录，rename 是原子操作）
 *  4. Reload(final) 指向最终路径           （内容等价、幂等；避免后续按旧路径回读失败）
 * ```
 * 第 4 步不是多余：第 2 步生效的是 tmp 路径，若只 rename 而不重载，
 * 内核后续若按该路径回读就会踩空。
 *
 * ## 安全
 * - 订阅 URL 的 query 常含鉴权 token，**任何日志都必须脱敏**（见 [redact]）。
 * - 配置落在 `filesDir`（internal storage），不开 WORLD_READABLE。
 */
object ProfileImporter {

    private const val TAG = "ProfileImporter"
    private const val DIR = "profiles"
    private const val MAX_BYTES = 8 * 1024 * 1024

    /**
     * 导入阶段（ADR-026）。
     *
     * 不暴露百分比：订阅服务多为 chunked 传输，`Content-Length` 不可靠，
     * 伪造进度比不给数字更糟。环形指示器 + 阶段文案更诚实。
     */
    sealed interface ImportState {
        data object Idle : ImportState
        /** 正在下载（仅 URL 通道）。 */
        data class Downloading(val host: String) : ImportState
        /** 正在净化 + 内核校验。 */
        data object Processing : ImportState
        data class Done(val name: String) : ImportState
        data class Failed(val reason: String) : ImportState
    }

    private val _importState = MutableStateFlow<ImportState>(ImportState.Idle)

    /** 导入进度，供 UI 订阅（ADR-026）。 */
    val importState: StateFlow<ImportState> = _importState.asStateFlow()

    /** 导入结果。 */
    sealed interface Outcome {
        data class Success(val profile: ProfileRecord) : Outcome
        data class Failure(val reason: String) : Outcome
    }

    /** 落盘的配置档元信息。 */
    data class ProfileRecord(
        val id: String,
        val name: String,
        val originUrl: String,
        val fileName: String,
        val updatedAtMillis: Long,
    )

    private fun profilesDir(context: Context): File =
        File(context.filesDir, DIR).apply { if (!exists()) mkdirs() }

    /**
     * 脱敏：只保留 scheme 与 host，丢弃 path/query/fragment。
     * 订阅链接的 token 几乎都在 query 里，绝不能进日志。
     */
    fun redact(rawUrl: String): String = runCatching {
        val u = URL(rawUrl)
        "${u.protocol}://${u.host}"
    }.getOrElse { "<invalid-url>" }

    /**
     * 执行一次订阅导入。可挂起，需在后台线程调用（[import] 内部已用 IO 调度器）。
     */
    /**
     * ★ 唯一落盘出口：净化 → 写文件（ADR-026）。
     *
     * **所有**外部配置来源（URL 订阅 / 本地文件 / 手写文本）都必须经此函数，
     * 否则就会留下一条「未净化」的旁路 —— 而本地文件同样可能含
     * `/sdcard/` 路径与 `auto-route: true`。
     *
     * @return 净化后的字节数（用于 `downloaded` 统计）
     */
    private fun sanitizeAndWrite(context: Context, raw: String, dest: File): Long {
        // ★★ ADR-028：空内容拦截 —— 三通道唯一出口的最后一道闸。
        //
        // SAF 在权限/URI 状态异常时，`openInputStream` 可能返回空流或直接抛异常，
        // 产出一份 0 字节内容。若直接落盘，内核会 `ParseWithPath` 出一个
        // **结构完整但字段全空**的配置 → `cfg.General == nil`
        // → `StartWithTun panic: nil pointer dereference`（ADR-028）。
        //
        // 注意：只有「空白/空内容」在这里拦截；**语法错误不在此拦**，
        // 交给内核 Reload 回传原因，保持三条通道的错误语义一致。
        if (raw.isBlank()) {
            Log.w(TAG, "[Probe] 空配置被拦截（${raw.length} 字符），未落盘")
            CoreBridge.appendHostLog("WARN", "配置内容为空，未导入")
            error("导入失败：配置内容为空或无法读取文件")
        }

        _importState.value = ImportState.Processing
        val sanitized = ConfigSanitizer.sanitize(raw, context.filesDir)
        val bytes = sanitized.text.toByteArray(Charsets.UTF_8)
        dest.outputStream().use { it.write(bytes) }
        return bytes.size.toLong()
    }

    /** 失败并上报状态 —— 失败路径必须走它，否则 Loading 永不消失。 */
    private fun fail(reason: String): Outcome =
        Outcome.Failure(reason).also { report(it) }

    /** 完成/失败时统一上报状态，供 UI 收起 Loading 并弹 Toast。 */
    private fun report(outcome: Outcome) {
        _importState.value = when (outcome) {
            is Outcome.Success -> ImportState.Done(outcome.profile.name)
            is Outcome.Failure -> ImportState.Failed(outcome.reason)
        }
    }

    /**
     * 从本地文件导入（ADR-026）。
     *
     * 用 `ContentResolver` 读取 —— SAF 返回的是 `content://` URI，
     * 不能用 `File(path)`（沙盒限制下也拿不到真实路径）。
     */
    suspend fun importLocal(
        context: Context,
        uri: android.net.Uri,
        name: String,
    ): Outcome = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val dir = profilesDir(context)
        val tmp = File(dir, "$id.yaml.tmp")
        val target = File(dir, "$id.yaml")

        _importState.value = ImportState.Downloading(uri.lastPathSegment ?: "本地文件")
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(16 * 1024)
                val out = java.io.ByteArrayOutputStream(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_BYTES) error("文件超过 ${MAX_BYTES / 1024 / 1024}MB 上限")
                    out.write(buffer, 0, read)
                }
                if (total == 0L) error("文件内容为空")
                String(out.toByteArray(), Charsets.UTF_8)
            }
        }.getOrNull()
        if (raw == null) {
            tmp.delete()
            probe("本地文件读取失败：uri=${uri.scheme}")
            val outcome = Outcome.Failure("无法读取所选文件")
            report(outcome)
            return@withContext outcome
        }

        // ★ 铁律：本地文件同样必须过净化网关。
        val bytes = runCatching { sanitizeAndWrite(context, raw, tmp) }.getOrElse { error ->
            tmp.delete()
            val outcome = Outcome.Failure("写入失败：${error.message}")
            report(outcome)
            return@withContext outcome
        }

        val outcome = finish(id, name.ifBlank { "本地配置" }, uri.toString(), tmp, target, bytes)
        report(outcome)
        outcome
    }

    /**
     * 导入手写配置文本（ADR-026）。
     *
     * 不做 YAML 语法预校验 —— 与 URL 通道保持同一错误路径：
     * 语法错误由内核 Reload 拒绝并回传原因，避免两套校验逻辑。
     */
    suspend fun importManual(
        context: Context,
        name: String,
        yaml: String,
    ): Outcome = withContext(Dispatchers.IO) {
        if (yaml.isBlank()) {
            val outcome = Outcome.Failure("配置内容为空")
            report(outcome)
            return@withContext outcome
        }
        val id = UUID.randomUUID().toString()
        val dir = profilesDir(context)
        val tmp = File(dir, "$id.yaml.tmp")
        val target = File(dir, "$id.yaml")

        // ★ 同理，手写文本必须过净化网关（用户可能粘贴含违规项的旧配置）。
        val bytes = runCatching { sanitizeAndWrite(context, yaml, tmp) }.getOrElse { error ->
            tmp.delete()
            val outcome = Outcome.Failure("写入失败：${error.message}")
            report(outcome)
            return@withContext outcome
        }

        val outcome = finish(id, name.ifBlank { "手写配置" }, "manual", tmp, target, bytes)
        report(outcome)
        outcome
    }

    /**
     * 校验 → 原子重命名 → 指向最终路径（三通道共用的收尾）。
     *
     * 抽出来是为了让三条通道的失败语义完全一致：
     * 校验失败一律**删除临时文件**，绝不留半成品。
     */
    private suspend fun finish(
        id: String,
        name: String,
        originUrl: String,
        tmp: File,
        target: File,
        bytes: Long,
    ): Outcome {
        val reloadError = CoreBridge.reload(tmp.absolutePath)
        if (reloadError != null) {
            tmp.delete()
            Log.w(TAG, "validation reload rejected: $reloadError")
            return fail("配置校验失败：$reloadError")
        }
        val renamed = runCatching { tmp.renameTo(target) }.getOrDefault(false)
        if (!renamed) {
            val copied = runCatching { tmp.copyTo(target, overwrite = true) }.isSuccess
            tmp.delete()
            if (!copied) return Outcome.Failure("配置落盘失败")
        }
        CoreBridge.reload(target.absolutePath)
        probe("落盘完成：$bytes bytes（已净化，ADR-024/026）")
        val record = ProfileRecord(
            id = id,
            name = name,
            originUrl = originUrl,
            fileName = target.name,
            updatedAtMillis = System.currentTimeMillis(),
        )
        Log.i(TAG, "profile imported: ${record.name} ($bytes bytes)")
        return Outcome.Success(record)
    }

    suspend fun import(
        context: Context,
        url: String,
        name: String,
    ): Outcome {
        val safeUrl = redact(url)
        val id = UUID.randomUUID().toString()
        val dir = profilesDir(context)
        val tmp = File(dir, "$id.yaml.tmp")
        val target = File(dir, "$id.yaml")

        Log.i(TAG, "downloading subscription from $safeUrl")
        _importState.value = ImportState.Downloading(safeUrl)

        // ── 1. 下载到临时文件 ──────────────────────────────────────────
        val downloaded = runCatching { download(context, url, tmp) }.getOrElse { error ->
            tmp.delete()
            Log.w(TAG, "download failed from $safeUrl: ${error.message}")
            return fail("下载失败：${error.message ?: "网络错误"}")
        }

        if (downloaded <= 0) {
            tmp.delete()
            return fail("订阅内容为空")
        }

        // ── 2. 内核校验并生效（失败则内核保持原配置）──────────────────
        val reloadError = CoreBridge.reload(tmp.absolutePath)
        if (reloadError != null) {
            tmp.delete()
            Log.w(TAG, "validation reload rejected $safeUrl: $reloadError")
            return Outcome.Failure("配置校验失败：$reloadError")
        }

        // ── 3. 原子重命名（与目标同目录，rename 为原子操作）──────────
        val renamed = runCatching { tmp.renameTo(target) }.getOrDefault(false)
        if (!renamed) {
            // 极少数文件系统不支持 rename，退化为拷贝；此时删除 tmp 保证无残留。
            val copied = runCatching { tmp.copyTo(target, overwrite = true) }.isSuccess
            tmp.delete()
            if (!copied) {
                return fail("配置落盘失败")
            }
        }

        // ── 4. 让内核指向最终路径（内容等价、幂等）────────────────────
        CoreBridge.reload(target.absolutePath)

        val record = ProfileRecord(
            id = id,
            name = name.ifBlank { safeUrl },
            originUrl = url,
            fileName = target.name,
            updatedAtMillis = System.currentTimeMillis(),
        )
        probe("落盘完成：$downloaded bytes（已净化，ADR-024）")
        Log.i(TAG, "subscription imported: ${record.name} ($downloaded bytes)")
        return Outcome.Success(record).also { report(it) }
    }

    /** 把已下载的文件切换为当前生效配置（用于点击列表项切换）。 */
    suspend fun activate(context: Context, record: ProfileRecord): Outcome {
        val file = File(profilesDir(context), record.fileName)
        if (!file.exists()) {
            return Outcome.Failure("配置文件已丢失，请重新导入")
        }
        val error = CoreBridge.reload(file.absolutePath)
        return if (error == null) {
            Outcome.Success(record)
        } else {
            Outcome.Failure("切换失败：$error")
        }
    }

    private fun download(context: Context, url: String, dest: File): Long {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            // 订阅服务普遍校验 UA，缺失时直接返回 403
            setRequestProperty("User-Agent", CLASH_UA)
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = connection.responseCode

            // ── [Probe] 订阅下载层诊断 ────────────────────────────────────
            // 目的：识别「机场返回的是 YAML 还是 Base64 节点串」——
            // 这是订阅节点为空的头号原因，且从 UI 上完全看不出来。
            probe("HTTP status=$code")
            probe("Content-Type=${connection.contentType ?: "<null>"}")
            probe("Content-Length=${connection.contentLength}")
            probe("final-URL=${redact(connection.url.toString())}")
            // ────────────────────────────────────────────────────────────

            if (code !in 200..299) {
                // 订阅服务失败时常常把原因写在 body 里，一并抓出来（脱敏后）。
                runCatching { connection.errorStream?.use { it.readBytes() } }
                    .getOrNull()
                    ?.toString(Charsets.ISO_8859_1)
                    ?.take(200)
                    ?.let { probe("error-body(200)=${it.replace(Regex("[^\\x20-\\x7e]"), ".")}") }
                error("HTTP $code")
            }

            // ★ V2.0.3（ADR-024）：先读入内存，净化后再落盘。
            //
            // 净化必须发生在「写盘之前」——落盘的文件就是内核随后 ParseWithPath
            // 的唯一输入，若先落盘再改写，中途失败会留下未净化的危险配置。
            // 订阅体积上限 8MB，全量驻留内存完全可接受。
            val raw = connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                val out = java.io.ByteArrayOutputStream(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_BYTES) error("订阅超过 ${MAX_BYTES / 1024 / 1024}MB 上限")
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }

            val head = String(raw, 0, minOf(raw.size, 200), Charsets.UTF_8)
            probePayload(head)

            // ★ 净化在此统一发生 —— 所有通道必须经此出口（ADR-026）。
            return sanitizeAndWrite(context, String(raw, Charsets.UTF_8), dest)
        } finally {
            connection.disconnect()
        }
    }

    // ── [Probe] 诊断探针 ────────────────────────────────────────────────
    // 统一前缀 `[Probe]`，用户直接 `adb logcat | grep Probe` 即可捞全。

    private fun probe(msg: String) {
        Log.i(TAG, "[Probe] $msg")
    }

    /**
     * 打印并判定下载内容的格式。
     *
     * 判定要点（用户拿到日志即可自行判断）：
     * - 以 `proxies:` / `proxy-groups:` / `proxy-providers:` 开头 → 标准 Clash YAML
     * - 以 `ey` 开头且整体是 Base64 → **机场返回的是 Base64 节点串，未解码**
     * - 以 `vmess://` / `ss://` / `trojan://` 开头 → 单节点链接列表
     */
    private fun probePayload(head: String) {
        val sample = head.take(200)
        // 非 ASCII 字符替换成 '.'，避免日志被控制字符污染
        val safe = sample.replace(Regex("[^\\x20-\\x7e\\n\\r\\t]"), ".")
        probe("payload(200)=$safe")

        val hasProxies = sample.contains("proxies:")
        val hasGroups = sample.contains("proxy-groups:")
        val hasProviders = sample.contains("proxy-providers:")
        val isBase64 = sample.trimStart().startsWith("ey")
        val looksYaml = sample.trimStart().startsWith("mixed-port") ||
            sample.trimStart().startsWith("port:") ||
            hasProxies || hasGroups || hasProviders

        probe(
            "flags: proxies=$hasProxies groups=$hasGroups " +
                "providers=$hasProviders base64=$isBase64 looksYaml=$looksYaml",
        )
        when {
            isBase64 -> probe(
                "VERDICT=★ 订阅返回的是 Base64 编码串，未解码 —— " +
                    "内核无法解析，需在宿主侧先解码为 YAML",
            )
            !looksYaml -> probe("VERDICT=★ 既非 YAML 也非 Base64，内容格式异常")
            hasProviders -> probe("VERDICT=依赖 proxy-providers，节点需从 /providers/proxies 拉取")
            else -> probe("VERDICT=标准 Clash YAML")
        }
    }

    private const val CLASH_UA =
        "clash.meta/v1.19.32 android"
}