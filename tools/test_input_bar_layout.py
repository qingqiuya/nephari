"""Source-structure regression only: not a Compose measurement or device test.

Run: python3 tools/test_input_bar_layout.py
"""
from pathlib import Path
import re
import unittest

SOURCE = Path(__file__).resolve().parents[1] / "app/src/main/java/top/nephari/ui/InputBar.kt"
# 2026-12-06：动作行改成多行写法（Row( / Modifier.fillMaxWidth(), …），锚点跟着放宽。
ACTION_ROW = re.compile(r"Row\(\s*\n\s*Modifier\.fillMaxWidth\(\),")


def replaced(source, old, new, count=1):
    """夹具替换必须真的命中：以前字符串一过期，负例就静默变成空断言。"""
    updated = source.replace(old, new, count)
    if updated == source:
        raise AssertionError(f"fixture stale: {old!r} not found")
    return updated


def function(source, name):
    # These composables have no nested top-level declarations.
    start = source.index("private fun " + name + "(")
    end = source.find("\nprivate fun ", start + 1)
    return source[start:end if end >= 0 else len(source)]


def violations(source):
    errors = []
    a = function(source, "InputBarA")
    field_start = a.index("ChatInputField(")
    field_end = a.index("\n            )", field_start)
    field = a[field_start:field_end]
    if ("modifier = Modifier.fillMaxWidth()" not in field or "Modifier.weight(" in field
            or "Row(" in a[:field_start]):
        errors.append("A input must precede the action row and own full width")
    for action in ("cb.onSearchPick", "cb.onReasoning", "onToggle", "dispatchKey(state, cb)", "dispatchLong(state, cb)"):
        if action not in a[field_end:]:
            errors.append("missing A action: " + action)
    panel = function(source, "ToolsPanel")
    if not re.search(r"Column\(\s*Modifier.fillMaxWidth\(\)\s*\.verticalScroll\(rememberScrollState\(\)\)", panel):
        errors.append("tool sheet content must scroll under sheet constraints")
    row = function(source, "ToolPanelRow")
    if "Modifier.fillMaxWidth(0.25f)" not in row:
        errors.append("tool grid cells must have bounded quarter width")
    if "AddCell(icon, name, enabled = enabled, hint = value, onClick = onClick)" not in row:
        errors.append("grid must preserve names, hints and callbacks")
    if "ModalBottomSheet(" in panel:
        errors.append("tool panel must not be a modal")
    return errors


def viewport_violations(source):
    """Static guard for the IME/toolbar boundary; device evidence is still required."""
    errors = []
    if "BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().imePadding())" not in source:
        errors.append("measure the viewport after IME insets")
    if "maxHeight - with(androidx.compose.ui.platform.LocalDensity.current)" not in source or "chatTopBarHeight.toDp()" not in source:
        errors.append("reserve measured toolbar height")
    if ".onSizeChanged { chatTopBarHeight = it.height }" not in source:
        errors.append("measure actual toolbar height")
    if ".heightIn(max = inputViewportHeight)" not in source:
        errors.append("constrain input to the remaining viewport")
    if "modifier = Modifier.weight(1f, fill = false)" not in source or "statusSlot = inputStatus" not in source:
        errors.append("A must receive finite height and scroll its notices internally")
    return errors


def pinned_violations(source):
    """Guard slot boundaries, fixed action order/size and shared state rendering, not pixels."""
    errors = []
    a = function(source, "InputBarA")
    scroll = a.find(".verticalScroll(")
    field = a.find("ChatInputField(")
    if scroll < 0 or field < 0:
        return ["the scrolling editor must exist inside the input card"]
    if "Modifier.weight(1f, fill = false).fillMaxWidth()" not in a[:scroll]:
        errors.append("content must yield finite space to pinned actions")
    row = ACTION_ROW.search(a, field)
    if row is None:
        return errors + ["actions must own a full-width row after the editor"]
    actions = row.start()
    token = a.find("contextSlot(Modifier.matchParentSize())")
    if token <= actions or a.count("contextSlot(Modifier.matchParentSize())") != 1:
        errors.append("usage must overlay the card bottom after fixed actions, without a layout row")
    if 'Box(Modifier.clip(MaterialTheme.shapes.medium))' not in a:
        errors.append("usage must be clipped to the input card shape")
    if "statusSlot()" not in a[scroll:field] or "            )\n            }\n            // Stable actions" not in a[field:actions]:
        errors.append("notices and editor must end their scroll region before actions")
    action = a[actions:token] if token > actions else a[actions:]
    offsets = [action.find(x) for x in ["cb.onSearchPick", "cb.onReasoning", "onToggle", "SendKeyButton("]]
    if -1 in offsets or offsets != sorted(offsets):
        errors.append("actions must stay in a fixed, state-independent order")
    if "state = state, size = 48.dp" not in action:
        errors.append("A send target must be 48dp in every state")
    send = function(source, "SendKeyButton")
    if ".size(size.coerceAtLeast(48.dp))" not in send or send.index(".size(") > send.index("when (state) {", send.index("Box(")):
        errors.append("send geometry must be outside state-specific rendering")
    if 'Text("🎤"' in send or "Icon(IcMic" not in send:
        errors.append("voice must use the same bounded vector geometry")
    return errors


