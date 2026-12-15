package top.nephari.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * ★★ 生视频（`video_gen` 工具）的执行引擎 — 2026-12-05
 *
 * 这里只管**三步流程**：提交 → 轮询 → 下载落盘。
 * 各家的路径/字段/状态词差异全部在 [VideoApi]（`data/VideoApi.kt`），本文件不认识任何一家。
 *
 * 纪律（沿用生图那套，别放松）：
 *   · 按用户自己配的连接走；`Connection.videoApi` 空 ⇒ 按 Base URL 自动推断
 *   · 参数回退：供应商 400 点名不认某字段（duration / resolution / ratio…）⇒ 去掉重发，最多 2 次
 *     （只对**顶层字段**有效；百炼那种嵌在 parameters 里的不去动它 —— 宁可不重发，也不瞎删）
 *   · **不重试**网络/5xx/429（视频按条计费，静默重试 = 偷偷花钱）
 *   · key 只进 Authorization 头；✗ 不写日志、✗ 不拼进提示串
 *   · 落盘 `filesDir/gen/<yyyyMMdd-HHmmss>-<4位hex>.<ext>`；ext 按**文件头**定（ftyp=mp4 / matroska=webm）
 *   · 轮询有**总时限**（默认 3 分钟）；超时如实报 + 给任务 id（别让人以为可以无脑重提）
 */
object VideoGenClient {

    /** 默认提交路径（老的 xAI 形状；新代码按协议走 [videoSubmitPath]） */
    const val DEFAULT_PATH = "/videos/generations"

    /** 单支视频上限（超过不落盘，如实说） */
    const val MAX_BYTES = 128L * 1024 * 1024

    /** 轮询间隔 / 总时限（常见几十秒；3 分钟是"还没好就是异常"的界线） */
    const val POLL_INTERVAL_MS = 4_000L
    const val POLL_TIMEOUT_MS = 180_000L

    /** 默认时长（秒） */
    const val DEFAULT_DURATION = 6

    /**
     * 视频目标：连接 + 模型 + 生效协议 + 附加查询参数。
     * ★ `apiKey` 只进 Authorization 头，✗ 不进 toString。
     */
    data class Target(
        val modelId: String,
        val baseUrl: String,
        val apiKey: String,
        /** 本次真正要 POST 的 URL（baseUrl + 协议路径 + 附加参数） */
        val submitUrl: String,
        val vendor: String,
        val api: VideoApi,
        /** 附加查询参数（`GroupId=xxx&foo=bar`；MiniMax 老接口要 GroupId） */
        val query: String = "",
        val proxy: String = "",
        val headers: String = "",
    ) {
        override fun toString(): String =
            "Target(modelId=$modelId, api=${api.name}, submitUrl=$submitUrl, vendor=$vendor, " +
                "apiKey=" + (if (apiKey.isBlank()) "空" else "已设(******)") + ")"
    }

    sealed interface Result {
        data class Ok(
            val file: File,
            val vendor: String,
            val modelId: String,
            val api: VideoApi,
            val notices: List<String>,
            val mime: String,
            val waitedMs: Long,
            val requestId: String = "",
        ) : Result

        data class Fail(val message: String) : Result
    }

    // ==================== ① 解析「用哪个视频模型 / 哪套协议」 ====================

    fun resolveTarget(): Pair<Target?, String> {
        val ref = runCatching { ModelStore.refOf(SlotRole.VIDEO) }.getOrNull()
        val conn = ref?.let { runCatching { ModelStore.connection(it.connectionId) }.getOrNull() }
        if (ref == null || conn == null) {
            return null to (
                "还没配视频模型 —— 请到「设置 → 媒体 → 视频模型」里选一个。" +
                    "（连接里可以选接口规范：方舟 Seedance / 百炼 Wan / 智谱 / MiniMax / Vidu / 可灵 / xAI 等）"
                )
        }
        return targetFrom(conn, ref.modelId) to ""
    }

