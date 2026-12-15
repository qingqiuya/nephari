#!/usr/bin/env python3
"""Tests for the read-only spacing inventory and exact edit suggestions."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
import subprocess
import sys

spec = importlib.util.spec_from_file_location('layout_audit', Path(__file__).with_name('audit-ui-layout.py'))
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)


class LayoutAuditTest(unittest.TestCase):
    def test_spacing_not_geometry(self):
        text = 'Box(Modifier.size(6.dp).padding(6.dp))\nSpacer(Modifier.height(3.dp))\n'
        self.assertEqual([v[3] for v in audit.violations(text)], [6, 3])

    def test_grid_and_runtime_insets(self):
        self.assertEqual(list(audit.violations('padding(12.dp); padding(insets); spacedBy(8.dp)')), [])

    def test_comments_ignored(self):
        self.assertEqual(list(audit.violations('// padding(6.dp)\n * spacedBy(3.dp)')), [])

    def test_only_exact_component_geometry_is_exempt(self):
        for call_text in sorted(audit.COMPONENT_EXCEPTIONS):
            with self.subTest(call=call_text):
                call = next(audit.CALL.finditer(call_text))
                self.assertTrue(audit.is_component_exception(audit.UI / 'Components.kt', call))
                self.assertFalse(audit.is_component_exception(audit.UI / 'future/Components.kt', call))
        stray = next(audit.CALL.finditer('padding(horizontal = 6.dp, vertical = 2.dp)'))
        self.assertFalse(audit.is_component_exception(audit.UI / 'Components.kt', stray))

    def test_check_exit_status(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            script = root / 'tools/audit-ui-layout.py'
            script.parent.mkdir()
            script.write_text(Path(audit.__file__).read_text())
            ui = root / 'app/src/main/java/top/nephari/ui'
            ui.mkdir(parents=True)
            source = ui / 'Components.kt'
            source.write_text('padding(horizontal = 4.dp, vertical = 2.dp)')
            def run():
                return subprocess.run([sys.executable, str(script), '--check'],
                                      capture_output=True, timeout=10).returncode
            self.assertEqual(run(), 0)
            (ui / 'New.kt').write_text('padding(6.dp)')
            self.assertEqual(run(), 1)

    def test_plan_unique_non_overlapping_and_read_only(self):
        text = 'fun a() {\n Spacer(Modifier.height(6.dp))\n}\nfun b() {\n Spacer(Modifier.height(6.dp))\n}\n'
        with tempfile.TemporaryDirectory(dir=audit.ROOT) as temp:
            path = Path(temp) / 'Fixture.kt'
            path.write_text(text)
            edits = audit.plan(path)['edits']
            self.assertEqual(path.read_text(), text)
            positions = []
            for edit in edits:
                self.assertEqual(text.count(edit['oldText']), 1)
                start = text.index(edit['oldText'])
                positions.append((start, start + len(edit['oldText'])))
            self.assertTrue(all(a[1] <= b[0] for a, b in zip(positions, positions[1:])))
            for edit in edits:
                text = text.replace(edit['oldText'], edit['newText'], 1)
            self.assertEqual(list(audit.violations(text)), [])


if __name__ == '__main__':
    unittest.main()
