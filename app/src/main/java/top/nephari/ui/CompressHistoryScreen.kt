package top.nephari.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import top.nephari.data.CompressLedger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ r278（P1 · 第 2.3 件）：**压缩历史页**。
 *
 * 口径（任务书 §2.3）：看到「历史上压缩过什么」：哪些会话 / 什么时候 / 折了多少 / 摘要是什么。
 *
 * ★ 核实结论（真机/代码级）：
 *   · 会话库**没有**可查的压缩痕迹（`HistoryCompressor` 只有内存缓存）
 *   ⇒ 本棒加了一张**只读台账** [CompressLedger]（加法式：独立的 SharedPreferences，✗ 不改既有 schema 语义），
 *     在「真压出摘要成功」那一刻记一笔（手动 / 自动都记）。
 *   · ★ 台账**从 r278 起**才有内容 —— 之前的压缩**没有留痕**（如实说，✗ 不编）。
 *   · ✗ 摘要全文不重复存（只记**字数**素略）；要看摘要请回会话（压缩摘要就在会话里）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompressHistoryScreen(onBack: () -> Unit) {
    val rows = remember { CompressLedger.list() }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    Scaffold(
        topBar = {
            NephTopBar("压缩历史", onBack)
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(
                "共 ${rows.size} 条 · 只读，自本页上线后开始记录",
                style = Neph.type.label, color = Neph.colors.primary,
            )
            if (rows.isEmpty()) {
                EmptyState(IcHistory, "还没有压缩记录", "这里只展示启用本页之后发生的压缩。")
            } else {
                rows.forEach { e ->
                    GlassCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(Neph.spacing.space3), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "会话 #${e.convId} · " + (if (e.manual) "手动压缩" else "自动压缩"),
                                    style = Neph.type.bodyStrong,
                                )
                                Text(
                                    "${fmt.format(Date(e.at))} · 压缩 ${e.turns} 轮，摘要 ${e.chars} 字 · 模型 ${e.model.ifBlank { "未知" }}",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                            }
                        }
                    }
                }
            }
            Text(
                "摘要全文保留在原会话里，这里只记录字数等概况。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}
