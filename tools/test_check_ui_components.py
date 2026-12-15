#!/usr/bin/env python3
"""Regression fixtures for shared component guard; never mutate App sources."""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('components_guard', Path(__file__).with_name('check-ui-components.py'))
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


class ComponentsGuardTest(unittest.TestCase):
    def test_shared_aliases(self):
        for call, (wrapper, _) in guard.WRAPPERS.items():
            with self.subTest(call=call):
                self.assertEqual(guard.check_source('Future.kt',
                    f'import top.nephari.ui.{wrapper} as {call}\n{call}(onClick = {{}}) {{}}'), [])

    def test_unqualified_calls_cannot_bypass(self):
        for call in guard.WRAPPERS:
            with self.subTest(call=call):
                self.assertTrue(guard.check_source('Future.kt', f'{call}() {{}}'))

    def test_qualified_calls_and_renamed_imports_cannot_bypass(self):
        for call in guard.WRAPPERS:
            with self.subTest(call=call):
                self.assertTrue(guard.check_source('Future.kt', f'androidx.compose.material3.{call}() {{}}'))
                self.assertTrue(guard.check_source('Future.kt', f'import androidx.compose.material3.{call} as Custom\nCustom() {{}}'))

    def test_implementation_owners_can_delegate(self):
        for call, (_, owner) in guard.WRAPPERS.items():
            self.assertEqual(guard.check_source(owner, f'import androidx.compose.material3.{call}\n{call}() {{}}'), [])
            self.assertTrue(guard.check_source('nested/' + owner, f'{call}() {{}}'))

    def test_exact_theme_definitions_only(self):
        self.assertEqual(guard.check_source('Theme.kt', '\n'.join(guard.SHAPES)), [])
        self.assertTrue(guard.check_source('Theme.kt', 'small = RoundedCornerShape(7.dp),'))
        self.assertTrue(guard.check_source('Future.kt', 'shape = RoundedCornerShape(8.dp)'))
        self.assertEqual(guard.check_source('Future.kt', 'shape = MaterialTheme.shapes.medium'), [])

    def test_dynamic_radius_preset_and_pill_shapes(self):
        # 圆角档位派生只认 Theme.kt 的五档槽位行
        for line in sorted(guard.DYNAMIC_SHAPES):
            with self.subTest(line=line):
                self.assertEqual(guard.check_source('Theme.kt', line), [])
                self.assertTrue(guard.check_source('Future.kt', line))
        # 全圆胶囊（百分比）任何文件都合法，其他百分比不算
        self.assertEqual(guard.check_source('ToolCards.kt', 'Surface(shape = RoundedCornerShape(50))'), [])
        self.assertTrue(guard.check_source('ToolCards.kt', 'Surface(shape = RoundedCornerShape(51))'))

    def test_comments_are_not_calls(self):
        self.assertEqual(guard.check_source('Future.kt',
            '// Button()\n/* AlertDialog()\nRoundedCornerShape(7.dp) */'), [])

    def test_prefixes_are_not_material_calls(self):
        self.assertEqual(guard.check_source('Future.kt', 'IconButton() {}; NephButton() {}; DangerButton() {}'), [])


if __name__ == '__main__':
    unittest.main()
