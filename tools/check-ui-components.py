#!/usr/bin/env python3
"""Source guard for shared shapes/buttons/floating surfaces, not pixel acceptance.

Checks all Kotlin UI files. Literal rounded corners are only allowed for the
five Theme shape slots, for those slots when derived from the user's radius
preset (`ThemeStore.cornerRadii(style)[i].dp`), and for the fully-round pill
`RoundedCornerShape(50)` (percent form, independent of the radius preset).
Unqualified Material calls must resolve through the shared aliases; direct
imports/qualified calls cannot silently bypass defaults. This deliberately does
not claim to parse arbitrary Kotlin or validate gestures.
"""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/java/top/nephari/ui'
WRAPPERS = {
    'Button': ('NephButton', 'Buttons.kt'),
    'TextButton': ('NephTextButton', 'Buttons.kt'),
    'OutlinedButton': ('NephOutlinedButton', 'Buttons.kt'),
    'AlertDialog': ('NephAlertDialog', 'FloatingSurfaces.kt'),
    'DropdownMenu': ('NephDropdownMenu', 'FloatingSurfaces.kt'),
    'ModalBottomSheet': ('NephModalBottomSheet', 'FloatingSurfaces.kt'),
    # ★★ 2026-11-29：输入框也要走唯一入口（圆角 10dp；M3 默认是 extraSmall=2dp）
    'OutlinedTextField': ('NephTextField', 'TextFields.kt'),
}
SHAPES = {
    f'{name} = androidx.compose.foundation.shape.RoundedCornerShape({n}.dp),'
    for name, n in [('extraSmall', 2), ('small', 8), ('medium', 10), ('large', 14), ('extraLarge', 20)]
}
# ★ 2026-12-06：主题支持「圆角档位」，五档由用户预设在运行时派生 —— 仍然只认这五行。
DYNAMIC_SHAPES = {
    f'{name} = androidx.compose.foundation.shape.RoundedCornerShape'
    f'(ThemeStore.cornerRadii(t.radiusStyle)[{n}].dp),'
    for name, n in [('extraSmall', 0), ('small', 1), ('medium', 2), ('large', 3), ('extraLarge', 4)]
}
# ★ 语义形状：RoundedCornerShape(50) 是百分比写法（50% ＝ 全圆胶囊），跟圆角档位无关。
PILL = re.compile(r'(?:androidx\.compose\.foundation\.shape\.)?RoundedCornerShape\(\s*50\s*\)')


def check_source(name, source):
    # Preserve newlines so diagnostics point to the original source line.
    code = re.sub(r'/\*.*?\*/', lambda m: '\n' * m[0].count('\n'), source, flags=re.S)
    code = re.sub(r'//[^\n]*', '', code)
    issues = []
    for number, line in enumerate(code.splitlines(), 1):
        if re.search(r'\bRoundedCornerShape\s*\(', line):
            if PILL.search(line):
                continue  # 胶囊形（百分比）不属于档位表达，任何文件都合法
            if name == 'Theme.kt' and line.strip() in SHAPES | DYNAMIC_SHAPES:
                continue
            issues.append((number, 'rounded corners must use theme shapes'))
    for call, (wrapper, owner) in WRAPPERS.items():
        if name == owner:
            continue
        alias = rf'import\s+top\.nephari\.ui\.{wrapper}\s+as\s+{call}\b'
        call_pattern = rf'(?<![\w.]){call}\s*\('
        if re.search(call_pattern, code) and not re.search(alias, code):
            issues.append((1, f'{call} must use {wrapper} alias'))
        if re.search(rf'androidx\.compose\.material3\.{call}\s*\(', code):
            issues.append((1, f'direct Material {call} bypasses shared defaults'))
        # A differently named direct import is also a bypass.
        if re.search(rf'import\s+androidx\.compose\.material3\.{call}\b', code):
            issues.append((1, f'direct Material {call} import bypasses shared defaults'))
    return issues


def main():
    paths = sorted(UI.rglob('*.kt'))
    issues = [f'{path.relative_to(ROOT)}:{line}: {message}'
              for path in paths
              for line, message in check_source(path.relative_to(UI).as_posix(), path.read_text())]
    if not paths:
        issues.append('no Kotlin UI files discovered')
    if issues:
        print('\n'.join(issues), file=sys.stderr)
        return 1
    print(f'PASS: {len(paths)} Kotlin UI files use shared shapes and Material action/surface wrappers')
    return 0


if __name__ == '__main__':
    sys.exit(main())