    /** `Connection` + model_id → [Target]（纯映射：不读 Prefs、不联网） */
    internal fun targetFrom(conn: Connection, modelId: String): Target {
        val api = effectiveVideoApi(conn.videoApi, conn.baseUrl)
        val query = mediaQueryOf(conn.mediaParams)
        return Target(
            modelId = modelId.trim(),
            baseUrl = conn.baseUrl.trim().trimEnd('/'),
            apiKey = conn.apiKey,
            submitUrl = joinUrlPath(conn.baseUrl, videoSubmitPath(api, conn.apiPath)) + appendQuery(query),
            vendor = conn.vendorDisplay,
            api = api,
            query = query,
            proxy = conn.proxy,
            headers = conn.headers,
        )
    }

    // ==================== ② 跑一次任务 ====================

    /**
     * @param durationSec 时长（秒；会按协议白名单归一，null ⇒ 不带）
     * @param ratio       画面比例（`16:9`；空/auto ⇒ 不带）
     * @param resolution  清晰度档（`720p` / `1080p`；空 ⇒ 不带）
     */
    fun generate(
        prompt: String,
        durationSec: Int?,
        ratio: String?,
        resolution: String?,
        target: Target,
    ): Result {
        val started = System.currentTimeMillis()
        val notices = ArrayList<String>()
        val client = newClient(target)
        val api = target.api
        val dur = normalizeDurationSec(api, durationSec)

        // ---------- ① 提交 ----------
        val dropped = LinkedHashSet<String>()
        var body = videoSubmitBody(api, target.modelId, prompt, dur, ratio, resolution)
        var resp = call(client, "POST", target.submitUrl, target, body.toString())
        while (!resp.ok) {
            val field = fallbackFieldToDrop(resp.code, resp.body, body, dropped) ?: break
            dropped.add(field)
            notices.add(fallbackNotice(field, resp.code, resp.body))
            // 回退只处理顶层字段（百炼的 parameters 是嵌套的，宁可不删）
            body.remove(field)
            resp = call(client, "POST", target.submitUrl, target, body.toString())
        }
        if (!resp.ok) {
            val why = if (resp.code == 0) resp.body else "HTTP ${resp.code}：${resp.body.take(400)}"
            return Result.Fail("提交失败，供应商没接任务（$why）｜★ 没重试、没有第二枪 ✗")
        }

        val sub = parseVideoSubmit(api, resp.body)
        if (sub is VideoSubmit.Fail) return Result.Fail(sub.reason)
        val ok = sub as VideoSubmit.Ok
        var videoUrl = ok.videoUrl.trim()
        val requestId = ok.requestId.trim()

        // ---------- ② 轮询 ----------
        var polls = 0
        if (videoUrl.isBlank()) {
            if (requestId.isBlank()) {
                return Result.Fail("供应商既没给任务 id 也没给视频地址｜原文：${resp.body.take(400)}")
            }
            val pollUrl = videoPollUrl(api, target.baseUrl, requestId, target.query)
            var waited = 0L
            var lastProgress = -1
            var terminal = false
            while (waited < POLL_TIMEOUT_MS) {
                try {
                    Thread.sleep(POLL_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return Result.Fail("生成被中断（任务 $requestId 仍在跑，别重复提交）")
                }
                waited += POLL_INTERVAL_MS
                polls++
                val r = call(client, "GET", pollUrl, target, null)
                if (!r.ok) {
                    if (r.code in 400..499) {
                        return Result.Fail("查询任务失败（HTTP ${r.code}：${r.body.take(300)}）｜任务=$requestId")
                    }
                    continue
                }
                when (val p = parseVideoPoll(api, r.body)) {
                    is VideoPollResult.Done -> {
                        terminal = true
                        videoUrl = p.url
                        if (videoUrl.isBlank()) {
                            // 两家「done 但地址要二次取」：OpenAI 走 /content，MiniMax 老 v1 走 /files/retrieve
                            videoUrl = resolveSecondHop(client, target, requestId, p.fileId, notices)
                        }
                        break
                    }
                    is VideoPollResult.Failed -> return Result.Fail("生成失败：${p.why}｜任务=$requestId")
                    is VideoPollResult.Pending -> if (p.progress >= 0 && p.progress != lastProgress) lastProgress = p.progress
                }
            }
            if (!terminal || videoUrl.isBlank()) {
                if (terminal) {
                    return Result.Fail("任务标记完成，但拿不到视频地址｜任务=$requestId（到供应商控制台看一眼）")
                }
                return Result.Fail(
                    "等了 ${POLL_TIMEOUT_MS / 1000} 秒还没出结果（轮询 $polls 次，最后进度 $lastProgress%）。" +
                        "任务 $requestId 可能还在跑，**别重复提交**（会再花一次钱）；过几分钟再试。"
                )
            }
            notices.add("轮询 $polls 次拿到结果（约 ${(System.currentTimeMillis() - started) / 1000} 秒）")
        } else {
            notices.add("供应商在提交响应里直接给了视频地址（没轮询）")
        }

        // ---------- ③ 下载 + 落盘 ----------
        val got = download(client, videoUrl)
        if (got.bytes == null) {
            return Result.Fail("拿到了视频地址但下载失败：${got.why}｜URL=$videoUrl")
        }
        if (got.bytes.isEmpty()) return Result.Fail("供应商返回了 0 字节的视频")

        val sniffed = sniffVideoExt(got.bytes)
        val declared = extFromVideoMime(got.mime)
        if (sniffed != null && declared != null && sniffed != declared) {
            notices.add("响应类型是 ${got.mime}，但文件头是 $sniffed ⇒ 以文件头为准（存成 .$sniffed）")
        }
        if (sniffed == null && declared == null) {
            notices.add("认不出容器类型 ⇒ 按 .mp4 兜底")
        }
        val dir = genDir() ?: return Result.Fail("App 上下文未就绪（拿不到 filesDir）⇒ 存不下视频")
        val f = File(dir, genFileName(System.currentTimeMillis(), (0..0xFFFF).random(), sniffed ?: declared ?: "mp4"))
        return try {
            f.writeBytes(got.bytes)
            Result.Ok(
                file = f,
                vendor = target.vendor,
                modelId = target.modelId,
                api = api,
                notices = notices,
                mime = got.mime.ifBlank { mimeFromVideoExt(f.extension) },
                waitedMs = System.currentTimeMillis() - started,
                requestId = requestId,
            )
        } catch (e: Exception) {
            Result.Fail("写文件失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 第二跳（协议差异里唯一需要额外网络的两种）：
     *   · MiniMax 老 v1：轮询只给 `file_id`，再 `GET {base}/files/retrieve?file_id=…` 换 `download_url`
     *   ⋯ 其余各家 done 时就给了带签名的成品地址，不需要第二跳。
     */
    private fun resolveSecondHop(
        client: OkHttpClient,
        target: Target,
        requestId: String,
        fileId: String,
        notices: ArrayList<String>,
    ): String {
        return when {
            target.api == VideoApi.MINIMAX && fileId.isNotBlank() -> {
                val url = joinUrlPath(target.baseUrl, "/files/retrieve") +
                    "?file_id=" + urlEnc(fileId) + (if (target.query.isBlank()) "" else "&" + target.query)
                val r = call(client, "GET", url, target, null)
                if (!r.ok) return ""
                val root = runCatching { JSONObject(r.body) }.getOrNull() ?: return ""
                val dl = root.optJSONObject("file")?.optString("download_url").orEmpty()
                if (dl.isNotBlank()) notices.add("MiniMax 老接口：用 file_id 换了下载地址")
                dl
            }
            else -> ""
        }
    }

    private fun urlEnc(s: String): String = java.net.URLEncoder.encode(s.trim(), "UTF-8")

    private fun genDir(): File? {
        val ctx = top.nephari.NephariApp.appContext() ?: return null
        return File(ctx.filesDir, "gen").apply { if (!exists()) mkdirs() }
    }

    private class HttpOut(val code: Int, val body: String, val ok: Boolean)

    private fun newClient(target: Target): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .apply { proxyOf(target.proxy)?.let { proxy(it) } }
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun call(
        client: OkHttpClient,
        method: String,
        url: String,
        target: Target,
        json: String?,
    ): HttpOut {
        val b = Request.Builder().url(url)
        val auth = videoAuthHeader(target.api, target.apiKey)
        if (auth.isNotBlank()) b.addHeader("Authorization", auth)
        videoExtraHeaders(target.api).forEach { (k, v) -> b.addHeader(k, v) }
        headerPairs(target.headers).forEach { (k, v) -> b.addHeader(k, v) }
        if (json != null) {
            b.addHeader("Content-Type", "application/json")
            b.method(method, json.toRequestBody(jsonType))
        } else {
            b.method(method, null)
        }
        val req = b.build()
        return runCatching {
            client.newCall(req).execute().use { r ->
                HttpOut(r.code, r.body.string(), r.isSuccessful)
            }
        }.getOrElse { e ->
            HttpOut(0, "连接失败：${e.javaClass.simpleName} " + (e.message.orEmpty().take(120)), false)
        }
    }

    private class Download(val bytes: ByteArray?, val why: String, val mime: String = "")

    private fun download(client: OkHttpClient, url: String): Download = runCatching {
        val b = Request.Builder().url(url).get()
        client.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) return@use Download(null, "HTTP ${r.code}")
            val mime = r.header("Content-Type").orEmpty().substringBefore(';').trim()
            val len = r.body.contentLength()
            if (len > MAX_BYTES) return@use Download(null, "文件太大（${len / 1024 / 1024}MB）", mime)
            val bytes = r.body.bytes()
            Download(if (bytes.size > MAX_BYTES) null else bytes, if (bytes.size > MAX_BYTES) "文件太大" else "", mime)
        }
    }.getOrElse { e -> Download(null, e.javaClass.simpleName + " " + e.message.orEmpty().take(120)) }

    private fun proxyOf(raw: String): java.net.Proxy? {
        val t = raw.trim()
        if (t.isEmpty() || !t.contains(':')) return null
        return runCatching {
            val host = t.substringBeforeLast(':').trim()
            val port = t.substringAfterLast(':').trim().toInt()
            if (host.isEmpty() || port !in 1..65535) null
            else java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(host, port))
        }.getOrNull()
    }

    private fun headerPairs(raw: String): List<Pair<String, String>> = raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.contains(':') }
        .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
        .filter { (k, v) ->
            v.isNotEmpty() && k.isNotEmpty() &&
                !k.equals("Authorization", true) && !k.equals("Content-Type", true)
        }
        .toList()
}

