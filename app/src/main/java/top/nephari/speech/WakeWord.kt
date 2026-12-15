package top.nephari.speech

import android.content.Context
import top.nephari.Prefs
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * ★★ 2026-10-17（B8 · 作者）：**离线语音唤醒**（本地 KWS，不上传音频）。
 *
 * 为什么是 Vosk：
 *   sherpa-onnx 的 KWS 更轻（模型 3–5MB），但它**没有现成 Android 包**
 *   （Maven 上没有 `com.k2fsa.*`，GitHub release 只出 linux 产物，`android-libs` tag 也不存在）
 *   ⇒ 要用得自己 NDK 编；Vosk 的 AAR 在 Maven Central 上，且**语法白名单**能做到同样的事：
 *   用户随便写一句中文 → 变成"只认这几句"的识别器 ⇒ 任意唤醒词、保存即生效、**不用录音训练**。
 *
 * 代价（如实写在设置页）：模型 44MB（首次启用下载）、一直听麦克风 ⇒ 耗电、误唤醒；
 *   ★ 音频**不出本机**（Vosk 全离线），这点比云端唤醒干净。
 */
object WakeWord {

    /** `vosk-model-small-cn-0.22`（中文小模型，43.9MB） */
    const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip"
    private const val MODEL_DIR_NAME = "vosk-model-cn"

    fun modelDir(ctx: Context): File = File(ctx.filesDir, MODEL_DIR_NAME)
    fun isReady(ctx: Context): Boolean = File(modelDir(ctx), "am/final.mdl").exists() ||
        File(modelDir(ctx), "conf/model.conf").exists()

    /** 下载 + 解压（阻塞；在 IO 线程调）。onProgress 0..1（-1 = 未知总长） */
    fun download(ctx: Context, onProgress: (Int, Long) -> Unit): Result<Unit> = runCatching {
        val tmp = File(ctx.cacheDir, "vosk-model.zip")
        val conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000
            instanceFollowRedirects = true
        }
        conn.inputStream.use { input ->
            val total = conn.contentLengthLong
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var read: Long = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    read += n
                    onProgress(if (total > 0) ((read * 100) / total).toInt() else -1, read)
                }
            }
        }
        // 解压：zip 里有一层 `vosk-model-small-cn-0.22/…` ⇒ 剥掉第一层
        val dest = modelDir(ctx)
        dest.listFiles()?.forEach { it.deleteRecursively() }
        ZipInputStream(tmp.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val name = e.name.substringAfter('/', "")
                if (name.isEmpty()) continue
                val f = File(dest, name)
                if (e.isDirectory) f.mkdirs() else {
                    f.parentFile?.mkdirs()
                    f.outputStream().use { zin.copyTo(it) }
                }
            }
        }
        tmp.delete()
        Unit
    }

    /**
     * ★★ 2026-10-17：**从本地 zip 导入模型**（网络慢/离线时用：电脑上下好 zip 拷进手机再选它）。
     *   zip 结构与官方一致（第一层目录会被剥掉）。
     */
    fun importZip(ctx: Context, input: java.io.InputStream): Result<Unit> = runCatching {
        val dest = modelDir(ctx)
        dest.listFiles()?.forEach { it.deleteRecursively() }
        ZipInputStream(input.buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val name = e.name.substringAfter('/', "")
                if (name.isEmpty()) continue
                val f = File(dest, name)
                if (e.isDirectory) f.mkdirs() else {
                    f.parentFile?.mkdirs()
                    f.outputStream().use { zin.copyTo(it) }
                }
            }
        }
        Unit
    }

    /** 唤醒后用一次性的识别器跑"唤醒后那一句"（与语音会话共用同一条 ASR 线，这里只管开关） */
    fun grammar(phrases: List<String>): String {
        val arr = org.json.JSONArray()
        phrases.map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
        return arr.toString()
    }
}

/**
 * ★ 监听循环：模型加载 → SpeechService（Vosk 自己开 AudioRecord）→ 命中唤醒词回调。
 *   ★ 只做"听关键词"，识别结果**不落库、不上传**（Vosk 全离线）；命中后把音频流交给上层（语音会话）。
 */
