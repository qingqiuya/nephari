package top.nephari.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

// =====================================================================================
// ★★ 2026-12-06：**全屏沉浸输入**（输入栏 ⋯ 面板 →「全屏沉浸输入」）
//
//   为什么要有：输入卡只有 5 行（`maxLinesOf()`），写长提示词 / 贴整段材料时，
//   前面的字被顶出可视区，改一句要来回滚 —— 真机上极难用。
//
//   形态：Dialog 撑满整个窗口（`usePlatformDefaultWidth = false`）+ 内层 `imePadding()`，
//   ⇒ 键盘弹起时编辑区和底部按键一起被顶上来，**不会被键盘压住**。
//   数据：草稿只活在弹窗里（`draft`），**✗ 不碰上层 input** ——
//   · 「填入」= 写回输入框，**不发送**（用户还想再改 / 想加附件）
//   · 「发送」= 写回并**立刻提交这一条**（走原来的 onSend，语义与点发送键一致）
//   · 返回 / 取消 = 放弃这次改动 ⇒ 输入框里还是打开前那份内容（不丢原文）
// =====================================================================================

/**
 * ★ 字数：按**非空白字符**计（中文一字 = 1、英文一个字母 = 1；空格与换行不算）
 *   纯函数（无 @Composable）⇒ 单测直接测。
 */
internal fun editorCharCount(text: String): Int = text.count { !it.isWhitespace() }

/**
 * ★ 状态行文案：「X 字 · Y 行」—— 行数按 `\n` 数（空文本算 1 行）。
 *   纯函数 ⇒ 单测直接测。
 */
internal fun editorCountLabel(text: String): String {
    val lines = text.count { it == '\n' } + 1
    return "${editorCharCount(text)} 字 · $lines 行"
}

/**
 * ★ 全屏沉浸输入编辑器。
 *
 * @param initial 打开时输入框里已有的文本（原样带进来）
 * @param onDismiss 关闭 / 取消（**不改动**上层输入框内容）
 * @param onApply 「填入」：把草稿写回输入框，**不发送**
 * @param onSend 「发送」：把草稿写回输入框并立刻提交这一条
 */
@Composable
internal fun FullscreenEditorDialog(
    initial: String,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
    onSend: (String) -> Unit,
) {
    // ★ 草稿快照：只在打开这一下取一次 ⇒ 上层 input 后续变化（语音回填等）不会覆盖正在写的东西
    var draft by remember { mutableStateOf(initial) }
    val focusRequester = remember { FocusRequester() }
    // ★ 打开即落焦点（长文输入不用再点一下输入区）
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    // ★ 卡内不留第二层框（玻璃卡已经是容器）—— 与输入栏那张卡同一套写法
    val bareColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
        focusedBorderColor = Color.Transparent,
        unfocusedBorderColor = Color.Transparent,
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // ★ 全窗口底色（不透明）：沉浸写作时背后不闪聊天内容
        Surface(Modifier.fillMaxSize(), color = Neph.colors.background) {
            Column(Modifier.fillMaxSize().imePadding().navigationBarsPadding()) {
                NephTopBar(
                    title = "全屏沉浸输入",
                    onBack = onDismiss,
                    subtitle = editorCountLabel(draft),
                    actions = {
                        // ★ 一键清空（空文本时置灰，✗ 不点了个寂寞）
                        NephTextButton(onClick = { draft = "" }, enabled = draft.isNotEmpty()) {
                            Text("清空", style = Neph.type.body)
                        }
                    },
                )
                Column(
                    Modifier.fillMaxWidth().weight(1f)
                        .padding(horizontal = Neph.spacing.space4)
                        .padding(top = Neph.spacing.space3),
                ) {
                    GlassCard(Modifier.fillMaxSize()) {
                        NephTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            modifier = Modifier.fillMaxSize()
                                .padding(Neph.spacing.space3)
                                .focusRequester(focusRequester),
                            textStyle = Neph.type.body,
                            placeholder = {
                                Text(
                                    "在这里宽宽绰绰地写：长提示词、整段材料、要发给模型的全文…",
                                    style = Neph.type.body,
                                    color = Neph.colors.faint,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            colors = bareColors,
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = Neph.spacing.space4)
                        .padding(vertical = Neph.spacing.space3),
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "「填入」写回输入框（不发送）· 返回 = 放弃这次改动",
                        style = Neph.type.footnote,
                        color = Neph.colors.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    NephOutlinedButton(onClick = { onApply(draft) }) {
                        Text("填入", style = Neph.type.body)
                    }
                    // ★ 空文本 ⇒ 发送置灰（与输入栏那颗发送键同一判据：isNotBlank）
                    NephButton(onClick = { onSend(draft) }, enabled = draft.isNotBlank()) {
                        Text("发送", style = Neph.type.body)
                    }
                }
            }
        }
    }
}
