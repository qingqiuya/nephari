package top.nephari.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * ★★ 生图（`image_gen` 工具）的实现 —— 2026-12-04
 *
 * 设计口径（`~/handoff/Nephari-子代理与生图-设计汇总-20261201.md` §2.2 / §三 5·6·7）：
 *   · 按用户自己配的 OpenAI 兼容供应商走，**先不锁某一家**
 *   · 请求/响应**都要新写**（图像走 `/images/generations`，不是聊天那条 `/chat/completions`）
 *   · 最小公共子集：`model` / `prompt` / `n=1` / `size`（可选，OpenAI 兼容家）/ `aspect_ratio`（可选，
 *     xAI/Grok 用，工具参数叫 `ratio`）/ `response_format`（先发 `b64_json`）
 *   · **参数回退**（★ 2026-12-04 扩到通用）：供应商 `400` 正文说「`Argument not supported: size` /
 *     `unknown parameter` / `unsupported parameter` / 不支持 xx」⇒ **去掉那个字段重发，最多 2 次**，
 *     每次都如实记进 `notices`（说清去掉了什么 + 原文片段）。其余错误一律**不重试**
 *   · 响应：`data[0].b64_json` 优先，其次 `data[0].url`（URL 自己下）；两者都没有 ⇒ **如实报错带原文前 400 字**
 *   · ★ **不重试**（除了上面的参数回退）—— 生图一次可能真花钱，静默重试等于偷偷花钱
 *   · 落盘：`filesDir/gen/<yyyyMMdd-HHmmss>-<4位随机>.<ext>`（App 私有 ⇒ `ChatImage` 能直接画，不需要沙盒）
 *     ★ ext **按真实类型**定：响应 `mime_type` → 文件头嗅探兜底；两者不一致**以文件头为准**
 *     （xAI 的 `grok-imagine-image-2.0` 返回的是 JPEG，以前一律写 `.png` = 谎报）
 *   · 外发：提示词会发给第三方 ⇒ 返回值里写明「提示词已发送给 <供应商>」
 *   · ✗ 不写日志里的 key、✗ 不落整段对话（只发生成所需那一段 prompt）
 *
 * ★ 这个文件里同时放着**三块纯逻辑**（单测直接测，不碰 Android / 不联网）：
 *   ① 请求体构造 [imageGenRequestBody] + 那一次回退的判据 [shouldDropResponseFormat]
 *   ② 响应解析 [parseImageResponse]
 *   ③ 每日配额 [GenQuota] / [rollGenQuota] / [genToday]
 */
object ImageGenClient {

    /** 默认图像路径（`Connection.apiPath` 留空时用它）—— ★ 不是 `/chat/completions` */
    const val DEFAULT_PATH = "/images/generations"

    /** 单张上限（与 `ChatImage.MAX_BYTES` 对齐；超过不落盘，如实说） */
    const val MAX_BYTES = 24L * 1024 * 1024

    /**
     * ★ 生图目标（从池子里的连接 + 生图岗位解析出来的**本次请求要用的全部参数**）
     *   ★ `apiKey` 只在内存里传进 Authorization 头，✗ 不落日志、✗ 不拼进任何提示串
     */
    data class Target(
        val modelId: String,
        val baseUrl: String,
        val apiKey: String,
        /** 本次真正要 POST 的 URL（baseUrl + 图像路径） */
        val url: String,
        /** 供应商人话（例 `OpenAI` / `硅基流动` / `xx-relay.top`），用于「提示词已发送给 …」 */
        val vendor: String,
        /** 连接级代理（`host:port`；空 = 直连） */
        val proxy: String = "",
        /** 连接级自定义头（一行一个 `Key: Value`） */
        val headers: String = "",
    ) {
        /** ★ 与 `Connection.toString()` 同一口径：key 绝不进 toString（日志/异常里带出去就漏了） */
        override fun toString(): String =
            "Target(modelId=$modelId, url=$url, vendor=$vendor, " +
                "apiKey=" + (if (apiKey.isBlank()) "空" else "已设(******)") + ")"
    }

