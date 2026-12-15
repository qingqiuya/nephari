package top.nephari.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.tools.ExecTool

/**
 * ★★ r278（P1 · 第 2.2 件）：**终端页（沙盒 shell）**。
 *
 * 口径（任务书 §2.2）：
 *   · 进**当前工作区**的沙盒，能**敲命令 / 看输出 / 有滚动历史 / 清屏 / 复制**
 *   · ★★ 走**既有唯一判口** [ExecTool.run]（沙盒 exec 那条路）⇒ ✗ **不新造任何特权通道**
 *     —— `ExecTool` 只跑沙盒（proot / helper 真 chroot），**绝不落到宿主**；档位不可用 ⇒ 输出里**如实报原文**
 *   · ★ 这是**给用户自己用**的命令行，✗ 不暴露给模型（跟模型的 `exec` 工具是两回事）
 *   · 首版：单次命令 ＋ 输出区 ＋ 历史（↑ 上一次 / 循环）＋ 清屏 ＋ 复制输出；
 *     ✗ 不做完整 PTY / 交互式全屏程序（如 `top` / `vim` 这类需要 TTY 的跑不了 —— 如实说明）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var cmd by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val lines = remember { mutableStateListOf("（沙盒终端已就绪 · 试试 ls、pwd、echo hi）") }
    val hist = remember { mutableStateListOf<String>() }
    var histIdx by remember { mutableStateOf(-1) }
    val scroll = rememberScrollState()
    @Suppress("DEPRECATION")
    val clip = LocalClipboardManager.current

    fun run() {
        val c = cmd.trim()
        if (c.isBlank() || busy) return
        hist.add(c)
        histIdx = -1
        lines.add("$ $c")
        cmd = ""
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { ExecTool.run(c) }.getOrNull()
            }
            if (r == null) {
                lines.add("执行失败，请稍后再试")
            } else {
                lines.add(r.output.ifBlank { "（无输出）" })
                lines.add(
                    if (r.timedOut) "[超时 ${ExecTool.TIMEOUT_SEC}s · 已强制终止]"
                    else "[退出码 ${r.exitCode} · ${r.ms}ms]",
                )
            }
            busy = false
            scroll.animateScrollTo(scroll.maxValue)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar("终端（沙盒）", onBack)
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Text(
                "沙盒 shell · 当前工作区 · 命令只在手机的沙盒里跑，不碰宿主系统",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(
                    start = Neph.spacing.space4, end = Neph.spacing.space4,
                    top = Neph.spacing.space2, bottom = Neph.spacing.space1,
                ),
            )
            // 输出区
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                lines.forEach { Text(it, fontFamily = FontFamily.Monospace, style = Neph.type.body) }
            }
            // 输入行
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space1),
                verticalAlignment = androidx.compose.ui.Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = cmd,
                    onValueChange = { cmd = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("沙盒命令") },
                    singleLine = true,
                    placeholder = { Text("输入命令（如 ls）", style = Neph.type.body) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { run() }),
                )
                Spacer(Modifier.width(Neph.spacing.space2))
                Button(onClick = { run() }, enabled = !busy && cmd.isNotBlank(), modifier = Modifier.a11yButton("运行")) {
                    Text(if (busy) "运行中…" else "运行")
                }
            }
            // 历史 / 清屏 / 复制
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                TextButton(
                    onClick = {
                        if (hist.isEmpty()) return@TextButton
                        histIdx = if (histIdx < 0) hist.size - 1 else (histIdx - 1).coerceAtLeast(0)
                        cmd = hist[histIdx]
                    },
                    enabled = hist.isNotEmpty(),
                    modifier = Modifier.a11yButton("上一次命令"),
                ) { Text("↑ 上一次") }
                TextButton(onClick = { lines.clear() }, modifier = Modifier.a11yButton("清屏")) { Text("清屏") }
                TextButton(
                    onClick = {
                        clip.setText(AnnotatedString(lines.joinToString("\n")))
                    },
                    modifier = Modifier.a11yButton("复制输出"),
                ) { Text("复制输出") }
            }
            // 键盘收着时的留白（让输出区不过分贴底）
            Spacer(Modifier.height(Neph.spacing.space1))
        }
    }
}
