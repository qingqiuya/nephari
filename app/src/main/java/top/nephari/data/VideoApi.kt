package top.nephari.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * ★★ 视频接口规范（多厂家）— 2026-12-05
 *
 * 为什么要有这一层：视频生成**没有统一协议**。各家都是「提交拿任务 id → 轮询 → 拿 URL」，
 * 但字段名/路径/状态词全不一样（而且视频是异步的，错一个字段就是白花钱）。
 * 所以把「协议差异」全收进这个文件，`VideoGenClient` 只做一件事：按协议提交 → 轮询 → 下载。
 *
 * 已覆盖（都按官方文档/实测口径写）：
 *   · xAI Grok Imagine   POST /videos/generations → GET /videos/{id}（status done + video.url）
 *   HuggingFace 那种 relay 也常按这个形状（GENERIC 兜底）
 *   · 火山方舟 Seedance   POST /contents/generations/tasks → GET /contents/generations/tasks/{id}
 *   · 阿里百炼 Wan        POST /services/aigc/video-generation/video-synthesis（X-DashScope-Async: enable）
 *                        → GET /tasks/{id}（output.task_status / output.video_url）
 *   · 智谱 CogVideoX     POST /videos/generations → GET /async-result/{id}（task_status SUCCESS）
 *   · MiniMax 海螺        POST /video_generation → GET /query/video_generation/{id}
 *                        （新 v2 回 task.content.url；老 v1 回 file_id ⇒ 再 /files/retrieve）
 *   · Vidu               POST /ent/v2/text2video → GET /ent/v2/tasks/{id}/creations（state success）
 *   · 可灵 Kling          POST /v1/videos/text2video → GET /v1/videos/text2video/{id}（data.task_status）
 *                        ⚠️ 官方要 ak/sk 签 JWT；这版只支持**中转站用 Bearer key**（自家 key 填进来会被拒）
 *
 * 口径：
 *   · `Connection.videoApi` 可为空 = 按 Base URL **自动推断**（见 [inferVideoApi]）；也能在媒体页手动覆盖
 *   · 路径填法（Base URL）：方舟填到 `/api/v3`、百炼 `/api/v1`、智谱 `/api/paas/v4`、MiniMax `/v1`、
 *     Vidu/可灵填域名、OpenAI/xAI 填 `/v1`
 *   · 时长/分辨率/比例**按各家白名单归一**（[normalizeDurationSec] 等）—— 少撞 400，少花冤枉钱
 *   · 纯函数（不联网、不碰 Android），单测直接打
 */
enum class VideoApi(val label: String, val hint: String) {
    AUTO("自动（按 Base URL 推断）", "不用选，除非推错"),
    XAI("xAI Grok Imagine", "grok-imagine-video-*"),
    ARK("火山方舟 Seedance", "doubao-seedance-*"),
    DASHSCOPE("阿里百炼 Wan", "wan*-t2v / wanx*"),
    ZHIPU("智谱 CogVideoX", "cogvideox-*"),
    MINIMAX("MiniMax 海螺", "MiniMax-Hailuo-* / video-01"),
    VIDU("Vidu", "viduq* / vidu2.*"),
    KLING("可灵 Kling（仅 Bearer 中转）", "kling-v*"),
    GENERIC("通用（xAI 形状）", "任何 OpenAI 兼容的视频中转"),
}

/** 按 Base URL 推断协议（认不出 ⇒ [VideoApi.GENERIC]） */
fun inferVideoApi(baseUrl: String): VideoApi {
    val host = runCatching { java.net.URI(baseUrl.trim()).host ?: "" }.getOrDefault("").lowercase()
    return when {
        host.endsWith("x.ai") -> VideoApi.XAI
        host.contains("volces.com") || host.contains("volcengine") -> VideoApi.ARK
        host.contains("dashscope") || host.contains("maas.aliyuncs.com") -> VideoApi.DASHSCOPE
        host.endsWith("bigmodel.cn") -> VideoApi.ZHIPU
        host.contains("minimax") -> VideoApi.MINIMAX
        host.contains("vidu.cn") || host.contains("vidu.com") -> VideoApi.VIDU
        host.contains("klingai.com") -> VideoApi.KLING
        else -> VideoApi.GENERIC
    }
}

