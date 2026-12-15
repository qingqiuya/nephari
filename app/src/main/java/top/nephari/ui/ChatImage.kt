package top.nephari.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * ★★ beta 0.5.0：**聊天里的图片块**（2026-11-27，作者点名：png/jpg/webp/heif + svg）
 *
 * 支持四种来源（模型写 `![说明](来源)` 一行就会画出来）：
 *  ① **本地文件**：`file:///…` 或绝对路径（★ 只许 App 自己的
 *     `filesDir` / `cacheDir` / `externalFilesDir` 之内 —— 别让模型借渲染去读系统文件）
 *  ② **content 协议 URI**（相册/文件选择器给的 URI）
 *  ③ **data:image/…;base64,…**（模型直接吐 base64 时）
 *  ④ **http(s)**：**不自动联网**，先显示一行「网络图片 · 点一下加载（会联网）」
 *     —— 这跟本工程的立场一致：能力可以给，但联网要你点一下
 *
 * 格式：png / jpg / webp / **heif**（Android 9+ 用 `ImageDecoder`，更早的版本没有解码器，如实说不会画）/
 *      **svg**（走 WebView：脚本关、禁网、不外链，纯离线渲染）
 *
 * 口径：
 *  · 解码全在 IO 线程，按目标尺寸缩（✗ 不整张 4000px 图塞进内存）；结果进 8 张的内存缓存
 *  · 读不出来 / 太大 / 路径不允许 ⇒ **如实写一句原因**，绝不留白也绝不假装成功
 *  · 点图片 = 全屏看，可双指缩放（聊天列表里只给"看得清"的尺寸）
 */
object ChatImage {

    /** 单张图的上限（本地 & 网络一致）；超过就不画，如实说 */
    const val MAX_BYTES = 24L * 1024 * 1024

    /** 解码到的最长边（再大就缩，聊天里用不上） */
    private const val MAX_EDGE = 2048

    sealed interface Src {
        /** 本地文件（已过白名单校验） */
        data class FileSrc(val file: File) : Src
        data class ContentSrc(val uri: Uri) : Src
        data class DataSrc(val bytes: ByteArray) : Src
        data class RemoteSrc(val url: String) : Src
        /** 不允许 / 认不出：带一句人话 */
        data class Bad(val why: String) : Src
    }

    /** 是不是 svg（按扩展名或 data: 里的 mime 判） */
    fun isSvg(spec: String, mime: String = ""): Boolean {
        val s = spec.lowercase()
        return mime.contains("svg") || s.startsWith("data:image/svg") || s.substringBefore('?').endsWith(".svg")
    }

    /** 把 markdown 里的图片目标解析成来源（★ 本地路径过白名单） */
    fun resolve(ctx: Context, raw: String): Src {
        val spec = raw.trim().trim('<', '>')
        if (spec.isBlank()) return Src.Bad("图片地址是空的")
        return when {
            spec.startsWith("data:", true) -> {
                val comma = spec.indexOf(',')
                if (comma < 0) return Src.Bad("data URI 不完整")
                val meta = spec.substring(5, comma)
                if (!meta.contains("base64", true)) return Src.Bad("只认 base64 的 data URI")
                val bytes = runCatching { Base64.decode(spec.substring(comma + 1), Base64.DEFAULT) }.getOrNull()
                if (bytes == null) Src.Bad("base64 解不开") else Src.DataSrc(bytes)
            }
            spec.startsWith("content://", true) -> Src.ContentSrc(Uri.parse(spec))
            spec.startsWith("http://", true) || spec.startsWith("https://", true) -> Src.RemoteSrc(spec)
            else -> {
                val path = if (spec.startsWith("file://", true)) {
                    runCatching { Uri.parse(spec).path }.getOrNull().orEmpty()
                } else spec
                val f = runCatching { File(path).canonicalFile }.getOrNull()
                    ?: return Src.Bad("路径认不出：$path")
                if (!inside(ctx, f)) return Src.Bad("只允许 App 自己目录下的图片（拒绝：$path）")
                if (!f.isFile) return Src.Bad("文件不在：$path")
                if (f.length() > MAX_BYTES) return Src.Bad("图片太大（${f.length() / 1024 / 1024}MB > 24MB）")
                Src.FileSrc(f)
            }
        }
    }

