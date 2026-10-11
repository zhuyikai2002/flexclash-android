package com.flexclash.android.core

import android.content.Context
import android.util.Log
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

        // ── 1. 下载到临时文件 ──────────────────────────────────────────
        val downloaded = runCatching { download(context, url, tmp) }.getOrElse { error ->
            tmp.delete()
            Log.w(TAG, "download failed from $safeUrl: ${error.message}")
            return Outcome.Failure("下载失败：${error.message ?: "网络错误"}")
        }

        if (downloaded <= 0) {
            tmp.delete()
            return Outcome.Failure("订阅内容为空")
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
                return Outcome.Failure("配置落盘失败")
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
        return Outcome.Success(record)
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

            // ── [Probe]/净化：Android 兼容性改写（netlink + Scoped Storage）──
            val rawText = String(raw, Charsets.UTF_8)
            val sanitized = ConfigSanitizer.sanitize(rawText, context.filesDir)

            dest.outputStream().use { it.write(sanitized.text.toByteArray(Charsets.UTF_8)) }
            return sanitized.sanitizedBytes.toLong()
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