    /** 一次生图的结果 */
    sealed interface Result {
        /**
         * @param notices 如实记下发生过的回退（例：去掉了 size）
         * @param mime    真正落盘的图片类型（`image/jpeg` 等；按 mime_type + 文件头判定，不谎报）
         */
        data class Ok(
            val file: File,
            val vendor: String,
            val modelId: String,
            val notices: List<String>,
            val mime: String = "未知",
        ) : Result
        data class Fail(val message: String) : Result
    }

    // ==================== ① 解析「用哪个生图模型」 ====================

    /**
     * 生图岗位 → 目标。
     *
     * @return `(目标, 空串)`；没配 ⇒ `(null, 原因)`（原因**直接给用户看**：指去设置页）
     *
     * ★ 口径：**只认池子里的引用**（`SlotRef` → `Connection`），与其它岗位同一套；
     *   另外兼容「只填了岗位覆盖、没绑池子」的老写法（`Prefs.baseUrl/apiKey/model` 那套）。
     * ★ ✗ **不回落主模型**：聊天模型不会画图，拿它碰运气等于拿用户的钱换一个 400。
     */
    fun resolveTarget(): Pair<Target?, String> {
        val ref = runCatching { ModelStore.refOf(SlotRole.IMAGE) }.getOrNull()
        val conn = ref?.let { runCatching { ModelStore.connection(it.connectionId) }.getOrNull() }
        if (ref != null && conn != null) return targetFrom(conn, ref.modelId) to ""

        val ovModel = runCatching { top.nephari.Prefs.modelOverride(top.nephari.ModelRole.IMAGE) }
            .getOrDefault("").trim()
        val ovBase = runCatching { top.nephari.Prefs.baseOverride(top.nephari.ModelRole.IMAGE) }
            .getOrDefault("").trim()
        if (ovModel.isNotBlank() && ovBase.isNotBlank()) {
            // ★★ 2026-12-05：走唯一 key 解析口（岗位 → 主配置 → 连接池）
            val key = runCatching { top.nephari.Prefs.effectiveKey(top.nephari.ModelRole.IMAGE, ovBase) }
                .getOrDefault("")
            return Target(
                modelId = ovModel,
                baseUrl = ovBase,
                apiKey = key,
                url = joinUrlPath(ovBase, imageGenPath("")),
                vendor = vendorFromUrl(ovBase),
            ) to ""
        }
        return null to (
            "还没配生图模型 —— 请到「设置 → 模型 → 生图模型」里选一个。" +
                "（池子里那条连接要支持图像的 `/images/generations`；" +
                "若它默认路径是 `/chat/completions`，在连接的「API 路径」里填 `/images/generations`）"
            )
    }

    /**
     * `Connection` + model_id → [Target]（**纯映射**：不读 Prefs、不联网）。
     *
     * ★ 路径规则：`apiPath` **原值**为空 ⇒ 用 [DEFAULT_PATH]。
     *   ⚠️ 不能拿 `Connection.effectivePath` 判空 —— 它对空值返回 `/chat/completions`（聊天口径），
     *   生图打过去必然失败；所以这里按 `apiPath` 的**原始值**判空，再归一化。
     */
    internal fun targetFrom(conn: Connection, modelId: String): Target = Target(
        modelId = modelId.trim(),
        baseUrl = conn.baseUrl.trim().trimEnd('/'),
        apiKey = conn.apiKey,
        url = joinUrlPath(conn.baseUrl, imageGenPath(conn.apiPath)),
        vendor = conn.vendorDisplay,
        proxy = conn.proxy,
        headers = conn.headers,
    )

    // ==================== ② 真正发请求 ====================

