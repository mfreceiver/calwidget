import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("extract_release_notes.py")


class ExtractNotesTest(unittest.TestCase):
    def run_notes(self, content):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "CHANGELOG.md"
            path.write_text(content, encoding="utf-8")
            return subprocess.run([sys.executable, str(SCRIPT), str(path), "1.2.3"],
                                  capture_output=True, text=True)

    def test_extracts_only_requested_version(self):
        result = self.run_notes("## [Unreleased]\n\n## [1.2.3] - 2026-01-01\n\n### 修复\n\n- 修复同步。\n\n## [1.2.2]\n- 旧版\n")
        self.assertEqual(0, result.returncode)
        self.assertEqual("### 修复\n\n- 修复同步。\n", result.stdout)

    def test_rejects_missing_empty_and_placeholder(self):
        for content in ("## [1.2.2]\n- 旧版\n", "## [1.2.3]\n", "## [1.2.3]\n### 修复\n- 待补充\n", "## [1.2.3]\n- TBD\n"):
            with self.subTest(content=content):
                self.assertNotEqual(0, self.run_notes(content).returncode)


if __name__ == "__main__":
    unittest.main()
