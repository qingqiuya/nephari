#!/usr/bin/env python3
"""Exercise the actual token guard, including the formerly excluded Settings tail.

Run: python3 tools/test_check_ui_tokens.py
Only disposable fixtures are mutated; no application files are changed.
"""
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
GUARD = ROOT / "tools/check-ui-tokens.py"


class TokenGuardTest(unittest.TestCase):
    def run_guard(self, suffix="", extra_files=None):
        with tempfile.TemporaryDirectory(prefix="nephari-token-guard-") as temp:
            root = Path(temp)
            script = root / "tools/check-ui-tokens.py"
            script.parent.mkdir()
            source = GUARD.read_text()
            script.write_text(source)
            ui = root / "app/src/main/java/top/nephari/ui"
            ui.mkdir(parents=True)
            names = re.findall(r'"([A-Za-z]+\.kt)"', source)
            self.assertIn("SettingsScreen.kt", names)
            for name in names:
                (ui / name).write_text("// fixture\n")
            (ui / "SettingsScreen.kt").write_text(
                "private fun TtsPageScreen() {}\n" + suffix
            )
            for name, content in (extra_files or {}).items():
                target = ui / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(content)
            return subprocess.run(
                [sys.executable, str(script)], capture_output=True, text=True,
                timeout=10,
            )

    def test_clean_scope(self):
        self.assertEqual(self.run_guard().returncode, 0)

    def test_settings_tail_font_regression(self):
        result = self.run_guard("Text(\"regression\", fontSize = 11.sp)\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SettingsScreen.kt:2: literal font size", result.stderr)

    def test_settings_tail_color_regression(self):
        for color in ("Color(0xFFFFFFFF)", "Color.Gray", "Color.Black", "Color.White"):
            with self.subTest(color=color):
                result = self.run_guard(f"Text(\"regression\", color = {color})\n")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("literal UI color", result.stderr)

    def test_documented_glyph_exception(self):
        result = self.run_guard(
            'Text("›", fontSize = 18.sp) // token-audit: decorative glyph\n'
        )
        self.assertEqual(result.returncode, 0)
        self.assertIn("1 documented decorative font exceptions", result.stdout)

    def test_font_exception_does_not_hide_color(self):
        result = self.run_guard(
            'Text("›", fontSize = 18.sp, color = Color.White) '
            '// token-audit: decorative glyph\n'
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("literal UI color", result.stderr)

    def test_new_nested_page_is_checked(self):
        result = self.run_guard(extra_files={"future/NewPage.kt": 'Text("new", fontSize = 9.sp)\n'})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("future/NewPage.kt:1: literal font size", result.stderr)

    def test_infrastructure_not_whole_file_exempt(self):
        result = self.run_guard(extra_files={"Glass.kt": 'val accidental = Color(0xFFFFFFFF)\n'})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Glass.kt:1: literal UI color", result.stderr)

    def test_exact_infrastructure_declaration(self):
        result = self.run_guard(extra_files={"ThemeColor.kt": 'val black = Color(0xFF000000)\n'})
        self.assertEqual(result.returncode, 0)

    def test_comments_not_code(self):
        self.assertEqual(self.run_guard("// fontSize = 11.sp\n").returncode, 0)


if __name__ == "__main__":
    unittest.main()
