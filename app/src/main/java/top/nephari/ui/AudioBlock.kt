package top.nephari.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.sqrt

/**
 * ★★ beta 0.5.4：**音频块 = 语音条**（2026-11-27；作者：「能不能做成音频条啊 你这个好难看」）
 *
 * 之前那版是一张卡片（大圆键 ＋ 进度条 ＋ 两行字），确实笨重。这一版照**App 自己已有的语音条**
 * （`ChatScreen.VoiceMessage` ＋ `Wave`）重做：**一行**搞定 —— 小圆键 · 波形 · 时长，波形可拖定位。
 *
 * 波形口径（跟语音条一致，✗ 不假装是真的）：
 *  · **WAV（PCM16）**：真读数据算 RMS 包络（40 段）—— 这个能诚实做到，就做真的；
 *  · 其余容器（mp3/m4a/ogg…）：`MediaPlayer` 不给 PCM，只能画**示意波形**，尾巴上标一个小「示意」。
 *  · 示意波形从来源字符串派生（同一条音频每次画一样，不会跳）。
 *
 * 支持格式与来源不变（见 [AudioKind] / [ChatImage.resolve]）：本地文件（只许 App 目录）/
 * `content://` / `data:audio;base64`（落缓存再播）/ `http(s)`（点播放才下载）。
 * 全页只允许一条在播（[AudioFocus]）。
 */
object AudioKind {
    private val ext = setOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr", "mid", "midi")

    /** 是不是音频（按扩展名 / data URI 的 mime 判） */
    fun isAudio(spec: String, mime: String = ""): Boolean {
        val s = spec.lowercase()
        if (mime.contains("audio")) return true
        if (s.startsWith("data:audio")) return true
        val bare = s.substringBefore('?').substringBefore('#')
        val e = bare.substringAfterLast('.', "")
        return e in ext
    }

    fun isWav(spec: String): Boolean {
        val bare = spec.lowercase().substringBefore('?').substringBefore('#')
        return bare.endsWith(".wav") || bare.startsWith("data:audio/wav") || bare.startsWith("data:audio/x-wav")
    }
}

/** 波形：40 段，与语音条同一个数量级 */
object WaveBars {
    const val N = 40

    /** 示意波形（从键名派生：同一条音频每次都一样） */
    fun pseudo(key: String): List<Float> {
        var h = key.hashCode()
        return List(N) { i ->
            h = h * 31 + i
            val v = (h % 100 + 100) % 100 / 100f
            0.25f + v * 0.7f
        }
    }

    /**
     * WAV(PCM16) 真波形：按 40 段算 RMS，再按最大值归一。
     * 读不出/不是 16bit PCM ⇒ null（调用方退回示意波形，✗ 不硬画）。
     */
    fun fromWav(bytes: ByteArray): List<Float>? {
        val parsed = top.nephari.speech.Wav.parse(bytes) ?: return null
        val (pcm, _, channels) = parsed
        if (pcm.isEmpty() || channels <= 0) return null
        val frame = 2 * channels
        val frames = pcm.size / frame
        if (frames < N) return null
        val per = (frames / N).coerceAtLeast(1)
        val out = ArrayList<Float>(N)
        for (i in 0 until N) {
            var sum = 0.0
            var cnt = 0
            var f = i * per
            val end = minOf((i + 1) * per, frames)
            while (f < end) {
                val off = f * frame
                val lo = pcm[off].toInt() and 0xff
                val hi = pcm[off + 1].toInt()
                val s = ((hi shl 8) or lo).toShort().toInt()
                sum += s.toDouble() * s.toDouble()
                cnt++
                f++
            }
            out += if (cnt == 0) 0.1f else (sqrt(sum / cnt) / 32768.0).toFloat()
        }
        val max = out.maxOrNull() ?: return null
        if (max <= 0.0001f) return null
        return out.map { (it / max).coerceIn(0.08f, 1f) }
    }
}

/** 全局只能一条在播（点新的自动停旧的，界面也跟着停） */
private object AudioFocus {
    private var current: MediaPlayer? = null
    var playingKey by mutableStateOf<String?>(null)
    fun take(key: String, mp: MediaPlayer?) {
        if (current != null && current !== mp) runCatching { current?.pause() }
        current = mp
        playingKey = key
    }
    fun release(key: String, mp: MediaPlayer?) {
        if (current === mp) { current = null; if (playingKey == key) playingKey = null }
    }
}