class WakeWordEngine(
    private val ctx: Context,
    private val phrases: List<String>,
    private val onWake: (String) -> Unit,
    private val onState: (String) -> Unit,
) {
    private var speech: SpeechService? = null
    private var model: Model? = null
    @Volatile private var closed = false
    @Volatile private var lastHitAt = 0L

    fun start() {
        if (closed) return
        if (!WakeWord.isReady(ctx)) { onState("模型还没下载"); return }
        onState("加载模型…")
        runCatching {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val m = Model(WakeWord.modelDir(ctx).absolutePath)
            model = m
            val rec = Recognizer(m, 16000.0f)
            rec.setGrammar(WakeWord.grammar(phrases))
            val ss = SpeechService(rec, 16000.0f)
            speech = ss
            ss.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) = check(hypothesis)
                override fun onResult(hypothesis: String?) = check(hypothesis)
                override fun onFinalResult(hypothesis: String?) = check(hypothesis)
                override fun onError(exception: Exception?) = onState("识别出错：${exception?.message}")
                override fun onTimeout() = onState("麦克风超时")
            })
            onState("正在听「${phrases.firstOrNull() ?: "唤醒词"}」")
        }.onFailure { onState("启动失败：${it.message}") }
    }

    private fun check(hypothesis: String?) {
        if (hypothesis.isNullOrBlank()) return
        val text = runCatching {
            val o = JSONObject(hypothesis)
            o.optString("partial").ifBlank { o.optString("text") }
        }.getOrDefault("")
        if (text.isBlank()) return
        val hit = phrases.any { p -> text.replace(" ", "").contains(p.replace(" ", "")) }
        if (!hit) return
        val now = System.currentTimeMillis()
        // 3 秒内不重复触发（同一句话会被 partial/final 报好几次）
        if (now - lastHitAt < 3000) return
        lastHitAt = now
        onWake(text)
    }

    fun stop() {
        closed = true
        runCatching { speech?.stop() }
        runCatching { speech?.shutdown() }
        speech = null
        runCatching { model?.close() }
        model = null
    }
}


