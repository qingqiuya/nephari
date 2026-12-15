package top.nephari.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * ★★ r278（P1 · 第 2.4 件）：**扩展管理页**（＋面板一格，带角标）。
 *
 * 口径（任务书 §2.4）：
 *   · 一个入口**列出当前扩展**（技能 / 世界书 / MCP / 记忆 / 收藏 … 能列多少列多少）＋**数量角标**
 *   · ✗ **不做增删**（增删走各自页面）
 *   · ★ 角标数要**对得上**（✗ 不许虚高 —— “孤儿清理”教训）⇒ 角标与页面**同口径**（[extensionBadgeCount]）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtManagerScreen(onBack: () -> Unit) {
    val skills = remember { runCatching { top.nephari.data.SkillRepo.list() }.getOrDefault(emptyList()) }
    val books = remember { runCatching { top.nephari.data.WorldInfoRepo.bookCount() }.getOrDefault(0) }
    val mcpAll = remember { runCatching { top.nephari.data.McpRepo.list() }.getOrDefault(emptyList()) }
    val mem = remember { runCatching { top.nephari.memory.MemoryStore.stats().count }.getOrDefault(0) }
    val favs = remember { runCatching { top.nephari.data.FavoritesRepo.count() }.getOrDefault(0) }

    Scaffold(
        topBar = {
            NephTopBar("扩展管理", onBack)
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            ExtGroup("技能", skills.size, "提示词与流程（技能库）")
            skills.take(20).forEach { s ->
                ExtRow("技能", s.name)
            }
            if (skills.size > 20) Text("…另有 ${skills.size - 20} 条，去技能库看全部", style = Neph.type.label, color = Neph.colors.muted)

            HorizontalDivider()

            ExtGroup("世界书", books, "命中关键词时自动注入")
            ExtGroup("MCP 服务器", mcpAll.size, "已启用 ${mcpAll.count { it.enabled }}，共 ${mcpAll.size}")
            mcpAll.take(20).forEach { ExtRow("MCP", it.name) }

            HorizontalDivider()

            ExtGroup("记忆", mem, "长期记忆条目")
            ExtGroup("收藏", favs, "消息级收藏")

            Text(
                "这里只做汇总；要添加或删除，请到技能库、世界书、MCP 等对应页面操作。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

@Composable
private fun ExtGroup(title: String, count: Int, sub: String) {
    GlassCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(Neph.spacing.space3), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = Neph.type.bodyStrong)
                Text(sub, style = Neph.type.label, color = Neph.colors.muted)
            }
            Badge("$count", BadgeKind.LABEL)
        }
    }
}

@Composable
private fun ExtRow(kind: String, name: String) {
    Row(Modifier.fillMaxWidth().padding(start = Neph.spacing.space2), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(kind, style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.width(48.dp))
        Text(name, style = Neph.type.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * ★ 扩展角标数（与扩展管理页**同口径**）—— ＋面板「扩展管理」格右上角用这个数。
 * 口径 = 技能 ＋ 世界书（本数） ＋ MCP（服务器数）。✗ 不许虚高。
 */
fun extensionBadgeCount(): Int = runCatching {
    top.nephari.data.SkillRepo.count() +
        top.nephari.data.WorldInfoRepo.bookCount() +
        top.nephari.data.McpRepo.count()
}.getOrDefault(0)