/** 音频块（聊天气泡里用）—— 一行语音条。`spec` = markdown 括号里的东西 */
@Composable
fun AudioBlock(spec: String, alt: String = "", modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val src = remember(spec) { ChatImage.resolve(ctx, spec) }

    var mp by remember(spec) { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember(spec) { mutableStateOf(false) }
    var durationMs by remember(spec) { mutableIntStateOf(0) }
    var positionMs by remember(spec) { mutableIntStateOf(0) }
    var err by remember(spec) { mutableStateOf("") }
    var preparing by remember(spec) { mutableStateOf(false) }
    var remoteOk by remember(spec) { mutableStateOf(false) }
    var realBars by remember(spec) { mutableStateOf<List<Float>?>(null) }
    var scrubMs by remember(spec) { mutableStateOf<Int?>(null) }

    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun release() {
        AudioFocus.release(spec, mp)
        runCatching { mp?.stop() }
        runCatching { mp?.release() }
        mp = null
        playing = false
    }

    DisposableEffect(spec) { onDispose { release() } }

    // ★ WAV 才有的真波形：后台解析（读不出就一直是示意）
    LaunchedEffect(spec) {
        if (realBars != null || !AudioKind.isWav(spec)) return@LaunchedEffect
        val bytes = withContextIO {
            when (src) {
                is ChatImage.Src.FileSrc -> runCatching { src.file.readBytes() }.getOrNull()
                is ChatImage.Src.ContentSrc -> runCatching {
                    ctx.contentResolver.openInputStream(src.uri)?.use { it.readBytes() }
                }.getOrNull()
                is ChatImage.Src.DataSrc -> src.bytes
                else -> null
            }
        }
        if (bytes != null && bytes.size <= 32 * 1024 * 1024) realBars = WaveBars.fromWav(bytes)
    }

    // 别人开始播 ⇒ 自己停下（界面同步，别两条都亮"暂停"）
    LaunchedEffect(AudioFocus.playingKey) {
        val k = AudioFocus.playingKey
        if (k != null && k != spec && playing) {
            runCatching { mp?.pause() }
            playing = false
        }
    }

    // 进度：只在播的时候每 200ms 拉一次
    LaunchedEffect(playing, spec) {
        while (playing) {
            positionMs = runCatching { mp?.currentPosition ?: 0 }.getOrDefault(0)
            delay(200)
        }
    }

    /** 解析出 MediaPlayer 能吃的位置（本地路径 / content uri / 缓存临时文件）；失败给一句原因 */
    fun locate(): Pair<String?, String> = when (src) {
        is ChatImage.Src.FileSrc -> src.file.absolutePath to ""
        is ChatImage.Src.ContentSrc -> src.uri.toString() to ""
        is ChatImage.Src.DataSrc -> runCatching {
            val f = File(ctx.cacheDir, "audio-" + Integer.toHexString(spec.hashCode()) + ".bin")
            if (!f.isFile) f.writeBytes(src.bytes)
            f.absolutePath
        }.getOrNull().let { it to (if (it == null) "写不了临时文件" else "") }
        is ChatImage.Src.RemoteSrc -> runCatching {
            val f = File(ctx.cacheDir, "audio-" + Integer.toHexString(spec.hashCode()) + ".bin")
            if (f.isFile) return@runCatching f.absolutePath
            val c = (java.net.URL(src.url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 30_000
                setRequestProperty("User-Agent", "Nephari/0.8.55 (Android)")
            }
            try {
                if (c.responseCode !in 200..299) null
                else c.inputStream.use { input -> f.outputStream().use { out -> input.copyTo(out) }; f.absolutePath }
            } finally { c.disconnect() }
        }.getOrNull().let { it to (if (it == null) "下载失败（链接/网络）" else "") }
        is ChatImage.Src.Bad -> null to src.why
    }

    /**
     * ★ 先把播放器准备好（**只 prepare、不播**）：这样没点之前就能显示真实时长，
     * 点了立刻出声（✗ 不用等一次 prepare 才"准备中…"）。失败也在这里如实记下来。
     */
    fun ensurePrepared(thenPlay: Boolean) {
        if (mp != null) {
            if (thenPlay) {
                AudioFocus.take(spec, mp)
                runCatching { mp?.start() }
                playing = true
            }
            return
        }
        preparing = true
        err = ""
        Thread {
            val (location, why) = locate()
            if (location == null) {
                main.post { err = why.ifBlank { "找不到这段音频" }; preparing = false }
                return@Thread
            }
            val player = MediaPlayer()
            val ok = runCatching {
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                if (location.startsWith("content://")) player.setDataSource(ctx, Uri.parse(location))
                else player.setDataSource(location)
                player.prepare()
                true
            }.getOrDefault(false)
            if (!ok) {
                runCatching { player.release() }
                main.post { err = "这段音频播不了（容器/编码不支持？）"; preparing = false }
                return@Thread
            }
            val dur = runCatching { player.duration }.getOrDefault(0)
            player.setOnCompletionListener {
                playing = false
                positionMs = 0
                if (AudioFocus.playingKey == spec) AudioFocus.playingKey = null
                runCatching { it.seekTo(0) }
            }
            player.setOnErrorListener { _, _, _ ->
                main.post { err = "播放出错（解码失败）"; playing = false }
                true
            }
            main.post {
                mp = player
                durationMs = dur
                preparing = false
                if (thenPlay) {
                    AudioFocus.take(spec, player)
                    runCatching { player.start() }
                    playing = true
                }
            }
        }.start()
    }

    // ★ 一进屏幕就 prepare（拿到时长、也能早点发现播不了）；不自动播
    LaunchedEffect(spec) {
        if (src !is ChatImage.Src.RemoteSrc) ensurePrepared(thenPlay = false)
    }

    fun startPlayback() {
        (src as? ChatImage.Src.Bad)?.let { err = it.why; return }
        ensurePrepared(thenPlay = true)
    }

    val cs = MaterialTheme.colorScheme
    val pseudoBars = remember(spec) { WaveBars.pseudo(spec) }
    val bars = realBars ?: pseudoBars
    val progress = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val previewMs = scrubMs
    val shownProgress = previewMs?.let { if (durationMs > 0) (it.toFloat() / durationMs).coerceIn(0f, 1f) else 0f }
        ?: progress

    Column(modifier.widthIn(max = 320.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 小圆键（视觉 32dp，触达 48dp）
            Box(
                Modifier
                    .size(48.dp)
                    .a11yButton(if (playing) "暂停" else "播放", alt.ifBlank { "音频" })
                    .clickable {
                        when {
                            preparing -> {}
                            mp == null -> {
                                if (src is ChatImage.Src.RemoteSrc && !remoteOk) remoteOk = true
                                startPlayback()
                            }
                            playing -> { runCatching { mp?.pause() }; playing = false; AudioFocus.playingKey = null }
                            else -> {
                                AudioFocus.take(spec, mp)
                                runCatching { mp?.start() }
                                playing = true
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(cs.primary)
                        .a11yDecorative(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            preparing -> "…"
                            playing -> "⏸"
                            else -> "▶"
                        },
                        color = cs.onPrimary, style = Neph.type.bodyStrong,
                    )
                }
            }
            // 波形可拖定位（时长未知时不可拖）
            Wave(
                bars = bars,
                progress = shownProgress,
                interactive = durationMs > 0,
                height = 20.dp,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                onScrubStart = { },
                onScrub = { frac ->
                    if (durationMs > 0) {
                        val ms = (frac * durationMs).toInt().coerceIn(0, durationMs)
                        scrubMs = ms
                    }
                },
                onScrubEnd = {
                    val ms = scrubMs
                    scrubMs = null
                    if (ms != null) {
                        runCatching { mp?.seekTo(ms) }
                        positionMs = ms
                    }
                },
            )
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    when {
                        previewMs != null -> fmt(previewMs)
                        preparing -> "准备…"
                        else -> fmt(if (durationMs > 0) durationMs else 0)
                    },
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                // ★ 跟语音条一个规矩：不是真波形就如实标「示意」
                if (realBars == null) {
                    Text("示意", style = Neph.type.label, color = Neph.colors.muted)
                }
            }
        }
        if (err.isNotBlank()) {
            Text("⚠ $err", style = Neph.type.label, color = Neph.colors.danger, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
        } else if (src is ChatImage.Src.RemoteSrc && !remoteOk) {
            Text(
                "🌐 网络音频（点播放会先下载）",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        } else if (alt.isNotBlank()) {
            Text(
                alt, style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        }
    }
}

private suspend fun <T> withContextIO(block: () -> T): T =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { block() }

private fun fmt(ms: Int): String {
    if (ms <= 0) return "--:--"
    val total = ms / 1000
    return "%d:%02d".format(total / 60, total % 60)
}