    private fun inside(ctx: Context, f: File): Boolean {
        val roots = listOfNotNull(
            runCatching { ctx.filesDir }.getOrNull(),
            runCatching { ctx.cacheDir }.getOrNull(),
            runCatching { ctx.getExternalFilesDir(null) }.getOrNull(),
        ).mapNotNull { r -> runCatching { r.canonicalPath }.getOrNull() }
        val p = runCatching { f.canonicalPath }.getOrNull() ?: return false
        return roots.any { p == it || p.startsWith(it + File.separator) }
    }

    /** 读字节（本地/内容提供者/已解好的 data）—— 网络那条单独在 UI 里点一下才读 */
    fun readBytes(ctx: Context, src: Src): Pair<ByteArray?, String> = when (src) {
        is Src.DataSrc -> if (src.bytes.size > MAX_BYTES) null to "图片太大" else src.bytes to ""
        is Src.FileSrc -> runCatching { src.file.readBytes() }.getOrNull()?.let { it to "" } ?: null to "读不出来"
        is Src.ContentSrc -> runCatching {
            ctx.contentResolver.openInputStream(src.uri)?.use { it.readBytes() }
        }.getOrNull()?.let { if (it.size > MAX_BYTES) null to "图片太大" else it to "" } ?: null to "读不出来（没权限？）"
        is Src.RemoteSrc -> null to "网络图片需要点一下"
        is Src.Bad -> null to src.why
    }

    /** 解码（按最长边缩）—— HEIF 在 Android 9+ 走 ImageDecoder，更早没有解码器 */
    fun decode(bytes: ByteArray): Pair<Bitmap?, String> {
        if (Build.VERSION.SDK_INT >= 28) {
            val bmp = runCatching {
                val source = ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE   // ★ Compose 的 Image 要软件位图
                    val w = info.size.width; val h = info.size.height
                    val edge = maxOf(w, h)
                    if (edge > MAX_EDGE) {
                        val s = MAX_EDGE.toFloat() / edge
                        decoder.setTargetSize((w * s).toInt().coerceAtLeast(1), (h * s).toInt().coerceAtLeast(1))
                    }
                }
            }.getOrNull()
            if (bmp != null) return bmp to ""
            // ImageDecoder 解不了 ⇒ 再给 BitmapFactory 一次机会（webp/png/jpg 老格式兜底）
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null to if (isHeifGuess(bytes)) "这台设备解不了 HEIF（Android 9 以下没有解码器）" else "解不开这张图（格式不支持？）"
        }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
        return if (bmp == null) null to "解码失败" else bmp to ""
    }

    /** ★ 解码结果：静态位图 / 动图（GIF·动 WebP·APNG）/ 失败原因 */
    sealed interface Decoded {
        data class Static(val bmp: Bitmap) : Decoded
        data class Animated(val drawable: android.graphics.drawable.AnimatedImageDrawable, val w: Int, val h: Int) : Decoded
        data class Fail(val why: String) : Decoded
    }

    /** 粗判动图格式（只看容器头，不解码）：gif / 动 WebP / APNG；静态返回 null */
    fun animationKind(bytes: ByteArray): String? {
        if (bytes.size < 16) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) == "GIF8") return "gif"
        if (String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP") {
            // 动图带 ANIM 块
            for (i in 12 until bytes.size - 8) {
                if (bytes[i] == 'A'.code.toByte() && bytes[i + 1] == 'N'.code.toByte() &&
                    bytes[i + 2] == 'I'.code.toByte() && bytes[i + 3] == 'M'.code.toByte()
                ) return "webp"
            }
            return null
        }
        // APNG：PNG 里有 acTL 块（在 IDAT 之前）
        if (bytes.size > 33 && bytes[0] == 0x89.toByte() && String(bytes, 1, 3, Charsets.US_ASCII) == "PNG") {
            for (i in 8 until minOf(bytes.size - 4, 4096)) {
                if (bytes[i] == 'a'.code.toByte() && bytes[i + 1] == 'c'.code.toByte() &&
                    bytes[i + 2] == 'T'.code.toByte() && bytes[i + 3] == 'L'.code.toByte()
                ) return "apng"
            }
        }
        return null
    }

    /**
     * ★★ 解码总入口：动图走 `ImageDecoder.decodeDrawable`（Android 9+ 的 `AnimatedImageDrawable` 自己会跑帧），
     * 其余仍走 [decode]（静态、会按最长边缩）。Android 8 及以下没有动图解码器 ⇒ 只画首帧，如实写在说明里。
     */
    fun decodeAny(bytes: ByteArray): Decoded {
        val kind = animationKind(bytes)
        if (kind != null && Build.VERSION.SDK_INT >= 28) {
            val d = runCatching {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)))
            }.getOrNull()
            if (d is android.graphics.drawable.AnimatedImageDrawable) {
                return Decoded.Animated(d, d.intrinsicWidth, d.intrinsicHeight)
            }
        }
        val (bmp, why) = decode(bytes)
        return if (bmp != null) Decoded.Static(bmp) else Decoded.Fail(why)
    }

    /** 粗判 heif：ftyp 品牌里有 heic/heix/mif1（只用来说明"为什么解不开"） */
    fun isHeifGuess(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val head = String(bytes, 4, 8, Charsets.US_ASCII)
        return head.startsWith("ftyp") && listOf("heic", "heix", "mif1", "hevc", "heim").any { head.contains(it) }
    }
}

