package top.nephari.memory

import android.content.Context
import android.util.Log
import top.nephari.EmbedSource
import top.nephari.Prefs

/** 云端试调结果：成功给向量；失败给**人话原因**（超时 / 401 / 维度不对…） */
sealed class CloudResult {
    class Ok(val vec: FloatArray) : CloudResult()
    class Err(val reason: String) : CloudResult()
}

/**
 * embedding 来源装配 —— 「一个开关 + 三级回落」（45 号）
 *
 * ```
 * 选「云端」且**测通**  → 云端（HttpEmbedder，身份 = 云端模型 id）
 * 云端没配 / 没测通      → 内置（OnnxEmbedder，身份 = bge-small-zh-v1.5-int8）
 * 内置也不可用          → 关键词（embedder = null，检索写死能退回）
 * ```
 *
 * ★★ 两条硬口径：
 *   1. **云端与内置的向量不能混**（不同模型 = 不同语义空间，混着比余弦**不报错**）——
 *      靠 `embedding_model` / `embedding_dim` 实现：检索时**只用与当前身份匹配的向量**，
 *      不匹配的视为没向量（`MemoryStore.loadVector`），并让 `ensureVectors` 重算。
 *   2. **机密**：apiKey 只在 `Prefs`（磁盘仅此一处），本文件 / HttpResponse 相关日志一律打码。
 */
object EmbeddingSource {

    private const val TAG = "NephariEmb"

    /** ★ 打码兜底：任何要打出去/返出去的字符串都过一遍（key 为空就直接放行） */
    fun scrub(key: String, s: String): String = if (key.isBlank()) s else s.replace(key, "***")

    data class CloudTest(val ok: Boolean, val dim: Int, val reason: String)

    // ───────────────────────── 装配（唯一入口）─────────────────────────

    /**
     * 按 `Prefs.embedSource` + `Prefs.embedCloudOk` 装配 embedder，装给 MemoryStore，
     * 并补算与当前身份不符的向量。**放后台线程调**（会读模型 / 走网络）。
     * @return 生效描述（给日志/UI）
     */
    fun apply(ctx: Context): String {
        val want = Prefs.embedSource
        // ★★ 2026-10-17（作者）：只有两种 —— 本地模型 / 纯文本
        //   纯文本 ⇒ 不装 embedder（MemoryStore 走关键词/bigram 那条路）
        //   老配置 CLOUD ⇒ 当 LOCAL（云端向量不再用）
        val emb: MemoryStore.Embedder? = if (want == EmbedSource.TEXT) null else buildLocal(ctx)
        MemoryStore.setEmbedder(emb)

        val eff = when {
            emb == null -> "关键词"
            emb is HttpEmbedder -> "云端"
            else -> "内置"
        }
        val desc = if (emb == null) "关键词（内置也不可用）" else "$eff model=${emb.modelId} dim=${emb.dim}"
        if (want == EmbedSource.CLOUD && emb !is HttpEmbedder)
            Log.i(TAG, "来源=云端，但未测通/未配置 ⇒ 回落（$desc），不是退关键词")
        if (want == EmbedSource.LOCAL && emb == null)
            Log.i(TAG, "来源=内置，但内置模型不可用 ⇒ 退关键词（检索写死能退）")

        val n = if (emb != null) runCatching { MemoryStore.ensureVectors(100) }.getOrDefault(0) else 0
        Log.i(
            TAG,
            "embedding 开关：来源=$want 生效=$desc ｜补算=$n ｜当前身份向量=${MemoryStore.vectorCount()} 条" +
                " ｜旧身份(不参与)=${MemoryStore.staleVectorCount()} 条"
        )
        return "$desc ｜补算=$n"
    }

    private fun buildCloud(): MemoryStore.Embedder? {
        val base = Prefs.embedBase
        val model = Prefs.embedModel
        val dim = Prefs.embedCloudDim
        if (base.isBlank() || model.isBlank()) { Log.i(TAG, "云端未配 base/模型 ⇒ 回落内置"); return null }
        if (dim <= 0) { Log.i(TAG, "云端没记到维度（没测通）⇒ 回落内置"); return null }
        return HttpEmbedder(base, Prefs.embedKey, model, dim)
    }

    private fun buildLocal(ctx: Context): MemoryStore.Embedder? {
        if (!ModelStore.ensureLocal(ctx)) {
            Log.i(TAG, "内置模型不可用：" + ModelStore.describe(ctx))
            return null
        }
        val e = OnnxEmbedder(ctx)
        return if (e.load()) e else { Log.i(TAG, "内置 ONNX 加载失败"); null }
    }

    // ───────────────────────── 「测试云端」─────────────────────────

    /**
     * 拿一句短文本试调云端 ⇒ 成功**记录维度**并标记可用；失败给出原因。
     * ★ 不 ping：真发一次 `/embeddings`（能抓到 key 错 / 模型配错 / 维度不对）。
     * @return 结论（ok / dim / 人话原因）；**原因里不含 key**
     */
    fun testCloud(base: String, key: String, model: String): CloudTest {
        val b = base.trim().trimEnd('/')
        if (b.isBlank()) return CloudTest(false, 0, "Base URL 为空").also { Prefs.setEmbedCloudResult(false, 0) }
        if (model.isBlank()) return CloudTest(false, 0, "模型名为空").also { Prefs.setEmbedCloudResult(false, 0) }
        val probe = "测试云端向量通道是否可用"
        // dim 此时未知 ⇒ 传 0，只走 probe（不做维度校验）
        val e = HttpEmbedder(b, key.trim(), model.trim(), 0)
        return when (val r = e.probe(probe)) {
            is CloudResult.Err -> {
                Prefs.setEmbedCloudResult(false, 0)
                CloudTest(false, 0, r.reason)
            }
            is CloudResult.Ok -> {
                val d = r.vec.size
                if (d <= 0) { Prefs.setEmbedCloudResult(false, 0); CloudTest(false, 0, "维度异常（$d）") }
                else { Prefs.setEmbedCloudResult(true, d); CloudTest(true, d, "测通 ✓ 维度=$d") }
            }
        }
    }

    // ───────────────────────── 展示 / 诊断（★ 均不含 key）─────────────────────────

    /** 生效中的一行（给设置页 / 诊断） */
    fun effectiveLabel(): String {
        val emb = MemoryStore.currentEmbedder()
        val eff = when {
            emb == null -> "关键词"
            emb is HttpEmbedder -> "云端"
            else -> "内置"
        }
        return if (emb == null) "关键词（无向量通道）" else "$eff · ${emb.modelId} · ${emb.dim} 维"
    }

    /** 全量状态（给设置页 / adb 钩子） */
    fun describe(ctx: Context): String =
        "来源=${Prefs.embedSource.label}｜生效=${effectiveLabel()}" +
            "｜云端配置=" + (Prefs.embedBase.isNotBlank() && Prefs.embedModel.isNotBlank()) +
            " 测通=${Prefs.embedCloudOk} 维度=${Prefs.embedCloudDim} 模型=" + Prefs.embedModel.ifBlank { "-" } +
            "｜当前身份向量=${MemoryStore.vectorCount()} 条 ｜旧身份(不参与)=${MemoryStore.staleVectorCount()} 条" +
            "｜内置：" + ModelStore.describe(ctx)
}
