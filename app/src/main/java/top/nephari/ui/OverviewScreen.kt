package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.nephari.data.CompressLedger
import top.nephari.data.ConversationRepo
import top.nephari.data.StoredMsg
import top.nephari.data.isErrorLike
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * OverviewScreen —— 对话概览 / 消息地图（2026-11-27）
 *
 * 起因：长会话两头都难受 —— ① 想翻"以前说过什么"只能滚；② 上下文被压缩过之后，
 * 界面上一模一样，看不出"从哪开始只剩摘要了"。
 *
 * 数据全是现成的：`ConversationRepo.messages()` + `CompressLedger`（r278 起就在记账）。
 * 压缩台账**只存了时间和轮数，没存消息 id** ⇒ 压缩带的位置是"按时间戳近似"的，
 * 界面上如实写「≈」，✗ 不假装精确。
 */
@Composable
fun OverviewScreen(convId: Long, title: String?, onBack: () -> Unit) {
    val msgs = remember(convId) { runCatching { ConversationRepo.messages(convId) }.getOrDefault(emptyList()) }
    val ledger = remember(convId) {
        runCatching { CompressLedger.list().filter { it.convId == convId }.sortedBy { it.at } }.getOrDefault(emptyList())
    }
    // ★★ 2026-12-06：失败痕迹（这一轮没跑成）**不算上下文占用** —— 它不会被发出去
    //   （界面上照样列出来，只是不拿它去算「字符」这个准头）
    val effective = remember(msgs) { msgs.filterNot { isErrorLike(it.role, it.content) } }
    val chars = remember(effective) { effective.sumOf { it.content.length } }
    val compressedTurns = remember(ledger) { ledger.sumOf { it.turns } }
    val compressedChars = remember(ledger) { ledger.sumOf { it.chars } }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    // 把「消息」和「压缩带」合成一条时间线：压缩带插在"第一个时间晚于它的消息"之前
    // ★ 台账没存消息 id ⇒ 位置是**按时间近似**的，界面如实写「≈」
    val rows = remember(msgs, ledger) {
        val out = ArrayList<Any>(msgs.size + ledger.size)
        var li = 0
        msgs.forEach { m ->
            while (li < ledger.size && m.at > 0 && m.at > ledger[li].at) {
                out += Band(ledger[li]); li++
            }
            out += m
        }
        while (li < ledger.size) { out += Band(ledger[li]); li++ }
        out
    }

    Scaffold(
        topBar = {
            NephTopBar(
                title = "对话概览",
                subtitle = title?.take(24),
                onBack = onBack,
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            // ★ 统计卡：值在上、标签在下（先看数字再看含义），整条包一层 GlassCard
            GlassCard(
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().padding(
                    horizontal = Neph.spacing.space4,
                    vertical = Neph.spacing.space2,
                ),
            ) {
                androidx.compose.foundation.layout.FlowRow(
                    Modifier.fillMaxWidth().padding(
                        horizontal = Neph.spacing.space4,
                        vertical = Neph.spacing.space3,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Stat("消息", "${effective.size}")
                    Stat("字符", if (chars > 999) "${chars / 1000}k" else "$chars")
                    Stat("压缩", if (ledger.isEmpty()) "—" else "${ledger.size} 次")
                    if (compressedChars > 0) Stat("已折叠", "≈${compressedChars / 1000}k 字")
                }
            }

            if (msgs.isEmpty()) {
                EmptyState(
                    icon = IcBook,
                    title = "这个会话还没有消息",
                    description = "",
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(rows) { row ->
                        when (row) {
                            is StoredMsg -> MsgRow(row, fmt)
                            is Band -> CompressionBand(row.e, fmt)
                        }
                    }
                    if (compressedTurns > 0) {
                        item {
                            Text(
                                "共折叠过 $compressedTurns 轮、约 ${compressedChars} 字（台账只从 r278 起有点记录，更早的压缩没留痕）",
                                style = Neph.type.label,
                                color = Neph.colors.muted,
                                modifier = Modifier.padding(Neph.spacing.space4),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 时间线里的一格：压缩带 */
private data class Band(val e: CompressLedger.Entry)

@Composable
private fun Stat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = Neph.type.h1, color = Neph.colors.text)
        Text(label, style = Neph.type.label, color = Neph.colors.muted)
    }
}

@Composable
private fun CompressionBand(e: CompressLedger.Entry, fmt: SimpleDateFormat) {
    GlassCard(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space3, vertical = 4.dp),
    ) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            Text(
                "≈ 此处以下被压缩过 ${e.turns} 轮 · 约 ${e.chars} 字",
                style = Neph.type.caption,
                color = Neph.colors.muted,
            )
            Text(
                "${fmt.format(Date(e.at))} · ${if (e.manual) "手动" else "自动"} · ${e.model}",
                style = Neph.type.label,
                color = Neph.colors.muted,
            )
        }
    }
}

@Composable
private fun MsgRow(m: StoredMsg, fmt: SimpleDateFormat) {
    // ★★ 2026-12-06：失败痕迹单独标一个角标（它不属于任何一方的“话”）
    val failed = isErrorLike(m.role, m.content)
    val (badge, label) = when {
        failed -> "!" to "失败"
        m.role == "user" -> "我" to "我"
        m.role == "assistant" -> "她" to ""
        m.role == "tool" -> "工" to (m.toolName ?: m.cmd ?: "工具")
        m.role == "system" -> "系" to "系统"
        else -> "?" to m.role
    }
    val snippet = remember(m.id) {
        m.content.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(90)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space1),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(22.dp).background(Neph.colors.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Text(badge, style = Neph.type.micro, color = Neph.colors.primary) }
        Column(Modifier.padding(start = Neph.spacing.space2)) {
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (label.isNotBlank()) {
                    Text(label, style = Neph.type.labelStrong, color = Neph.colors.primary)
                    Text(" · ", style = Neph.type.label, color = Neph.colors.muted)
                }
                if (m.at > 0) {
                    Text(fmt.format(Date(m.at)), style = Neph.type.label, color = Neph.colors.muted)
                    Text(" · ", style = Neph.type.label, color = Neph.colors.muted)
                }
                Text("${m.content.length} 字", style = Neph.type.label, color = Neph.colors.muted)
                if (!m.reasoning.isNullOrBlank()) {
                    Text(" · 有思考", style = Neph.type.label, color = Neph.colors.muted)
                }
            }
            if (snippet.isNotBlank()) {
                Text(snippet, style = Neph.type.body, color = Neph.colors.text, maxLines = 2)
            } else {
                Text("（空）", style = Neph.type.body, color = Neph.colors.muted)
            }
        }
    }
}