/** 生效协议：手动指定优先，空 ⇒ 自动推断 */
fun effectiveVideoApi(configured: String, baseUrl: String): VideoApi {
    val raw = configured.trim()
    if (raw.isNotEmpty()) {
        VideoApi.entries.firstOrNull { it.name.equals(raw, true) }?.let { if (it != VideoApi.AUTO) return it }
    }
    return inferVideoApi(baseUrl)
}

/** 提交路径（相对 Base URL）——`override` 非空 = 用户在连接里手填的完整路径 */
fun videoSubmitPath(api: VideoApi, override: String): String {
    val o = override.trim()
    if (o.isNotEmpty()) return normalizeApiPath(o)
    return when (api) {
        VideoApi.ARK -> "/contents/generations/tasks"
        VideoApi.DASHSCOPE -> "/services/aigc/video-generation/video-synthesis"
        VideoApi.ZHIPU -> "/videos/generations"
        VideoApi.MINIMAX -> "/video_generation"
        VideoApi.VIDU -> "/ent/v2/text2video"
        VideoApi.KLING -> "/v1/videos/text2video"
        // xAI / 通用 / 自动兜底：都用这一条
        VideoApi.XAI, VideoApi.GENERIC, VideoApi.AUTO -> "/videos/generations"
    }
}

/** 轮询 URL：`{baseUrl}{path}`（request_id 做 URL 编码） */
fun videoPollUrl(
    api: VideoApi,
    baseUrl: String,
    requestId: String,
    query: String = "",
): String {
    val id = URLEncoder.encode(requestId.trim(), "UTF-8")
    // ★ MiniMax 两代接口形状不同：老 v1 是 `?task_id=`，新 v2 才是路径参数
    if (api == VideoApi.MINIMAX && !baseUrl.contains("/v2")) {
        val qs = ArrayList<String>().apply {
            add("task_id=$id")
            query.split('&').map { it.trim() }.filter { it.isNotBlank() }.forEach { add(it) }
        }
        return joinUrlPath(baseUrl, "/query/video_generation") + "?" + qs.joinToString("&")
    }
    val path = when (api) {
        VideoApi.ARK -> "/contents/generations/tasks/$id"
        VideoApi.DASHSCOPE -> "/tasks/$id"
        VideoApi.ZHIPU -> "/async-result/$id"
        VideoApi.MINIMAX -> "/query/video_generation/$id"
        VideoApi.VIDU -> "/ent/v2/tasks/$id/creations"
        VideoApi.KLING -> "/v1/videos/text2video/$id"
        VideoApi.XAI, VideoApi.GENERIC, VideoApi.AUTO -> "/videos/$id"
    }
    return joinUrlPath(baseUrl, path) + appendQuery(query)
}

/** 把 `GroupId=xxx&foo=bar` 这种附加参数拼到 URL 尾（空 ⇒ 原样） */
internal fun appendQuery(query: String): String {
    val q = query.trim().removePrefix("?")
    return if (q.isBlank()) "" else "?" + q
}

/** 认证头：Vidu 用 `Token`，其余 `Bearer` */
fun videoAuthHeader(api: VideoApi, apiKey: String): String = when {
    apiKey.isBlank() -> ""
    api == VideoApi.VIDU -> "Token $apiKey"
    else -> "Bearer $apiKey"
}

/** 提交时要额外带的头（百炼异步必须声明） */
fun videoExtraHeaders(api: VideoApi): Map<String, String> = when (api) {
    VideoApi.DASHSCOPE -> mapOf("X-DashScope-Async" to "enable")
    else -> emptyMap()
}

/**
 * 提交请求体（纯函数）—— 各家差别全在这。
 *
 * @param durationSec 已按 [normalizeDurationSec] 归一过的值（null = 不带）
 * @param ratio       画面比例（`16:9`；空 ⇒ 不带）
 * @param resolution  清晰度档（`720p` / `1080p`；空 ⇒ 不带）
 */