/** 解码结果的内存缓存（按来源字符串作键；一屏聊天用不了几张） */
private object ChatImageCache {
    private val lru = object : LruCache<String, Bitmap>(8) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "chat-image").apply { isDaemon = true } }

    fun get(key: String): Bitmap? = lru.get(key)
    fun put(key: String, bmp: Bitmap) { lru.put(key, bmp) }

    /** 只在 IO 线程做重活 */
    fun io(block: () -> Unit) = io.execute(block)
}

/**
 * 图片块（聊天气泡里用）。`spec` = markdown 图片括号里的东西。
 */
@Composable
fun ImageBlock(
    spec: String,
    alt: String = "",
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val src = remember(spec) { ChatImage.resolve(ctx, spec) }
    var bmp by remember(spec) { mutableStateOf<Bitmap?>(null) }
    var err by remember(spec) { mutableStateOf("") }
    var loading by remember(spec) { mutableStateOf(true) }
    var showFull by remember(spec) { mutableStateOf(false) }
    var remoteOk by remember(spec) { mutableStateOf(false) }
    // ★ 动图（GIF / 动 WebP / APNG）：Android 9+ 用 AnimatedImageDrawable，自己跑帧
    var anim by remember(spec) { mutableStateOf<android.graphics.drawable.AnimatedImageDrawable?>(null) }

    val isSvg = ChatImage.isSvg(spec)
    var svgText by remember(spec) { mutableStateOf<String?>(null) }

    LaunchedEffect(spec, remoteOk) {
        if (src is ChatImage.Src.Bad) { err = src.why; loading = false; return@LaunchedEffect }
        if (src is ChatImage.Src.RemoteSrc && !remoteOk) { loading = false; return@LaunchedEffect }
        ChatImageCache.get(spec)?.let { bmp = it; loading = false; return@LaunchedEffect }
        val (bytes, why) = withContext(Dispatchers.IO) {
            if (src is ChatImage.Src.RemoteSrc) {
                val got = runCatching {
                    val c = (java.net.URL(src.url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 10_000; readTimeout = 30_000
                        setRequestProperty("User-Agent", "Nephari/0.8.55 (Android)")
                    }
                    try {
                        if (c.responseCode !in 200..299) null
                        else c.inputStream.use { input ->
                            val buf = java.io.ByteArrayOutputStream()
                            val tmp = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(tmp)
                                if (n <= 0) break
                                total += n
                                if (total > ChatImage.MAX_BYTES) return@runCatching null
                                buf.write(tmp, 0, n)
                            }
                            buf.toByteArray()
                        }
                    } finally { c.disconnect() }
                }.getOrNull()
                (got ?: ByteArray(0)) to (if (got == null) "下载失败（链接/网络/太大）" else "")
            } else ChatImage.readBytes(ctx, src)
        }
        if (isSvg) {
            svgText = if (bytes == null || bytes.isEmpty()) null else String(bytes, Charsets.UTF_8)
            if (svgText == null) err = why.ifBlank { "svg 读不出来" }
            loading = false
            return@LaunchedEffect
        }
        if (bytes == null) { err = why.ifBlank { "读不出来" }; loading = false; return@LaunchedEffect }
        // ★ 动图那支必须回主线程建：AnimatedImageDrawable 的帧调度要 main Looper，
        //   在 IO 线程建出来会"静静地不播"（踩过：截两张屏一模一样）
        val decoded = withContext(if (ChatImage.animationKind(bytes) != null) Dispatchers.Main else Dispatchers.IO) {
            ChatImage.decodeAny(bytes)
        }
        when (decoded) {
            is ChatImage.Decoded.Static -> { bmp = decoded.bmp; ChatImageCache.put(spec, decoded.bmp) }
            is ChatImage.Decoded.Animated -> anim = decoded.drawable
            is ChatImage.Decoded.Fail -> err = decoded.why
        }
        loading = false
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            err.isNotBlank() -> Text(
                "⚠ 图片没画出来：$err",
                style = Neph.type.label,
                color = Neph.colors.danger,
                modifier = Modifier.padding(vertical = 4.dp),
            )
            loading -> Text("正在读图…", style = Neph.type.label, color = Neph.colors.muted)
            src is ChatImage.Src.RemoteSrc && !remoteOk -> Row(
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "🌐 网络图片（${runCatching { Uri.parse((src as ChatImage.Src.RemoteSrc).url).host }.getOrNull() ?: "?"}）",
                    style = Neph.type.body, modifier = Modifier.weight(1f),
                )
                Text(
                    "点一下加载",
                    style = Neph.type.body, color = Neph.colors.primary,
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .then(Modifier.pointerInput(spec) {
                            detectTapGesturesCompat { remoteOk = true }
                        }),
                )
            }
            isSvg && svgText != null -> SvgView(
                svg = svgText!!,
                modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 480.dp),
            )
            anim != null -> AnimatedBox(
                drawable = anim!!,
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(spec) { detectTapGesturesCompat { showFull = true } },
            )
            bmp != null -> StaticBox(
                bmp = bmp!!,
                alt = alt,
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(spec) { detectTapGesturesCompat { showFull = true } },
            )
        }
        if (alt.isNotBlank()) Text(alt, style = Neph.type.label, color = Neph.colors.muted)
    }

    if (showFull && (bmp != null || anim != null || (isSvg && svgText != null))) {
        FullScreenImage(
            bmp = bmp, anim = anim, svg = if (isSvg) svgText else null,
            onClose = { showFull = false },
        )
    }
}