// ==================== 附加参数的解析 / 文件类型（纯函数） ====================

/**
 * `Connection.mediaParams`（一行一个 `k=v` 或直接 `k=v&k2=v2`）→ 查询串。
 * ★ 只做拼接，不做校验；值里的 `& =` 请自己编码（这是给「GroupId=123」这类简单参数用的）。
 */
internal fun mediaQueryOf(raw: String): String = raw.lineSequence()
    .flatMap { it.split('&').asSequence() }
    .map { it.trim().removePrefix("?") }
    .filter { it.isNotEmpty() && it.contains('=') }
    .joinToString("&")

/** 文件头嗅探（mp4 / mov / webm-mkv）；认不出 ⇒ null */
internal fun sniffVideoExt(bytes: ByteArray): String? {
    if (bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp") {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII)
        return if (brand == "qt  ") "mov" else "mp4"
    }
    if (bytes.size >= 4 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
        bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
    ) return "webm"
    return null
}

/** mime → 视频扩展名（不认识 ⇒ null） */
internal fun extFromVideoMime(mime: String): String? =
    when (mime.trim().lowercase().substringBefore(';').trim()) {
        "video/mp4", "video/x-m4v" -> "mp4"
        "video/quicktime" -> "mov"
        "video/webm" -> "webm"
        "video/x-matroska" -> "mkv"
        else -> null
    }

/** 扩展名 → mime */
internal fun mimeFromVideoExt(ext: String): String = when (ext.trim().lowercase()) {
    "mov" -> "video/quicktime"
    "webm" -> "video/webm"
    "mkv" -> "video/x-matroska"
    else -> "video/mp4"
}