// ============================================================
// ★★ 2026-10-17（作者 · B8 定稿）：**sherpa-onnx KWS 引擎**（真·专用唤醒模型）
//   为什么换掉 Vosk：Vosk 是"通用 ASR 认出来再看有没有这个词"，模型 44MB；
//   sherpa 的 KWS 专用模型（zh-en 3M）只有 33MB 且是"只认关键词"的训练目标。
//   ★ 模型与 so 都已在包内（assets/kws-model + jniLibs/arm64-v8a），不下载。
//   ★ 关键词文件运行时生成（KeywordEncoder：汉字→拼音、英文→CMU 音素）。
// ============================================================
class SherpaKwsEngine(
    private val ctx: android.content.Context,
    private val phrases: List<String>,
    private val onWake: (String) -> Unit,
    private val onState: (String) -> Unit,
) {
    private var spotter: com.k2fsa.sherpa.onnx.KeywordSpotter? = null
    private var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
    private var record: android.media.AudioRecord? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    /** 模型文件从 assets 拷到 filesDir（onnx 要文件路径，不能直接读压缩过的 asset） */
    private fun prepareModel(): java.io.File {
        val dir = java.io.File(ctx.filesDir, "kws-model")
        val need = listOf(
            "encoder-epoch-13-avg-2-chunk-8-left-64.int8.onnx",
            "joiner-epoch-13-avg-2-chunk-8-left-64.int8.onnx",
            "decoder-epoch-13-avg-2-chunk-8-left-64.onnx",
            "tokens.txt",
        )
        if (need.all { java.io.File(dir, it).exists() }) return dir
        dir.mkdirs()
        need.forEach { name ->
            runCatching {
                ctx.assets.open("kws-model/$name").use { i ->
                    java.io.File(dir, name).outputStream().use { o -> i.copyTo(o) }
                }
            }
        }
        return dir
    }

    /** 关键词文件：一行一个 `token token … @原文` */
    private fun keywordsFile(): java.io.File {
        val f = java.io.File(ctx.cacheDir, "kws-keywords.txt")
        val lines = phrases.mapNotNull { p ->
            runCatching { top.nephari.speech.KeywordEncoder.encode(ctx, p) }.getOrNull()
        }
        f.writeText(lines.joinToString("\n"))
        return f
    }

    fun start() {
        if (running) return
        onState("加载 KWS 模型…")
        running = true
        thread = Thread {
            // ★★ 2026-10-17（真机 SIGSEGV 修）：命中后**不能**在循环里直接回调 onWake ——
            //   服务侧的 onWake 会立刻 engine.stop()，把 spotter 释放掉；回到循环再 sp.reset(st)
            //   就是拿已释放的指针去调 native ⇒ fatal signal 11（真机复现：放一句「尼法瑞」必崩）。
            //   改成：循环里只记下关键词并退出，释放完再回调。
            var woke: String? = null
            runCatching {
                val model = prepareModel()
                val kw = keywordsFile()
                val cfg = com.k2fsa.sherpa.onnx.KeywordSpotterConfig(
                    featConfig = com.k2fsa.sherpa.onnx.FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = com.k2fsa.sherpa.onnx.OnlineModelConfig(
                        transducer = com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig(
                            encoder = java.io.File(model, "encoder-epoch-13-avg-2-chunk-8-left-64.int8.onnx").absolutePath,
                            decoder = java.io.File(model, "decoder-epoch-13-avg-2-chunk-8-left-64.onnx").absolutePath,
                            joiner = java.io.File(model, "joiner-epoch-13-avg-2-chunk-8-left-64.int8.onnx").absolutePath,
                        ),
                        tokens = java.io.File(model, "tokens.txt").absolutePath,
                        numThreads = 2,
                    ),
                    keywordsFile = kw.absolutePath,
                    // ★★ 2026-10-17（对照实测后定）：同一段真机录音离线复跑，
                    //   score=1.5 → 2/6 命中；3.0 → 3/6；6.0 → 4/6（新老模型一致）。
                    //   误唤醒对照：「今天天气不错我们出去走走吧」「尼法」在 6.0 也是 0 次。
                    //   ⇒ 现在由设置页的「灵敏度」滑块决定（1..5 → 1.5 / 3 / 4.5 / 6 / 9）
                    keywordsScore = Prefs.wakeScore,
                    keywordsThreshold = 0.05f,
                )
                val sp = com.k2fsa.sherpa.onnx.KeywordSpotter(null, cfg)
                spotter = sp
                val st = sp.createStream()
                stream = st

                val sampleRate = 16000
                val minBuf = android.media.AudioRecord.getMinBufferSize(
                    sampleRate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT,
                )
                val rec = android.media.AudioRecord(
                    // ★★ 2026-10-17（对照实测）：MIC 与 VOICE_RECOGNITION 各录同一 6 句，
                    //   离线跑模型：VR 3/6、MIC 2/6（score=1.5）；score=6 时两者都 4/6
                    //   ⇒ 采集源差异不大，**没证据就别改**，回到 VOICE_RECOGNITION。
                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, sampleRate / 5 * 2),
                )
                record = rec
                rec.startRecording()
                onState("正在听「${phrases.firstOrNull() ?: "唤醒词"}」（sherpa KWS）")

                val buf = ShortArray(sampleRate / 10)   // 100ms 一块
                // ★ 2026-10-17：采集自检 —— 每 5 秒报一次 RMS/块数（确认麦克风真的在采，而不是"服务在跑"）
                var chunks = 0L
                var lastLog = System.currentTimeMillis()
                var peak = 0.0
                // ★★ 2026-10-17：**每块处理耗时**也要看 —— 真机实时命中率明显低于"同段音频离线复跑"，
                //   最可能的解释就是这条循环跟不上实时（读+推理 > 100ms/块 ⇒ 采集缓冲溢出、丢音频）。
                //   ⇒ 每 5 秒一并报：平均/最大耗时、以及"这块是满的 100ms 还是被削短的"。
                var workNs = 0L
                var workMaxNs = 0L
                var shortChunks = 0L
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val f = FloatArray(n) { buf[it] / 32768.0f }
                    chunks++
                    if (n < buf.size) shortChunks++
                    runCatching {
                        var acc = 0.0
                        for (v in f) acc += v * v
                        val rms = Math.sqrt(acc / f.size)
                        if (rms > peak) peak = rms
                    }
                    val t0 = System.nanoTime()
                    st.acceptWaveform(f, sampleRate)
                    while (sp.isReady(st)) sp.decode(st)
                    val r = sp.getResult(st)
                    val dt = System.nanoTime() - t0
                    workNs += dt
                    if (dt > workMaxNs) workMaxNs = dt
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastLog >= 5000) {
                        val avg = workNs / 1_000_000.0 / chunks.coerceAtLeast(1)   // ms/块
                        android.util.Log.i(
                            "NephosKws",
                            "采集自检：块=$chunks RMS峰值=%.4f 服务=$running ｜ 每块耗时 平均%.0fms 最大%dms ｜ 短块=$shortChunks".format(peak, avg, workMaxNs / 1_000_000),
                        )
                        lastLog = nowMs; peak = 0.0; workNs = 0; workMaxNs = 0; shortChunks = 0; chunks = 0
                    }
                    if (r.keyword.isNotBlank()) {
                        woke = r.keyword
                        running = false          // ★ 自己退出循环；回调放到收尾之后
                    }
                }
            }.onFailure { e ->
                onState("启动失败：${e.javaClass.simpleName} ${e.message ?: ""}".take(80))
                running = false
            }
            // ★ 收尾：先彻底放开 native 对象（麦克风 / spotter / 流），**最后**才回调 ——
            //   否则 onWake 里的 stop() 会和本线程抢同一个 spotter。
            runCatching { record?.stop(); record?.release() }
            record = null
            runCatching { spotter?.release() }
            spotter = null
            stream = null
            woke?.let { onWake(it) }
        }.apply { name = "kws"; isDaemon = true }.also { it.start() }
    }

    fun stop() {
        running = false
        runCatching { record?.stop(); record?.release() }
        record = null
        // ★ 自己就是那条音频线程时别 join 自己（会白等 800ms）
        if (Thread.currentThread() !== thread) runCatching { thread?.join(800) }
        runCatching { spotter?.release() }
        spotter = null
        stream = null
    }
}
