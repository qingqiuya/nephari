package top.nephari.speech

/**
 * WAV 读写小工具 —— **零依赖**（不引 TTS/音频库）。
 *
 * 为什么需要它：口径要求「系统兜底与云端走同一个接口」——
 *   · 系统 TTS 只能 `synthesizeToFile` ⇒ **出 WAV 文件**；
 *   · 云端 TTS（OpenAI 兼容 `/audio/speech`）也能 `response_format=wav`；
 *   · 云端 ASR（`/audio/transcriptions`）要我们**自己录一段 WAV 上传**。
 * ⇒ 两头都归一到「**16bit PCM + 采样率 + 声道**」，上层播放器只认这一种。
 *
 * 只处理 16bit PCM（系统 TTS 与 speech 接口的实际情况）；遇到其它位深 ⇒ 返回 null，
 * 由调用方**如实报错**（不猜、不放垃圾数据进播放器）。
 */
object Wav {

    const val HEADER = 44

    /** PCM ⇒ WAV 字节（16bit，头部 44 字节） */
    fun encodePcm16(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val byteRate = sampleRate * channels * 2
        val out = ByteArray(HEADER + pcm.size)
        fun str(off: Int, s: String) { for (i in s.indices) out[off + i] = s[i].code.toByte() }
        fun i32(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte(); out[off + 1] = ((v shr 8) and 0xff).toByte()
            out[off + 2] = ((v shr 16) and 0xff).toByte(); out[off + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun i16(off: Int, v: Int) { out[off] = (v and 0xff).toByte(); out[off + 1] = ((v shr 8) and 0xff).toByte() }
        str(0, "RIFF"); i32(4, 36 + pcm.size); str(8, "WAVE"); str(12, "fmt ")
        i32(16, 16); i16(20, 1); i16(22, channels); i32(24, sampleRate); i32(28, byteRate)
        i16(32, channels * 2); i16(34, 16); str(36, "data"); i32(40, pcm.size)
        System.arraycopy(pcm, 0, out, HEADER, pcm.size)
        return out
    }

    /** WAV ⇒ (PCM, 采样率, 声道)；非 16bit / 认不出来 ⇒ null（调用方如实报错） */
    fun parse(bytes: ByteArray): Triple<ByteArray, Int, Int>? {
        if (bytes.size < HEADER) return null
        if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null
        var pos = 12
        var bits = 16
        var channels = 1
        var sampleRate = 16000
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = le32(bytes, pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    channels = le16(bytes, body + 2)
                    sampleRate = le32(bytes, body + 4)
                    bits = le16(bytes, body + 14)
                }
                "data" -> {
                    if (bits != 16) return null
                    val end = minOf(bytes.size, body + size)
                    if (end <= body) return null
                    return Triple(bytes.copyOfRange(body, end), sampleRate, channels)
                }
            }
            pos = body + size + (size and 1)   // 块按偶数字节对齐
        }
        return null
    }

    /** 估算时长（ms） */
    fun durationMs(pcmBytes: Int, sampleRate: Int, channels: Int): Long {
        if (sampleRate <= 0 || channels <= 0) return 0L
        return pcmBytes.toLong() * 1000L / (sampleRate.toLong() * channels * 2L)
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    private fun le16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
}