fun videoSubmitBody(
    api: VideoApi,
    model: String,
    prompt: String,
    durationSec: Int?,
    ratio: String?,
    resolution: String?,
): JSONObject {
    val m = model.trim()
    val r = ratio?.trim().orEmpty().takeIf { it.isNotEmpty() && !it.equals("auto", true) }
    val res = resolution?.trim().orEmpty().takeIf { it.isNotEmpty() && !it.equals("auto", true) }
    val dur = durationSec?.takeIf { it > 0 }
    return JSONObject().apply {
        when (api) {
            VideoApi.ARK -> {
                put("model", m)
                put("content", JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "text"); put("text", prompt)
                    })
                })
                if (r != null) put("ratio", r)
                if (dur != null) put("duration", dur)
                if (res != null) put("resolution", res)
            }
            VideoApi.DASHSCOPE -> {
                put("model", m)
                put("input", JSONObject().apply { put("prompt", prompt) })
                put("parameters", JSONObject().apply {
                    put("size", dashScopeSize(r, res))
                    if (dur != null) put("duration", if (dur <= 5) 5 else 10)
                })
            }
            VideoApi.ZHIPU -> {
                put("model", m)
                put("prompt", prompt)
                put("size", pixelSize(r, res, separator = "x"))
                put("fps", 30)
                if (dur != null) put("duration", if (dur <= 5) 5 else 10)
            }
            VideoApi.MINIMAX -> {
                put("model", m)
                put("prompt", prompt)
                if (dur != null) put("duration", if (dur <= 6) 6 else 10)
                if (res != null) put("resolution", if (res.contains("1080")) "1080P" else "768P")
                if (r != null) put("ratio", r)
            }
            VideoApi.VIDU -> {
                put("model", m)
                put("prompt", prompt)
                if (dur != null) put("duration", dur.coerceIn(1, 16))
                if (r != null) put("aspect_ratio", r)
                if (res != null) put("resolution", if (res.contains("1080")) "1080p" else "720p")
            }
            VideoApi.KLING -> {
                put("model_name", m)
                put("prompt", prompt)
                if (dur != null) put("duration", if (dur <= 5) "5" else "10")
                if (r != null) put("aspect_ratio", r)
                // 可灵用模式而不是分辨率档；1080 ⇒ pro
                if (res != null) put("mode", if (res.contains("1080")) "pro" else "std")
            }
            VideoApi.XAI, VideoApi.GENERIC, VideoApi.AUTO -> {
                put("model", m)
                put("prompt", prompt)
                if (dur != null) put("duration", dur)
                if (r != null) put("aspect_ratio", r)
                if (res != null) put("resolution", res)
            }
        }
    }
}

/** 各家只管自家白名单的时长（就近取，别让 6 秒去撞 5/10 的 400） */
fun normalizeDurationSec(api: VideoApi, requested: Int?): Int? {
    if (requested == null || requested <= 0) return null
    val v = requested
    return when (api) {
        VideoApi.DASHSCOPE, VideoApi.ZHIPU, VideoApi.KLING -> if (v <= 5) 5 else 10
        VideoApi.MINIMAX -> if (v <= 6) 6 else 10
        VideoApi.VIDU -> v.coerceIn(1, 16)
        else -> v.coerceIn(1, 30)
    }
}

/** 提交响应解析结果 */
sealed interface VideoSubmit {
    data class Ok(val requestId: String, val videoUrl: String = "") : VideoSubmit
    data class Fail(val reason: String) : VideoSubmit
}

/** 轮询结果（[Done.fileId] 只给 MiniMax 老 v1 的三段式用） */
sealed interface VideoPollResult {
    data class Done(val url: String = "", val fileId: String = "") : VideoPollResult
    data class Pending(val progress: Int = -1) : VideoPollResult
    data class Failed(val why: String) : VideoPollResult
}

/**
 * 解析提交响应（纯函数）：每家从哪取任务 id，全在这。
 * 认不出 ⇒ [VideoSubmit.Fail]（**带原文前 400 字**，让人查得出谁不守规矩）。
 */
