package top.nephari.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.nephari.data.ConversationRepo
import top.nephari.speech.AsrRouter
import top.nephari.speech.TtsRouter
import top.nephari.speech.VoicePhase
import top.nephari.speech.VoiceSessionBus
import top.nephari.speech.VoiceSessionController

/**
 * ★★ 乙-10（r201）· **通话式界面**（VoiceMode）
 *
 *   一个大按钮（开始 / 结束）＋ 状态指示（**听 / 想 / 说**）＋ 转写文本显示
 *   · 一轮闭环：听 → 识别文本 → 自动发出 → 回复到达 → **TTS 自动播回** → 播完**自动回到听**（连续多轮 ✓）
 *   · 打断：播放中你说话 ⇒ **停播 ＋ 立刻开始听**
 *   · 退出 ⇒ 停麦停播；`ON_STOP` / 来电 / 抢焦点 ⇒ 如实暂停
 *
 * ★ 复用既有岗位（ASR/TTS），✗ 不新造第二套 · 零新权限（麦克风是 ASR 岗位既有权限）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceModeScreen(convIdIn: Long, onExit: () -> Unit) {
    val ctx = LocalContext.current
    val convId = remember(convIdIn) {
        if (convIdIn > 0) convIdIn else runCatching { ConversationRepo.newConversation("语音会话") }.getOrDefault(0L)
    }
    val ctl = remember(convId) {
        VoiceSessionController(ctx, convId).also { VoiceSessionBus.current = it }
    }
    val state by VoiceSessionBus.state.collectAsState()

    var asrLine by remember { mutableStateOf("") }
    var ttsLine by remember { mutableStateOf("") }
    LaunchedEffect(convId) {
        asrLine = runCatching { AsrRouter.describe(ctx) }.getOrDefault("（读取失败）")
        ttsLine = runCatching { if (TtsRouter.available(ctx)) "可用" else "不可用" }.getOrDefault("（读取失败）")
    }

    // ★ ON_STOP（App 退到后台 / 熄屏）⇒ 如实暂停
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) ctl.pauseExternal("应用退至后台，语音交互已暂停")
        }
        owner.lifecycle.addObserver(obs)
        onDispose {
            owner.lifecycle.removeObserver(obs)
            ctl.dispose()
        }
    }

    Scaffold(
        topBar = {
            NephTopBar("语音会话", onBack = { ctl.stop(); onExit() })
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = Neph.spacing.space4).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(Neph.spacing.space3))
            Text(statusLabel(state.phase), style = Neph.type.display, color = phaseColor(state.phase))
            Spacer(Modifier.height(Neph.spacing.space1))
            Text(
                "第 ${state.round} 轮 · 打断 ${state.bargeInCount} 次",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            Spacer(Modifier.height(Neph.spacing.space3))

            // 音量条（听的时候动；其它时候静止）
            AmpBars(state.amplitudes, state.phase == VoicePhase.LISTENING)
            Spacer(Modifier.height(Neph.spacing.space3))

            // 转写 / 回复
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3)) {
                    Text("你", style = Neph.type.labelStrong, color = Neph.colors.primary)
                    Text(
                        state.transcript.ifBlank { if (state.phase == VoicePhase.LISTENING) "（正在听…）" else "（还没听到）" },
                        style = Neph.type.body,
                    )
                }
            }
            Spacer(Modifier.height(Neph.spacing.space2))
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3)) {
                    Text("助手", style = Neph.type.labelStrong, color = Neph.colors.accent)
                    Text(
                        state.reply.ifBlank {
                            when (state.phase) {
                                VoicePhase.THINKING -> "（正在想…）"
                                VoicePhase.SPEAKING -> "（正在说…）"
                                else -> "（还没有回复）"
                            }
                        },
                        style = Neph.type.body,
                    )
                    if (state.speaking || state.durationMs > 0) {
                        Spacer(Modifier.height(Neph.spacing.space2))
                        Text(
                            "🔊 ${state.ttsProvider.ifBlank { "TTS" }}" +
                                if (state.durationMs > 0) " · ${state.positionMs / 1000.0}s / ${state.durationMs / 1000.0}s" else " · 合成中…",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                }
            }

            if (state.note.isNotBlank()) {
                Spacer(Modifier.height(Neph.spacing.space2))
                Text(state.note, style = Neph.type.body, color = Neph.colors.muted, textAlign = TextAlign.Center)
            }
            if (state.error.isNotBlank()) {
                Spacer(Modifier.height(Neph.spacing.space1))
                Text("⚠ ${state.error}", style = Neph.type.body, color = Neph.colors.danger, textAlign = TextAlign.Center)
            }

            Spacer(Modifier.height(Neph.spacing.space6))

            // ★ 大按钮：开始 / 结束（暂停态 ⇒ 「继续」）
            val running = ctl.isRunning && state.phase != VoicePhase.IDLE
            BigButton(
                label = when {
                    !running -> "开始"
                    state.phase == VoicePhase.PAUSED -> "继续"
                    else -> "结束"
                },
                active = running,
                onClick = {
                    when {
                        !running -> ctl.start()
                        state.phase == VoicePhase.PAUSED -> ctl.resume()
                        else -> ctl.stop()
                    }
                },
            )
            Spacer(Modifier.height(Neph.spacing.space3))
            Text(
                "ASR：$asrLine\nTTS：$ttsLine",
                style = Neph.type.label, color = Neph.colors.muted, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(Neph.spacing.space4))
        }
    }
}

@Composable
private fun BigButton(label: String, active: Boolean, onClick: () -> Unit) {
    val bg = if (active) Neph.colors.danger else Neph.colors.primary
    Box(
        Modifier
            .size(104.dp)
            .clip(CircleShape)
            .background(bg)
            .a11yButton(label)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = ThemeColor.ensureContrast(Neph.colors.text, bg, 4.5).first, style = Neph.type.h1)
    }
}

@Composable
private fun AmpBars(amps: List<Float>, active: Boolean) {
    val n = 16
    val vals = remember(amps, active) {
        if (active) {
            val tail = amps.takeLast(n)
            List(n) { i -> tail.getOrNull(i) ?: 0f }
        } else {
            List(n) { 0.12f }
        }
    }
    val on = MaterialTheme.colorScheme.primary
    val off = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.width(220.dp).height(40.dp)) {
        val gap = size.width / (n * 5f)
        val bw = ((size.width - gap * (n - 1)) / n).coerceAtLeast(1f)
        vals.forEachIndexed { i, v ->
            val h = (0.12f + v.coerceIn(0f, 1f) * 0.88f) * size.height
            val x = i * (bw + gap)
            val top = (size.height - h) / 2f
            drawRoundRect(
                color = if (active && v > 0.02f) on else off,
                topLeft = Offset(x, top), size = Size(bw, h),
                cornerRadius = CornerRadius(bw / 2f, bw / 2f),
            )
        }
    }
}

private fun statusLabel(p: VoicePhase): String = when (p) {
    VoicePhase.IDLE -> "空闲"
    VoicePhase.LISTENING -> "听"
    VoicePhase.THINKING -> "想"
    VoicePhase.SPEAKING -> "说"
    VoicePhase.PAUSED -> "已暂停"
    VoicePhase.ERROR -> "出错了"
}

@Composable
private fun phaseColor(p: VoicePhase): Color = when (p) {
    VoicePhase.LISTENING -> MaterialTheme.colorScheme.primary
    VoicePhase.THINKING -> MaterialTheme.colorScheme.tertiary
    VoicePhase.SPEAKING -> MaterialTheme.colorScheme.secondary
    VoicePhase.ERROR -> Neph.colors.danger
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
