package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import top.nephari.Prefs
import top.nephari.engine.ContextWindow
import top.nephari.engine.HistoryCompressor

/** Pure formatting boundary: no stale previous-session usage and no integer overflow. */
fun contextUsagePercent(used: Int, window: Int): Int =
    (used.coerceAtLeast(0) * 100.0 / window.coerceAtLeast(1)).toInt().coerceIn(0, 100)

/** Bottom-border overlay: no layout row; a separate 48dp target opens existing details. */
@Composable
fun ContextBar(
    model: String,
    tick: Int,
    hasHistory: Boolean = true,
    modifier: Modifier = Modifier,
    targetAlignment: Alignment = Alignment.BottomCenter,
    details: @Composable () -> Unit = {},
) {
    val win = remember(model, tick) { ContextWindow.forModel(model).coerceAtLeast(1) }
    // tick invalidates the non-Compose usage field. Empty sessions must not reuse another session's count.
    val used = remember(tick, hasHistory) {
        if (hasHistory) HistoryCompressor.lastPromptTokens.coerceAtLeast(0) else 0
    }
    val pct = contextUsagePercent(used, win)
    val hasUsage = hasHistory && used > 0
    val summary = (if (hasUsage) ContextWindow.human(used) else "尚无用量数据") + " / " + ContextWindow.human(win)
    val usageLabel = if (hasUsage) "$summary，$pct%" else summary
    val alert = pct >= 90
    val color = when {
        alert -> Neph.colors.danger
        pct >= 70 -> Neph.colors.warning
        else -> Neph.colors.primary
    }
    val track = Neph.colors.surfaceSunken.copy(alpha = 1f)
    val progressColor = ThemeColor.ensureContrast(color, track, 3.0).first
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        // The shell clips this overlay to its own rounded border. No fabricated empty-session fill.
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(track)
            .pointerInput(Unit) { detectTapGestures { expanded = true } }) {
            Box(Modifier.fillMaxWidth(pct / 100f).fillMaxHeight().background(progressColor))
        }
        // Dedicated space, not a 3dp-only target: A's action gap / B's reserved editor end.
        Box(Modifier.align(targetAlignment).size(48.dp)
            .a11yButton("Token上下文 $usageLabel" + if (alert) "，注意：上下文接近或已满" else "，查看详情")
            .clickable { expanded = true })
    }
    if (expanded) {
        val autoAt = win - Prefs.compressReserveTokens
        val warnAt = autoAt - Prefs.compressSoftTokens
        val keepAt = Prefs.compressKeepTokens
        NephAlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text("Token与上下文") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(if (hasUsage) "$summary · $pct%" else summary, style = Neph.type.bodyStrong, color = color)
                    if (alert) Text("注意：上下文接近或已满", style = Neph.type.body, color = Neph.colors.danger)
                    Text("来源：${ContextWindow.sourceOf(model)} · 窗口 $win", style = Neph.type.label)
                    Text(
                        "三条线：提醒 ${ContextWindow.human(warnAt)} · 自动 ${ContextWindow.human(autoAt)} · 保留 ${ContextWindow.human(keepAt)} · " +
                            if (autoAt > used) "距自动线 ${ContextWindow.human(autoAt - used)}" else "已到自动线",
                        style = Neph.type.label,
                    )
                    Spacer(Modifier.height(Neph.spacing.space2))
                    details()
                }
            },
            confirmButton = { NephTextButton(onClick = { expanded = false }) { Text("关闭") } },
        )
    }
}