fun parseVideoSubmit(api: VideoApi, body: String): VideoSubmit {
    val root = runCatching { JSONObject(body) }.getOrNull()
        ?: return VideoSubmit.Fail("提交响应不是 JSON｜原文：${body.take(400)}")
    // 有的中转站同步就回成品地址（不分协议，先看一眼）
    val immediate = deepString(
        root, listOf("video", "url"), listOf("video", "video_url"), listOf("video_url"),
        listOf("url"), listOf("data", "0", "url"), listOf("output", "video_url"), listOf("content", "video_url"),
    )
    val id = when (api) {
        VideoApi.ARK -> root.optString("id")
        VideoApi.DASHSCOPE -> root.optJSONObject("output")?.optString("task_id").orEmpty()
        VideoApi.ZHIPU -> root.optString("id")
        VideoApi.MINIMAX -> root.optString("task_id").ifBlank {
            root.optJSONObject("task")?.optString("id").orEmpty()
        }
        VideoApi.VIDU -> root.optString("task_id").ifBlank { root.optString("id") }
        VideoApi.KLING -> {
            val code = root.optInt("code", 0)
            if (code != 0) {
                return VideoSubmit.Fail(
                    "可灵拒绝任务（code=$code）：" + root.optString("message").take(300)
                )
            }
            root.optJSONObject("data")?.optString("task_id").orEmpty()
        }
        VideoApi.XAI, VideoApi.GENERIC, VideoApi.AUTO ->
            listOf("request_id", "requestId", "id", "task_id", "taskId")
                .firstNotNullOfOrNull { k -> root.optString(k).trim().takeIf { it.isNotEmpty() } }.orEmpty()
    }.trim()
    if (id.isBlank() && immediate.isBlank()) {
        val err = errorTextOf(root)
        return VideoSubmit.Fail(
            "提交响应里没有任务 id / 视频地址" + (if (err.isNotBlank()) "；error=$err" else "") +
                "｜原文：${body.take(400)}"
        )
    }
    return VideoSubmit.Ok(id, immediate)
}

/**
 * 解析轮询响应（纯函数）。状态词大小写不敏感；认不出 ⇒ [VideoPollResult.Pending]（总时限兜底）。
 * ★ 「done 但没地址」一律 [VideoPollResult.Failed] —— 不能当成功去下载空文件。
 */
fun parseVideoPoll(api: VideoApi, body: String): VideoPollResult {
    val root = runCatching { JSONObject(body) }.getOrNull()
        ?: return VideoPollResult.Pending(-1)
    val url = deepString(
        root,
        listOf("video", "url"), listOf("content", "video_url"), listOf("content", "url"),
        listOf("output", "video_url"), listOf("output", "video", "url"),
        listOf("video_result", "0", "url"), listOf("creations", "0", "url"),
        listOf("task", "content", "url"), listOf("video", "video_url"),
        listOf("result", "video_url"), listOf("result", "url"),
        listOf("data", "task_result", "videos", "0", "url"),
        listOf("data", "0", "url"), listOf("url"),
    )
    val progress = root.optInt("progress", root.optInt("percent", -1))
    return when (api) {
        VideoApi.ARK -> {
            when (root.optString("status").lowercase()) {
                "succeeded", "success" -> doneOrFail(url, body)
                "failed" -> VideoPollResult.Failed(errorTextOf(root).ifBlank { "状态 failed" })
                "cancelled", "canceled", "expired" -> VideoPollResult.Failed("状态 ${root.optString("status")}")
                else -> VideoPollResult.Pending(progress)
            }
        }
        VideoApi.DASHSCOPE -> {
            val out = root.optJSONObject("output") ?: root
            when (out.optString("task_status").uppercase()) {
                "SUCCEEDED" -> doneOrFail(out.optString("video_url").ifBlank { url }, body)
                "FAILED", "CANCELED", "UNKNOWN" ->
                    VideoPollResult.Failed(out.optString("message").ifBlank { "task_status=${out.optString("task_status")}" })
                else -> VideoPollResult.Pending(progress)
            }
        }
        VideoApi.ZHIPU -> {
            when (root.optString("task_status").uppercase()) {
                "SUCCESS" -> doneOrFail(url, body)
                "FAIL" -> VideoPollResult.Failed(errorTextOf(root).ifBlank { "task_status=FAIL" })
                else -> VideoPollResult.Pending(progress)
            }
        }
        VideoApi.MINIMAX -> {
            val task = root.optJSONObject("task")
            val status = (task?.optString("status") ?: root.optString("status")).lowercase()
            when (status) {
                "success", "succeeded" -> {
                    val fileId = root.optString("file_id").ifBlank { task?.optString("file_id").orEmpty() }
                    if (url.isBlank() && fileId.isNotBlank()) VideoPollResult.Done(fileId = fileId)
                    else doneOrFail(url, body)
                }
                "fail", "failed" -> VideoPollResult.Failed(errorTextOf(root).ifBlank { "status=$status" })
                else -> VideoPollResult.Pending(progress)
            }
        }
        VideoApi.VIDU -> {
            when (root.optString("state").lowercase()) {
                "success" -> doneOrFail(url, body)
                "failed" -> VideoPollResult.Failed(
                    "err_code=${root.optString("err_code")} " + root.optString("err_message").take(200)
                )
                else -> VideoPollResult.Pending(progress)
            }
        }
        VideoApi.KLING -> {
            val data = root.optJSONObject("data")
            when (data?.optString("task_status").orEmpty().lowercase()) {
                "succeed", "success" -> doneOrFail(url, body)
                "failed" -> VideoPollResult.Failed(
                    data?.optString("task_status_msg").orEmpty().ifBlank { "task_status=failed" }
                )
                else -> VideoPollResult.Pending(progress)
            }
        }
        VideoApi.XAI, VideoApi.GENERIC, VideoApi.AUTO -> {
            val status = root.optString("status").lowercase()
            when {
                status in setOf("done", "complete", "completed", "succeeded", "success", "finished") ->
                    if (url.isBlank()) {
                        VideoPollResult.Failed("状态是 $status，但响应里没有视频地址｜原文：${body.take(400)}")
                    } else VideoPollResult.Done(url)
                status in setOf("failed", "failure", "error", "expired", "canceled", "cancelled", "timeout") ->
                    VideoPollResult.Failed(errorTextOf(root).ifBlank { "状态 $status" })
                status.isBlank() && url.isNotBlank() -> VideoPollResult.Done(url)
                else -> VideoPollResult.Pending(progress)
            }
        }
    }
}

