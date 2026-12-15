#!/usr/bin/env python3
"""Global Kotlin UI font/color guard (not a rendered/spacing/a11y acceptance).

Run: python3 tools/check-ui-tokens.py
Discovers every .kt recursively, including future pages. Exact infrastructure
color declarations are allowlisted below, never whole files. Decorative sizes
need same-line comments; font comments cannot suppress color regressions.
"""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / "app/src/main/java/top/nephari/ui"
SCREENS = (
    "ChatScreen.kt", "InputBar.kt", "RichBody.kt", "BackupScreen.kt",
    "PermsScreen.kt", "ThemeScreen.kt", "McpScreen.kt", "PersonaScreen.kt",
    "MemoryScreen.kt", "ModelPoolScreen.kt", "TierSettingsScreen.kt",
    "SettingsToggleRow.kt", "SettingsScreen.kt",
    "WorldInfoScreen.kt", "FavoritesScreen.kt", "ToolCards.kt",
    "LocalToolsScreen.kt", "MountPageScreen.kt", "PermissionDeclScreen.kt",
    "UserProfileScreen.kt", "SandboxDirsScreen.kt", "WorkspaceScreen.kt",
    "ExtManagerScreen.kt", "DocsScreen.kt",
)
RULES = (
    (re.compile(r"\bfontSize\s*=\s*\d+(?:\.\d+)?\.sp\b"), "literal font size"),
    (re.compile(r"\bColor\s*\(\s*0[xX]|\bColor\.(?:Gray|Black|White)\b"), "literal UI color"),
)
# These are palette generation, scrim/glass implementation or tinted vector masks,
# not page-specific colors. A changed/new declaration must be reviewed explicitly.
INFRA_COLORS = {
    "ThemeColor.kt": {
        "val black = Color(0xFF000000)", "val white = Color(0xFFFFFFFF)",
    },
    "Tokens.kt": {
        "val positiveBase = if (dark) Color(0xFF6FD79A) else Color(0xFF1E8E4E)",
        "val warningBase = if (dark) Color(0xFFFFB74D) else Color(0xFFA85F00)",
        "val dangerBase = if (dark) Color(0xFFFF8A80) else Color(0xFFC62828)",
        "scrim = Color.Black.copy(alpha = scrimAlpha),",
    },
    "ThemedBackdrop.kt": {
        "val LocalThemeScrimBase = androidx.compose.runtime.staticCompositionLocalOf { Color(0xFF101014) }",
    },
    "ThemeScreen.kt": {
        # 磨砂/透明「版式样张」的固定三色彩条：与主题无关的装饰预览，用来看背景模糊是否生效。
        "listOf(Color(0xFF6FA8E8), Color(0xFF9B7FE0), Color(0xFFE89B6F)),",
    },
    "Glass.kt": {
        "val GlassTea: Color = Color(0xFFA9714B)",
        "val hi = remember { Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.13f), Color.Transparent)) }",
    },
    "NephIcons.kt": {
        "pds.forEach { addPath(pathData = addPathNodes(it), fill = SolidColor(Color.Black)) }",
    },
}
issues = []
exceptions = 0
infrastructure = 0
for name in SCREENS:
    if not (UI / name).is_file():
        issues.append(f"missing required migrated file: {name}")
paths = sorted(UI.rglob("*.kt"))
if not paths:
    issues.append("no Kotlin UI files discovered")
for path in paths:
    text = path.read_text()
    for number, raw in enumerate(text.splitlines(), 1):
        code = "" if raw.lstrip().startswith(("//", "*", "/*")) else raw
        for pattern, description in RULES:
            if not pattern.search(code):
                continue
            if description == "literal font size" and "// token-audit: decorative glyph" in raw:
                exceptions += 1
                continue
            if description == "literal UI color" and code.strip() in INFRA_COLORS.get(path.relative_to(UI).as_posix(), set()):
                infrastructure += 1
                continue
            issues.append(f"{path.relative_to(ROOT)}:{number}: {description}")
if issues:
    print("\n".join(issues), file=sys.stderr)
    sys.exit(1)
print(f"PASS: all {len(paths)} Kotlin UI files; "
      f"{exceptions} documented decorative font exceptions; "
      f"{infrastructure} exact infrastructure color declarations")