    /**
     * 生成一张图并落盘到 `filesDir/gen/`。
     *
     * @param size  OpenAI 兼容家的尺寸（`1024x1024`）；xAI/Grok **不认**，由参数回退去掉
     * @param ratio 画面比例（`16:9` 等）→ 请求体 `aspect_ratio`；OpenAI 兼容家不认就由回退去掉
     *
     * ★ **不重试**：网络失败 / 5xx / 429 一律如实失败（生图可能按张计费，静默重试等于偷偷花钱）。
     *   唯一允许的重复请求是**参数回退**：供应商 400 明确点名不认某个字段 ⇒ 去掉它重发，**最多 2 次**
     *   （每次记一条 notice）。
     */
    fun generate(prompt: String, size: String?, target: Target, ratio: String? = null): Result {
        val notices = ArrayList<String>()
        val client = newClient(target)
        val dropped = LinkedHashSet<String>()

        var body = imageGenRequestBody(target.modelId, prompt, size, ratio, withResponseFormat = true)
        var resp = post(client, target, body.toString())
        while (!resp.ok) {
            // ★ 只认「400 + 点名某个参数」；不是这种错 ⇒ 立刻停（别拿钱试）
            val field = fallbackFieldToDrop(resp.code, resp.body, body, dropped) ?: break
            dropped.add(field)
            notices.add(fallbackNotice(field, resp.code, resp.body))
            body = imageGenRequestBody(
                target.modelId, prompt, size, ratio,
                withResponseFormat = "response_format" !in dropped,
                drop = dropped,
            )
            resp = post(client, target, body.toString())
        }
        if (!resp.ok) {
            val why = if (resp.code == 0) resp.body else "HTTP ${resp.code}：${resp.body.take(400)}"
            return Result.Fail("供应商没给图（$why）")
        }

        val payload = parseImageResponse(resp.body)
        val declaredMime: String
        val bytes: ByteArray
        when (payload) {
            is GenPayload.B64 -> {
                declaredMime = payload.mime
                bytes = runCatching { java.util.Base64.getDecoder().decode(payload.data) }.getOrNull()
                    ?: return Result.Fail("返回的 b64_json 解不开（不是合法 base64）｜原文：${resp.body.take(400)}")
            }
            is GenPayload.Url -> {
                val got = download(client, payload.url)
                if (got.bytes == null) {
                    return Result.Fail("拿到了图片 URL 但下载失败：${got.why}｜URL=${payload.url}")
                }
                // data[0].mime_type 优先，其次下载响应的 Content-Type
                declaredMime = payload.mime.ifBlank { got.mime }
                bytes = got.bytes
            }
            is GenPayload.Fail -> return Result.Fail(payload.reason)
        }
        if (bytes.isEmpty()) return Result.Fail("供应商返回了 0 字节的图片")
        if (bytes.size > MAX_BYTES) {
            return Result.Fail("图片太大（${bytes.size / 1024 / 1024}MB > ${MAX_BYTES / 1024 / 1024}MB）⇒ 不落盘")
        }

        // ★ 落盘类型按**真实**类型：文件头优先 → 响应 mime → png 兜底
        val sniffed = sniffImageExt(bytes)
        val kind = resolveImageKind(declaredMime, bytes)
        val declaredExt = extFromMime(declaredMime)
        when {
            sniffed != null && declaredExt != null && sniffed != declaredExt ->
                notices.add("响应 mime_type 说是 $declaredMime，但文件头是 $sniffed ⇒ 以文件头为准（存成 .$sniffed）")
            sniffed != null && declaredExt == null && declaredMime.isNotBlank() ->
                notices.add("响应 mime_type「$declaredMime」不认识 ⇒ 按文件头存成 .$sniffed")
            sniffed == null && declaredExt == null ->
                notices.add("响应没说 mime_type、文件头也没特征 ⇒ 按 .png 兜底（打不开就说明供应商没按套路出牌）")
        }

        val dir = genDir() ?: return Result.Fail("App 上下文未就绪（拿不到 filesDir）⇒ 存不下图")
        val f = File(dir, genFileName(System.currentTimeMillis(), (0..0xFFFF).random(), kind.ext))
        return try {
            f.writeBytes(bytes)
            Result.Ok(f, target.vendor, target.modelId, notices, kind.mime)
        } catch (e: Exception) {
            Result.Fail("写文件失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 落盘目录（`filesDir/gen`；App 私有 —— `ChatImage` 白名单之内，能直接画） */
    private fun genDir(): File? {
        val ctx = top.nephari.NephariApp.appContext() ?: return null
        return File(ctx.filesDir, "gen").apply { if (!exists()) mkdirs() }
    }

    private class HttpOut(val code: Int, val body: String, val ok: Boolean)

    private fun newClient(target: Target): OkHttpClient = OkHttpClient.Builder()
        // ★ 与 `ChatApi` 的 client 口径一致（connect 20s / read 120s）—— 生图比聊天慢，read 不能短
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .apply { proxyOf(target.proxy)?.let { proxy(it) } }
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun post(client: OkHttpClient, target: Target, json: String): HttpOut {
        val b = Request.Builder().url(target.url)
        // ★ key 空就不发 Authorization（与 `OpenAiCompatClient.authIfPresent` 同口径）
        if (target.apiKey.isNotBlank()) b.addHeader("Authorization", "Bearer ${target.apiKey}")
        headerPairs(target.headers).forEach { (k, v) -> b.addHeader(k, v) }
        b.addHeader("Content-Type", "application/json")
        val req = b.post(json.toRequestBody(jsonType)).build()
        return runCatching {
            client.newCall(req).execute().use { r ->
                HttpOut(r.code, r.body.string(), r.isSuccessful)
            }
        }.getOrElse { e ->
            // ✗ 不带 URL 里的 key（本项目 URL 不带 key，只走头）；只报类型与短消息
            HttpOut(0, "连接失败：${e.javaClass.simpleName} " + (e.message.orEmpty().take(120)), false)
        }
    }

    private class Download(val bytes: ByteArray?, val why: String, val mime: String = "")

    private fun download(client: OkHttpClient, url: String): Download = runCatching {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@use Download(null, "HTTP ${r.code}")
            val mime = r.header("Content-Type").orEmpty().substringBefore(';').trim()
            val len = r.body.contentLength()
            if (len > MAX_BYTES) return@use Download(null, "文件太大（${len / 1024 / 1024}MB）", mime)
            val b = r.body.bytes()
            Download(if (b.size > MAX_BYTES) null else b, if (b.size > MAX_BYTES) "文件太大" else "", mime)
        }
    }.getOrElse { e -> Download(null, e.javaClass.simpleName + " " + e.message.orEmpty().take(120)) }

    /** 解析 `host:port`（不合法 ⇒ null = 直连）；与 `OpenAiCompatClient` 同一口径 */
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

    /** 解析自定义头（忽略 Authorization / Content-Type / 空行 / 不合法行） */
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

// ==================== 纯逻辑（单测直接打） ====================

/** 图像路径归一：`apiPath` 原值为空 ⇒ [ImageGenClient.DEFAULT_PATH]（★ 别用 effectivePath，它对空值给的是聊天路径） */
internal fun imageGenPath(apiPath: String): String {
    val raw = apiPath.trim()
    return if (raw.isEmpty()) ImageGenClient.DEFAULT_PATH else normalizeApiPath(raw)
}

/**
 * 请求体（纯函数）：
 * ```json
 * {"model":"…","prompt":"…","n":1,"size":"1024x1024","aspect_ratio":"16:9","response_format":"b64_json"}
 * ```
 * · `size` 空 ⇒ **不带这个字段**（很多家只认自家尺寸白名单，发错了就 400；xAI 直接说 `Argument not supported: size`）
 * · `ratio` 空 / `auto` ⇒ 不带 `aspect_ratio`（xAI 默认就是 auto）
 * · `withResponseFormat = false` ⇒ 不带 `response_format`（老写法，等价于 `drop = setOf("response_format")`）
 * · `drop` ⇒ 参数回退的落点：把**已经确认不被支持**的字段从请求体里删掉
 */
internal fun imageGenRequestBody(
    model: String,
    prompt: String,
    size: String? = null,
    ratio: String? = null,
    withResponseFormat: Boolean = true,
    drop: Set<String> = emptySet(),
): JSONObject = JSONObject().apply {
    put("model", model.trim())
    put("prompt", prompt)
    put("n", 1)
    val s = size?.trim().orEmpty()
    if (s.isNotEmpty()) put("size", s)
    val r = ratio?.trim().orEmpty()
    if (r.isNotEmpty() && !r.equals("auto", true)) put("aspect_ratio", r)
    if (withResponseFormat) put("response_format", "b64_json")
    // ★ 通用回退：drop 里的字段一律不带（字段本来就没发 ⇒ remove 是空操作，不影响）
    drop.forEach { remove(it) }
}

/** 参数回退最多几次（每次只去掉**一个**字段；超过就如实把供应商原文报出去） */
internal const val MAX_PARAM_FALLBACK = 2

/**
 * 可以被回退掉的字段（白名单 —— 免得把供应商报错里的 `message` / `model` 当成参数删掉）。
 * 前五个是实测/文档里最常见的：`size` / `response_format` / `quality` / `resolution` / `aspect_ratio`。
 */
internal val DROPPABLE_FIELDS = listOf(
    // ★ 2026-12-05：生视频沿用同一套回退 —— `duration` / `generate_audio` 也是常被点名不支持的字段
    "size", "response_format", "quality", "resolution", "aspect_ratio",
    "duration", "generate_audio",
    "style", "background", "output_format", "moderation", "negative_prompt", "seed", "width", "height",
)

/** 「供应商在抱怨某个参数」的判据词（宽口径；真正的保险是后面的白名单 + 请求体确实有这个字段） */
private val COMPLAIN_WORDS = listOf(
    "argument not supported", "unknown parameter", "unsupported parameter",
    "unknown field", "unsupported field", "unrecognized", "invalid parameter",
    "invalid request", "extra fields", "not allowed", "unexpected parameter",
    "does not support", "not support", "unsupported", "unknown", "invalid", "extra",
    "不支持", "未知", "不允许", "无效",
)

/** 明确「谁不受支持」的句式（优先于扫字，避免错拿别的词） */
private val FIELD_PATTERNS = listOf(
    Regex("""argument not supported\s*[:：]\s*"?([a-z0-9_]+)"""),
    Regex("""(?:unknown|unsupported|unrecognized|invalid|unexpected|extra|not allowed)\s+(?:parameter|field|param|argument)\s*[:：]?\s*"?([a-z0-9_]+)"""),
    Regex("""(?:parameter|field|argument|param)\s+"?([a-z0-9_]+)"?\s+(?:is\s+)?not\s+(?:supported|allowed)"""),
    Regex("""不支持\s*"?([a-z0-9_]+)"?\s*(?:参数|字段)"""),
)

/** 字段名在文本里出现（带边界，免得 `size` 命中 `resize`） */
private fun mentionsField(text: String, field: String): Boolean =
    Regex("(^|[^a-z0-9_])" + Regex.escape(field) + "([^a-z0-9_]|$)").containsMatchIn(text)

/**
 * 从供应商 `400` 正文里判定**该去掉哪个字段**（纯函数）。
 *
 * 能认：
 *   · xAI：`Argument not supported: size`
 *   · 通用：`unknown parameter xxx` / `unsupported parameter: xxx` / `Unknown field xxx`
 *   · 中文：`不支持 response_format 参数`
 *
 * ★ 只认 `400`（参数错）；`5xx` / `429` / 401 一律 null ⇒ 不重发（生图按张计费）。
 * ★ 拿不准就返回 null（宁可不回退，也不瞎删字段）。
 */
internal fun unsupportedParam(code: Int, body: String): String? {
    if (code != 400) return null
    val b = body.lowercase()
    if (COMPLAIN_WORDS.none { b.contains(it) }) return null
    // ① 明确句式里点名的那个字段
    val named = FIELD_PATTERNS.firstNotNullOfOrNull { re ->
        re.find(b)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }
    if (named != null && named in DROPPABLE_FIELDS) return named
    // ② 退一步：正文里出现、且我们确实往请求体里放过的字段（调用方还会再校一次 body.has）
    return DROPPABLE_FIELDS.firstOrNull { mentionsField(b, it) }
}

/**
 * 这一轮要不要回退、去掉哪个字段（纯函数 —— 单测直接打这个，不联网）。
 *
 * @param sent           **这次真发出去的**请求体（没发过的字段不删，删了也没用）
 * @param alreadyDropped 已回退过的字段（不重复删 + 算次数）
 * @return 要删的字段；null ⇒ 不回退（不是 400 / 没点名 / 已删过 / 次数用完 / 请求体本就没这个字段）
 */
internal fun fallbackFieldToDrop(
    code: Int,
    body: String,
    sent: JSONObject,
    alreadyDropped: Set<String>,
    maxFallback: Int = MAX_PARAM_FALLBACK,
): String? {
    if (alreadyDropped.size >= maxFallback) return null
    val field = unsupportedParam(code, body) ?: return null
    if (field in alreadyDropped) return null
    if (!sent.has(field)) return null
    return field
}

/** 回退的 notice 文案（如实：去掉了什么 + 供应商原文片段） */
internal fun fallbackNotice(field: String, code: Int, body: String): String {
    val why = body.replace(Regex("\\s+"), " ").trim().take(160)
    return "供应商（HTTP $code）不认「$field」⇒ 去掉该字段重发一次｜原文：$why"
}

/**
 * 老的窄口径（只认 `response_format`）—— 保留函数给旧调用/旧测试，内部已统一走 [unsupportedParam]。
 * ★ 新代码请直接用 [fallbackFieldToDrop]。
 */
internal fun shouldDropResponseFormat(code: Int, body: String): Boolean =
    unsupportedParam(code, body) == "response_format"

/** 响应里能拿到的图片（b64 / url / 为什么没有）；`mime` = 响应声明的类型（可能空、也可能说谎） */
internal sealed interface GenPayload {
    data class B64(val data: String, val mime: String = "") : GenPayload
    data class Url(val url: String, val mime: String = "") : GenPayload
    data class Fail(val reason: String) : GenPayload
}

/**
 * 解析 `/images/generations` 的响应（纯函数）。
 *
 * 口径：`data[0].b64_json` 优先 → 其次 `data[0].url` → 都没有 ⇒ `Fail`（**带原文前 400 字**，让人查得出谁不守规矩）。
 * `data` 缺失/为空 ⇒ `Fail`（顺带把 `error.message` 抄出来，很多家把错误放这儿）。
 */
internal fun parseImageResponse(body: String): GenPayload {
    val root = runCatching { JSONObject(body) }.getOrNull()
        ?: return GenPayload.Fail("响应不是 JSON｜原文：${body.take(400)}")
    val arr = root.optJSONArray("data")
    if (arr == null || arr.length() == 0) {
        val err = root.optJSONObject("error")?.optString("message").orEmpty().trim()
        val extra = if (err.isNotEmpty()) "；error=$err" else ""
        return GenPayload.Fail("响应里没有 data（供应商没给图）$extra｜原文：${body.take(400)}")
    }
    val first = arr.optJSONObject(0)
        ?: return GenPayload.Fail("data[0] 不是对象｜原文：${body.take(400)}")
    val b64 = first.optString("b64_json").trim()
    // ★ xAI 在 data[0] 里带 `mime_type`（例 `image/jpeg`，而内容是 JPEG）；有的家叫 mimeType
    val mime = first.optString("mime_type").trim().ifBlank { first.optString("mimeType").trim() }
    if (b64.isNotEmpty()) return GenPayload.B64(b64, mime)
    val url = first.optString("url").trim()
    if (url.isNotEmpty()) return GenPayload.Url(url, mime)
    return GenPayload.Fail("data[0] 里既没有 b64_json 也没有 url｜原文：${body.take(400)}")
}

/** 落盘名：`yyyyMMdd-HHmmss-<4 位十六进制>.<ext>`（纯函数；本地时区；ext 按真实类型给） */
internal fun genFileName(now: Long, rnd: Int, ext: String = "png"): String {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
    val e = ext.trim().lowercase().ifBlank { "png" }
    return "$stamp-" + String.format(Locale.US, "%04x", rnd and 0xFFFF) + "." + e
}

// ==================== ④ 图片类型确真（纯函数）====================

/** 文件头嗅探：jpeg / png / webp；认不出 ⇒ null（★ 不靠扩展名、不靠 mime —— 以真身为准） */
internal fun sniffImageExt(bytes: ByteArray): String? {
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
    ) return "jpg"
    if (bytes.size >= 4 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
        bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
    ) return "png"
    if (bytes.size >= 12 &&
        String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
    ) return "webp"
    return null
}

/** mime → 扩展名（不认识的 mime ⇒ null；带 `;charset=` 也认） */
internal fun extFromMime(mime: String): String? = when (mime.trim().lowercase().substringBefore(';').trim()) {
    "image/jpeg", "image/jpg", "image/pjpeg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    else -> null
}

/** 扩展名 → mime（只认我们落的三种） */
internal fun mimeFromExt(ext: String): String = when (ext.trim().lowercase()) {
    "jpg" -> "image/jpeg"
    "webp" -> "image/webp"
    else -> "image/png"
}

/** 落盘类型：ext + 能说的 mime */
data class ImageKind(val ext: String, val mime: String)

/**
 * 定**真正**落盘的扩展名（纯函数）：
 *   ① 文件头认得出 ⇒ **以文件头为准**（响应 mime 说 png 但真身是 JPEG ⇒ 存 .jpg）
 *   ② 文件头认不出 ⇒ 按响应 mime
 *   ③ 都不认识 ⇒ `.png` 兜底
 */
internal fun resolveImageKind(declaredMime: String, bytes: ByteArray): ImageKind {
    val ext = sniffImageExt(bytes) ?: extFromMime(declaredMime) ?: "png"
    return ImageKind(ext, mimeFromExt(ext))
}

// ==================== ③ 每日配额（纯函数） ====================

/**
 * 生图配额现状。
 * @param date  这条计数属于哪天（`yyyyMMdd`）
 * @param used  当天已成功生成的张数（★ 失败不计）
 * @param limit 当天上限（≤0 ⇒ 一张也不让画）
 */
data class GenQuota(val date: String, val used: Int, val limit: Int) {
    val remaining: Int get() = (limit - used).coerceAtLeast(0)
    val allowed: Boolean get() = used < limit
    fun afterOne(): GenQuota = copy(used = used + 1)
}

/**
 * 把「存着的日期/计数」折算成**今天**的配额（纯函数，日期由调用方注入 ⇒ 单测不用改系统时间）。
 *   ① 存的日期 == 今天 ⇒ 沿用计数（同日累加）
 *   ② 不是今天（含空/乱值）⇒ **归零重新算**（自然日重置）
 *   ③ 上限 ≤0 ⇒ 记 0 上限（`allowed` 恒 false，如实拒绝）
 */
internal fun rollGenQuota(storedDate: String?, storedCount: Int, today: String, limit: Int): GenQuota {
    val lim = limit.coerceAtLeast(0)
    val sameDay = !storedDate.isNullOrBlank() && storedDate == today
    val used = if (sameDay) storedCount.coerceAtLeast(0) else 0
    return GenQuota(today, used, lim)
}

/** 今天（本地时区）的 `yyyyMMdd` —— 纯函数（`now` / `zone` 可注入） */
internal fun genToday(
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): String = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    .format(DateTimeFormatter.BASIC_ISO_DATE)
