#!/usr/bin/env python3
"""Read-only source layout inventory, not a pixel/a11y acceptance test.

Default prints non-grid literal spacing with locations. --plan FILE emits exact
non-overlapping edit blocks for review (it NEVER writes Kotlin). Component sizes,
canvas geometry and runtime insets are not spacing. The specified 2dp vertical
padding of the micro badges (Badge / NephStatusPill) is reported as an explicit
component exception, not silently normalized.
"""
import argparse
import json
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / 'app/src/main/java/top/nephari/ui'
GRID = (0, 4, 8, 12, 16, 20, 24, 32)
# Explicit dense-to-readable mapping; component geometry is deliberately excluded.
ROUND = {1: 4, 2: 4, 3: 4, 5: 4, 6: 8, 7: 8, 9: 8, 10: 12, 13: 12, 14: 16, 18: 20, 22: 24, 26: 24, 28: 24, 30: 32}
CALL = re.compile(r'\b(?:padding|PaddingValues|spacedBy)\([^()]*\)|Spacer\(Modifier\.(?:width|height)\([^()]*\)\)', re.S)
LITERAL = re.compile(r'\b(\d+)\.dp\b')


def violations(text):
    for call in CALL.finditer(text):
        line = text[:call.start()].count('\n') + 1
        # Only code, not same-line comment examples.
        start = text.rfind('\n', 0, call.start()) + 1
        if text[start:call.start()].lstrip().startswith(('//', '*')):
            continue
        for m in LITERAL.finditer(call[0]):
            n = int(m[1])
            if n not in GRID:
                yield line, call, m, n


# 微型组件（徽标 / 状态胶囊）的设计内边距：高度由它决定，改成 4dp 会胖一圈变形。
COMPONENT_EXCEPTIONS = {
    'padding(horizontal = 4.dp, vertical = 2.dp)',                # Badge
    'padding(horizontal = Neph.spacing.space2, vertical = 2.dp)',  # NephStatusPill
}


def is_component_exception(path, call):
    return path == UI / 'Components.kt' and call[0] in COMPONENT_EXCEPTIONS


def plan(path):
    text = path.read_text()
    lines = text.splitlines(keepends=True)
    spans = []
    replacements = []
    for _, call, m, n in violations(text):
        if n not in ROUND:
            continue
        if is_component_exception(path, call):
            continue  # Badge component geometry explicitly specified by design.
        a, b = call.start() + m.start(), call.start() + m.end()
        replacements.append((a, b, f'{ROUND[n]}.dp'))
        lo = text[:a].count('\n')
        hi = text[:b].count('\n') + 1
        while text.count(''.join(lines[lo:hi])) != 1:
            lo = max(0, lo - 1)
            hi = min(len(lines), hi + 1)
        spans.append((lo, hi))
    merged = []
    for lo, hi in sorted(spans):
        if merged and lo <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(hi, merged[-1][1]))
        else:
            merged.append((lo, hi))
    edits = []
    for lo, hi in merged:
        old = ''.join(lines[lo:hi])
        offset = sum(map(len, lines[:lo]))
        new = old
        for a, b, s in sorted(replacements, reverse=True):
            if offset <= a < offset + len(old):
                new = new[:a-offset] + s + new[b-offset:]
        edits.append({'oldText': old, 'newText': new})
    return {'path': str(path.relative_to(ROOT)), 'edits': edits}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan', metavar='FILE')
    parser.add_argument('--check', action='store_true', help='fail on non-grid static spacing except exact Badge geometry')
    args = parser.parse_args()
    if args.plan and args.check:
        parser.error('--plan and --check cannot be combined')
    if args.plan:
        print(json.dumps(plan(UI / args.plan), ensure_ascii=False, indent=2))
    else:
        total = 0
        failures = 0
        for path in sorted(UI.rglob('*.kt')):
            for line, call, _, n in violations(path.read_text()):
                exception = ' [component geometry]' if is_component_exception(path, call) else ''
                if not exception:
                    failures += 1
                print(f'{path.relative_to(ROOT)}:{line}: {n}.dp in {call[0].replace(chr(10), " ")}{exception}')
                total += 1
        print(f'{total} non-grid literal spacing values (includes documented component exceptions); no Kotlin files changed')
        if args.check:
            sys.exit(1 if failures else 0)