class InlinePanelTest(unittest.TestCase):
    def test_shared_inline_controller_and_keyboard_exclusion(self):
        source = SOURCE.read_text()
        controller = source[source.index("fun InputBar("):source.index("private fun InputBarA(")]
        for required in ("BackHandler(enabled = panel)", "focus.clearFocus(); keyboard?.hide()", "panel && imeBottom == 0", "Modifier.height(panelHeight)", "val onEditorFocus = { panel = false }"):
            self.assertIn(required, controller)
        for name in ("InputBarA",):
            shell = function(source, name)
            self.assertIn('"收起工具"', shell)
            self.assertIn("if (it.isFocused) onEditorFocus()", shell)
        panel = function(source, "ToolsPanel")
        self.assertNotIn("ModalBottomSheet(", panel)
        self.assertIn("Surface(modifier.fillMaxWidth()", panel)
        self.assertIn("FlowRow", function(source, "PanelGroup"))

    def test_send_has_no_permanent_normal_backing(self):
        send = function(SOURCE.read_text(), "SendKeyButton")
        self.assertIn("else -> Color.Transparent", send)
        self.assertIn("SendState.STOP -> Neph.colors.danger", send)
        self.assertIn("SendState.SEND -> Neph.colors.primary", send)
        self.assertIn(".pressScale(ia)", send)
        self.assertIn("onLongClick = onLongClick", send)


class MinimalHierarchyTest(unittest.TestCase):
    def test_shells_have_one_tool_entry_without_duplicate_model_row(self):
        source = SOURCE.read_text()
        for name in ("InputBarA",):
            shell = function(source, name)
            self.assertNotIn("ToolStatusRow(", shell)
            self.assertNotIn("AddPanel(", shell)
            self.assertNotIn("cb.modelLabel", shell)
            self.assertNotIn("ToolsPanel(", shell)
        # 2026-12-06：全屏沉浸输入入口挂在面板上 ⇒ 调用点变成多行（cb / onClose / onFullscreen）
        self.assertEqual(1, len(re.findall(r"ToolsPanel\(\s+cb,\s*onClose", source)))

    def test_unified_panel_preserves_all_original_actions(self):
        panel = function(SOURCE.read_text(), "ToolsPanel")
        for callback in ("onPickImage", "onCapture", "onPickFiles", "onVoice", "onVoiceSession", "onLocation", "onCompress", "onExport", "onCompressHistory", "onWorkspace", "onTerminal", "onExtensions", "onSkills", "onSearch", "onReasoning"):
            self.assertIn("cb." + callback, panel)
        # 2026-12-06：全屏沉浸输入已接实现 —— 面板那行改成真的开门（不再是 onNotice 占位）
        self.assertIn("onFullscreen", panel)
        self.assertNotIn("cb.onModel", panel)  # model selection has exactly one home: the top bar
        self.assertIn("if (cb.canAttach)", panel)

    def test_token_details_are_on_demand_and_preserve_notices(self):
        source = SOURCE.with_name("ContextBar.kt").read_text()
        self.assertNotIn("compact", source)
        self.assertIn(".size(48.dp)", source)
        border = source[source.index("Box(Modifier.align(Alignment.BottomCenter)"):source.index("// Dedicated space")]
        self.assertIn("detectTapGestures", border)
        self.assertNotIn(".clickable", border)  # no implicit expanded strip over action buttons
        before_dialog = source[:source.index("if (expanded)")]
        self.assertNotIn("Text(", before_dialog)
        self.assertIn('else "尚无用量数据"', source)
        self.assertIn('if (hasUsage) "$summary · $pct%" else summary', source)
        self.assertIn(".height(3.dp).background(track)", source)
        self.assertIn("Neph.colors.surfaceSunken.copy(alpha = 1f)", source)
        self.assertIn("ThemeColor.ensureContrast(color, track, 3.0).first", source)
        self.assertIn("fillMaxWidth(pct / 100f).fillMaxHeight().background(progressColor)", source)
        self.assertIn("else -> Neph.colors.primary", source)
        self.assertIn("pct >= 70 -> Neph.colors.warning", source)
        self.assertLess(source.index("if (expanded)"), source.index("NephAlertDialog("))
        self.assertIn("details()", source)
        self.assertIn("pct >= 90", source)
        self.assertIn("if (hasHistory)", source)
        chat = SOURCE.with_name("ChatScreen.kt").read_text()
        details = chat[chat.index("val inputDetails:"):chat.index("val inputStatus:")]
        self.assertIn("compressModelStatus", details)
        self.assertIn("if (!canSee)", details)
        status = chat[chat.index("val inputStatus:"):chat.index("InputBar(", chat.index("val inputStatus:"))]
        self.assertNotIn("compressModelStatus", status)
        self.assertIn("StageBanner(", status)
        self.assertIn("AsrBanner(", status)
        self.assertIn("details = inputDetails", chat)