/** 静态图：按宽高比占满可用宽度（最多 420dp 高），不靠内建像素高度 */
@Composable
private fun StaticBox(bmp: Bitmap, alt: String, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
        val ratio = bmp.height.toFloat() / bmp.width.coerceAtLeast(1)
        val h = (maxWidth * ratio).coerceAtMost(420.dp)
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = alt.ifBlank { "聊天里的图片" },
            modifier = Modifier
                .fillMaxWidth()
                .height(h)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)),
            contentScale = ContentScale.Fit,
        )
    }
}

/**
 * 动图：用 `ImageView` 装 `AnimatedImageDrawable` —— 帧由 drawable 自己推进，
 * ✗ 不用 Compose 每帧重组（那样小小一张 GIF 能吃掉一整条消息的预算）。
 * 高度按内建宽高比算，最多 420dp；离开组合时 `stop()`，别在后台空转。
 */
@Composable
private fun AnimatedBox(
    drawable: android.graphics.drawable.AnimatedImageDrawable,
    modifier: Modifier = Modifier,
) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
        val ratio = drawable.intrinsicHeight.toFloat() / drawable.intrinsicWidth.coerceAtLeast(1)
        val h = ((maxWidth.value * ratio).dp).coerceAtMost(420.dp)
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(h).clip(MaterialTheme.shapes.medium),
            factory = { ctx ->
                android.widget.ImageView(ctx).apply {
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setImageDrawable(drawable)
                    // ★ 显式 start：Compose 的 AndroidView 有时赶不上 setVisible(true) 那次回调，
                    //   不 start 就是"一张不动的首帧"（实测截两张屏一模一样）
                    runCatching { drawable.start() }
                }
            },
        )
        DisposableEffect(drawable) {
            onDispose { runCatching { drawable.stop() } }
        }
    }
}

