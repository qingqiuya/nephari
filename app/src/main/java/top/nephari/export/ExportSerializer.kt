package top.nephari.export

import android.content.Context

/**
 * ★★ r292（B6）：会话导出**独立序列化器**。
 *
 * 口径：**导出/导入对称**
 *   · 序列化只走 [SessionExport]（✗ 不重复实现）—— 这里只是把「会话导出」这条**独立成一条路**
 *   · 与「备份」彻底分开：备份走 `top.nephari.backup`（全量数据），会话导出走这里（人可读文本/JSON）
 *   · 调用方（UI）用 [serializeText] / [serializeBatch]，✗ 不再直接碰会话表
 */
object ExportSerializer {

    /** 单会话 → 文本（md / txt / json） */
    fun serializeText(ctx: Context, convId: Long, fmt: SessionExport.Fmt): String =
        SessionExport.renderText(ctx, convId, fmt)

    /** 批量会话 → 字节（单文件合并 / zip） */
    fun serializeBatch(ctx: Context, ids: List<Long>, fmt: SessionExport.Fmt, mode: SessionExport.BatchMode): ByteArray =
        SessionExport.renderBatch(ctx, ids, fmt, mode)

    /** 一次导出的统计（给数字） */
    fun stats(msgs: List<top.nephari.data.StoredMsgFull>): SessionExport.Stats = SessionExport.stats(msgs)
}