class PinnedActionsTest(unittest.TestCase):
    def setUp(self):
        self.source = SOURCE.read_text()

    def test_current_pinned_structure(self):
        self.assertEqual([], pinned_violations(self.source))

    def test_rejects_unbounded_content(self):
        self.assertTrue(pinned_violations(replaced(
            self.source, "Modifier.weight(1f, fill = false).fillMaxWidth()", "Modifier.fillMaxWidth()")))

    def test_rejects_actions_inside_scroll(self):
        self.assertTrue(pinned_violations(replaced(
            self.source, "            }\n            // Stable actions", "            // Stable actions")))

    def test_rejects_token_above_actions(self):
        moved = replaced(self.source, "        contextSlot(Modifier.matchParentSize())\n", "")
        moved = replaced(
            moved, "            // Stable actions",
            "            contextSlot(Modifier.matchParentSize())\n            // Stable actions")
        self.assertTrue(pinned_violations(moved))

    def test_single_layout_and_legacy_decoder_only(self):
        self.assertNotIn("private fun InputBarB(", self.source)
        self.assertNotIn("BigCircleKey", self.source)
        self.assertNotIn("cb.style", self.source)
        settings = SOURCE.with_name("SettingsScreen.kt").read_text()
        self.assertNotIn("InputBoxStyle", settings)
        self.assertNotIn('Text("输入框样式"', settings)
        chat = SOURCE.with_name("ChatScreen.kt").read_text()
        self.assertNotIn("inputStyle", chat)

    def test_queue_is_secondary_with_48dp_and_original_dispatch(self):
        a = function(self.source, "InputBarA")
        self.assertIn("queueStateOf(cb.input.isNotBlank(), cb.generating)", a)
        self.assertIn("if (queueState != null)", a)
        self.assertIn("state = queueState, size = 48.dp", a)
        self.assertIn("dispatchKey(queueState, cb)", a)
        self.assertIn("dispatchLong(queueState, cb)", a)
        self.assertLess(a.index("state = queueState"), a.index("state = state"))
        self.assertIn("Icon(IcQueue", self.source)

    def test_rejects_small_send_target(self):
        self.assertTrue(pinned_violations(replaced(
            self.source, "state = state, size = 48.dp", "state = state, size = 40.dp")))

    def test_rejects_lost_status_slot(self):
        self.assertTrue(pinned_violations(replaced(self.source, "statusSlot()", "")))

    def test_rejects_unbounded_voice_glyph(self):
        self.assertTrue(pinned_violations(replaced(self.source, "Icon(IcMic", "Icon(IcBulb")))


class ChatInputViewportTest(unittest.TestCase):
    def setUp(self):
        self.source = SOURCE.with_name("ChatScreen.kt").read_text()

    def test_current_viewport(self):
        self.assertEqual([], viewport_violations(self.source))

    def test_rejects_missing_height_limit(self):
        self.assertTrue(viewport_violations(self.source.replace(".heightIn(max = inputViewportHeight)", "")))

    def test_rejects_missing_toolbar_measurement(self):
        self.assertTrue(viewport_violations(self.source.replace(".onSizeChanged { chatTopBarHeight = it.height }", "")))

    def test_rejects_unbounded_input(self):
        self.assertTrue(viewport_violations(self.source.replace("modifier = Modifier.weight(1f, fill = false)", "modifier = Modifier")))


class InputBarLayoutTest(unittest.TestCase):
    def setUp(self):
        self.source = SOURCE.read_text()

    def test_current_structure(self):
        self.assertEqual([], violations(self.source))

    def test_rejects_weighted_input(self):
        broken = replaced(self.source, "modifier = Modifier.fillMaxWidth()", "modifier = Modifier.weight(1f)")
        self.assertTrue(violations(broken))

    def test_rejects_non_scrolling_sheet(self):
        broken = self.source.replace(".verticalScroll(rememberScrollState())", "", 1)
        self.assertTrue(violations(broken))

    def test_rejects_unbounded_tool_values(self):
        broken = self.source.replace("Modifier.fillMaxWidth(0.25f)", "Modifier", 1)
        self.assertTrue(violations(broken))

    def test_rejects_removed_send_callback(self):
        a = function(self.source, "InputBarA")
        broken = self.source.replace(a, a.replace("dispatchKey(state, cb)", "Unit"), 1)
        self.assertTrue(violations(broken))

    def test_rejects_single_line_tool_value(self):
        row = function(self.source, "ToolPanelRow")
        broken = self.source.replace(row, row.replace("hint = value", "hint = name"), 1)
        self.assertTrue(violations(broken))


if __name__ == "__main__":
    unittest.main()