/** tap 的小包装（避免到处 import detectTapGestures） */
internal suspend fun androidx.compose.ui.input.pointer.PointerInputScope.detectTapGesturesCompat(onTap: () -> Unit) {
    detectTapGestures(onTap = { onTap() })
}

/**
 * 全屏看图：双指缩放 + 拖动 + 点空白处关闭。
 * ★ 不做手势库：`detectTransformGestures` 一行够用（缩放 1~6 倍，双击无）。
 */
@Composable
private fun FullScreenImage(
    bmp: Bitmap?,
    anim: android.graphics.drawable.AnimatedImageDrawable?,
    svg: String?,
    onClose: () -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onClose) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Neph.colors.surfaceElevated)
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offset = if (scale <= 1.01f) Offset.Zero else offset + pan
                    }
                }
                .then(Modifier.pointerInput(Unit) { detectTapGesturesCompat { onClose() } }),
            contentAlignment = Alignment.Center,
        ) {
            val m = Modifier
                .fillMaxSize()
                .padding(8.dp)
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y)
            when {
                anim != null -> Box(m) { AnimatedBox(drawable = anim, modifier = Modifier.fillMaxSize()) }
                bmp != null -> Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "全屏图片",
                    modifier = m,
                    contentScale = ContentScale.Fit,
                )
                svg != null -> Box(m) { SvgView(svg = svg, modifier = Modifier.fillMaxSize()) }
            }
            Text(
                "点一下关闭 · 双指缩放",
                style = Neph.type.label,
                color = Neph.colors.muted,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp),
            )
        }
    }
}

/**
 * SVG 渲染：走 WebView（跟图表同一条路）——脚本关、禁网、不读文件（SVG 直接内联进 data URI）。
 * 高度按 viewBox 的宽高比算（`ChartLens` 那套 ResizeObserver 回报在这里没必要：SVG 自己会缩）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SvgView(svg: String, modifier: Modifier = Modifier) {
    var wv by remember { mutableStateOf<WebView?>(null) }
    val dataUrl = remember(svg) {
        "data:image/svg+xml;base64," + Base64.encodeToString(svg.toByteArray(), Base64.NO_WRAP)
    }
    val html = remember(dataUrl) {
        """
        <!doctype html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>html,body{margin:0;padding:0;background:transparent;overflow:hidden}
        img{width:100%;height:auto;display:block}</style></head>
        <body><img src="$dataUrl"></body></html>
        """.trimIndent()
    }
    AndroidView(
        modifier = modifier.fillMaxWidth(),
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                settings.javaScriptEnabled = false          // ★ svg 里的脚本一律不跑
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true           // ★ 禁网
                settings.domStorageEnabled = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = WebView.OVER_SCROLL_NEVER
                webViewClient = WebViewClient()
                loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                wv = this
            }
        },
        update = { view -> if (view.tag != html) { view.tag = html; view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) } },
    )
    DisposableEffect(Unit) {
        onDispose {
            wv?.let { it.stopLoading(); it.loadUrl("about:blank"); it.destroy() }
            wv = null
        }
    }
}