private fun doneOrFail(url: String, body: String): VideoPollResult =
    if (url.isBlank()) VideoPollResult.Failed("状态是成功，但响应里没有视频地址｜原文：${body.take(400)}")
    else VideoPollResult.Done(url)

/** 错误正文（error.message / message / error 字符串 …），给「失败」那一支用 */
internal fun errorTextOf(root: JSONObject): String {
    root.optJSONObject("error")?.let { e ->
        val msg = e.optString("message").ifBlank { e.optString("msg") }
        val code = e.optString("code")
        if (msg.isNotBlank() || code.isNotBlank()) {
            return listOf(code, msg).filter { it.isNotBlank() }.joinToString(": ")
        }
    }
    return root.optString("message").ifBlank {
        root.optString("err_message").ifBlank { root.optString("error").takeIf { it.isNotBlank() && it != "null" }.orEmpty() }
    }.take(300)
}

/** 沿路径取字符串（`"0"` 当数组下标）；取不到 ⇒ "" */
private fun deepString(root: JSONObject, vararg paths: List<String>): String =
    paths.firstNotNullOfOrNull { p -> deepPick(root, p).takeIf { it.isNotBlank() } }.orEmpty()

private fun deepPick(node: Any?, path: List<String>): String {
    var cur: Any? = node
    for (p in path) {
        cur = when (cur) {
            is JSONObject -> cur.opt(p) ?: return ""
            is JSONArray -> p.toIntOrNull()?.let { i -> cur.opt(i) } ?: return ""
            else -> return ""
        }
    }
    return (cur as? String).orEmpty().trim()
}

// ---------------- 尺寸换算（各家要的格式不一样） ----------------

/**
 * 百炼 Wan 的 `size`：`1280*720`（乘号）。
 * 16:9 ⇒ 1280*720 / 1920*1080；9:16 对调；1:1 ⇒ 960*960；其余按 16:9 兜底。
 */
internal fun dashScopeSize(ratio: String?, resolution: String?): String {
    val hi = resolution?.contains("1080") == true
    return when (ratio) {
        "9:16" -> if (hi) "1080*1920" else "720*1280"
        "1:1" -> "960*960"
        "4:3" -> if (hi) "1440*1080" else "960*720"
        "3:4" -> if (hi) "1080*1440" else "720*960"
        else -> if (hi) "1920*1080" else "1280*720"
    }
}

/**
 * 像素尺寸（智谱 / OpenAI 用）：`1280x720`。
 * 只认这几档（两家白名单交集）：16:9 / 9:16 / 1:1 / 竖屏。
 */
internal fun pixelSize(ratio: String?, resolution: String?, separator: String = "x"): String {
    val hi = resolution?.contains("1080") == true
    val pair = when (ratio) {
        "9:16" -> if (hi) "1080" to "1920" else "720" to "1280"
        "1:1" -> "1024" to "1024"
        "4:3" -> "1280" to "960"
        "3:4" -> "960" to "1280"
        else -> if (hi) "1920" to "1080" else "1280" to "720"
    }
    return pair.first + separator + pair.second
}
