package top.nephari.memory

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.LongBuffer
import kotlin.math.sqrt

/**
 * 本地向量模型（ONNX Runtime for Android）—— `MemoryStore.Embedder` 的实现
 *
 * ★ 分工：
 *   · **分词**：`NephariWordPiece`（纯 Kotlin，已与 HF 版对拍 20/20 一致 ✓）
 *   · **推理**：`libs/onnxruntime-android-*.aar`（本地文件依赖 ⇒ 构建机离线也能编）
 *   · **模型**：`ModelStore`（按需下载 + md5 校验）
 *
 * ★ 失败即降级（判据⑦）：这里任何一步失败 ⇒ `embed()` 返回 null ⇒ 检索退回关键词，
 *   **不是「没有记忆」**。
 */
class OnnxEmbedder(private val ctx: Context) : MemoryStore.Embedder {

    private val TAG = "NephariOrt"
    override val dim: Int = ModelStore.DIM
    /** ★ 身份：内置模型的 id（云端实现写云端模型 id，见 HttpEmbedder） */
    override val modelId: String = ModelStore.MODEL_ID

    private var env: OrtEnvironment? = null
    private var sess: OrtSession? = null
    private var hasTokenTypeIds = false

    @Volatile var ready: Boolean = false
        private set

    /** `MemoryStore.Embedder` 的就绪判据（模型已加载成功） */
    override fun isReady(): Boolean = ready

    /** 加载模型（调用方放后台线程）；失败返回 false，不抛 */
    fun load(): Boolean {
        return try {
            if (!ModelStore.isReady(ctx)) {
                Log.i(TAG, "模型未就绪：" + ModelStore.describe(ctx))
                return false
            }
            if (!NephariWordPiece.loaded) {
                try {
                    val vt = ctx.assets.open("nephari-vocab.txt").bufferedReader().use { it.readText() }
                    NephariWordPiece.load(vt)
                } catch (t: Throwable) {
                    Log.e(TAG, "词表加载失败（assets/nephari-vocab.txt）", t); return false
                }
            }
            val e = OrtEnvironment.getEnvironment()
            val opt = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val s = e.createSession(ModelStore.path(ctx).absolutePath, opt)
            env = e; sess = s
            hasTokenTypeIds = s.inputNames.contains("token_type_ids")
            ready = true
            Log.i(TAG, "ONNX 就绪 ✓ 输入=" + s.inputNames + " 维度=$dim")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "ONNX 加载失败（将退回关键词检索）", t); false
        }
    }

    /** @return 512 维单位向量；任一步失败 ⇒ null（调用方退回关键词） */
    override fun embed(text: String): FloatArray? {
        if (!ready) return null
        val e = env ?: return null
        val s = sess ?: return null
        var idsT: OnnxTensor? = null
        var maskT: OnnxTensor? = null
        var ttT: OnnxTensor? = null
        return try {
            val (ids, mask) = NephariWordPiece.encode(text, 512)
            val n = ids.size.toLong()
            val idsL = LongArray(ids.size) { ids[it].toLong() }
            val maskL = LongArray(mask.size) { mask[it].toLong() }
            idsT = OnnxTensor.createTensor(e, LongBuffer.wrap(idsL), longArrayOf(1, n))
            maskT = OnnxTensor.createTensor(e, LongBuffer.wrap(maskL), longArrayOf(1, n))
            val feeds = HashMap<String, OnnxTensor>()
            feeds["input_ids"] = idsT
            feeds["attention_mask"] = maskT
            if (hasTokenTypeIds) {
                ttT = OnnxTensor.createTensor(e, LongBuffer.wrap(LongArray(ids.size)), longArrayOf(1, n))
                feeds["token_type_ids"] = ttT
            }
            s.run(feeds).use { out ->
                @Suppress("UNCHECKED_CAST")
                val arr = out.get(0).value as Array<Array<FloatArray>>   // [1][seq][dim]
                val v = arr[0][0]                                        // ★ BGE 用 CLS pooling
                var sq = 0f
                for (x in v) sq += x * x
                val norm = sqrt(sq) + 1e-9f
                FloatArray(v.size) { v[it] / norm }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "推理失败（这条退回关键词）", t); null
        } finally {
            runCatching { idsT?.close() }
            runCatching { maskT?.close() }
            runCatching { ttT?.close() }
        }
    }

    fun close() {
        runCatching { sess?.close() }
        ready = false
    }
}
