"""Exercise the release gate CLI against isolated build evidence."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET


SCRIPT = Path(__file__).with_name("verify_release_gate.py")
# Keep these fixtures independent of the verifier's registry.
CORE_SERIES_NAMES = (
    "TemporalDomain", "OccurrenceIdCodec", "ExpansionProperty", "OracleDifferential",
    "RecurrenceGolden", "ResourceZoneResolver", "ExpansionBudget", "EffectiveOccurrence",
)
SUITES = {
    "core/build/test-results/test": [
        *(f"cn.vectory.calwidget.core.series.{name}Test" for name in CORE_SERIES_NAMES),
        *(f"cn.vectory.calwidget.core.storage.{name}Test" for name in (
            "OccurrenceMutationState", "SchemaMigration", "SeriesSnapshot",
        )),
    ],
    "app/build/test-results/testDebugUnitTest": [
        "cn.vectory.calwidget.ui.detail.OccurrenceConsumerTest",
        "cn.vectory.calwidget.reminder.ReminderIdentityTest",
    ],
    "build-logic/build/test-results/test": ["CalwJvmLibraryConventionTest"],
}
MAIN_LOG = """> Task :core:test
> Task :app:testDebugUnitTest
> Task :app:assembleRelease
> Task :app:lintDebug

BUILD SUCCESSFUL in 2s
"""
INCLUDED_LOG = "> Task :test\n\nBUILD SUCCESSFUL in 1s\n"


class VerifyReleaseGateTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.main_log = self.root / "main.log"
        self.included_log = self.root / "included.log"
        self.summary = self.root / "summary.txt"
        self.lint = self.root / "app/build/reports/lint-results-debug.xml"
        self.lint.parent.mkdir(parents=True)
        self.lint.write_text('<issues format="6"/>', encoding="utf-8")
        self.main_log.write_text(MAIN_LOG, encoding="utf-8")
        self.included_log.write_text(INCLUDED_LOG, encoding="utf-8")
        self.blockers_file = self.root / "release-blockers.txt"
        self.results = []
        for directory, names in SUITES.items():
            dest = self.root / directory
            dest.mkdir(parents=True)
            for name in names:
                path = dest / f"TEST-{name}.xml"
                suite = ET.Element("testsuite", name=name, tests="1", skipped="0", failures="0", errors="0")
                ET.SubElement(suite, "testcase", name="example", classname=name)
                ET.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)
                self.results.append(path)

    def cli(self, *args):
        return subprocess.run([sys.executable, str(SCRIPT), *map(str, args)],
                              capture_output=True, text=True, timeout=30,
                              env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})

    def reports(self, error=None):
        result = self.cli("reports", "--root", self.root, "--main-log", self.main_log,
                          "--included-log", self.included_log, "--summary", self.summary)
        if error is None:
            self.assertEqual(0, result.returncode, result.stderr)
            return self.summary.read_text(encoding="utf-8")
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn(error, result.stderr)
        self.assertFalse(self.summary.exists())

    def test_three_green_modules(self):
        summary = self.reports()
        self.assertIn("tests=14 skipped=0 failures=0 errors=0", summary)
        self.assertIn("core=11/0f/0e/0s/11run app=2/0f/0e/0s/2run build-logic=1/0f/0e/0s/1run", summary)
        self.assertIn("lint: errors=0 fatal=0 warnings=0", summary)

    def test_optional_skipped_case_and_group_report(self):
        path = self.results[0]
        suite = ET.parse(path).getroot()
        suite.set("tests", "2")
        suite.set("skipped", "1")
        skipped = ET.SubElement(suite, "testcase", name="skip", classname=suite.get("name"))
        ET.SubElement(skipped, "skipped")
        wrapper = ET.Element("testsuites", tests="2", skipped="1")
        wrapper.append(suite)
        ET.ElementTree(wrapper).write(path)
        self.assertIn("core=12/0f/0e/1s/11run", self.reports())

    def test_missing_module_report_and_lint(self):
        path = self.results[-1]
        xml = path.read_bytes()
        path.unlink()
        self.reports("缺少测试报告")
        path.write_bytes(xml)
        self.lint.unlink()
        self.reports(str(self.lint))

    def test_wrong_logs_cannot_borrow_task(self):
        self.main_log.write_text(MAIN_LOG.replace("\n\n", "\n> Task :test\n\n"), encoding="utf-8")
        self.included_log.write_text(MAIN_LOG, encoding="utf-8")
        self.reports("缺少任务执行记录 :test")
        self.main_log.write_text(INCLUDED_LOG, encoding="utf-8")
        self.reports("缺少任务执行记录 :core:test")

    def test_stale_reports_without_execution_evidence(self):
        self.main_log.write_text("BUILD SUCCESSFUL in 2s\n", encoding="utf-8")
        self.reports("缺少任务执行记录 :core:test")

    def test_success_marker_must_be_after_tasks_and_unambiguous(self):
        for path, valid in ((self.main_log, MAIN_LOG), (self.included_log, INCLUDED_LOG)):
            for log in ("", "BUILD FAILED in 2s\n", "BUILD SUCCESSFUL in 2s\n" + valid,
                        "BUILD SUCCESSFUL in 2s\n" + valid.split("\n\n")[0],
                        valid + "BUILD FAILED in 2s\n"):
                with self.subTest(path=path, log=log):
                    path.write_text(log, encoding="utf-8")
                    self.reports(str(path))
            path.write_text(valid, encoding="utf-8")

    def test_unrelated_failed_task_in_either_log(self):
        for path, valid, task in ((self.main_log, MAIN_LOG, ":core:compileKotlin"),
                                  (self.included_log, INCLUDED_LOG, ":compileTestKotlin")):
            with self.subTest(path=path):
                failed = f"> Task {task} FAILED"
                path.write_text(f"{failed}\n{valid}", encoding="utf-8")
                self.reports(f"{path}: {failed}")
                path.write_text(valid, encoding="utf-8")

    def test_task_skip_states_in_both_builds(self):
        for status in ("UP-TO-DATE", "FROM-CACHE", "NO-SOURCE", "SKIPPED", "FAILED"):
            with self.subTest(status=status):
                self.main_log.write_text(MAIN_LOG.replace(":core:test", f":core:test {status}"),
                                         encoding="utf-8")
                self.reports(f":core:test {status}")
                self.main_log.write_text(MAIN_LOG, encoding="utf-8")
                self.included_log.write_text(INCLUDED_LOG.replace(":test", f":test {status}"),
                                             encoding="utf-8")
                self.reports(f":test {status}")

    def test_required_suite_missing_or_wrong_class(self):
        path = self.results[0]
        suite = ET.parse(path).getroot()
        name = suite.get("name")
        suite.find("testcase").set("classname", "unrelated.Test")
        ET.ElementTree(suite).write(path)
        self.reports(name)
        path.unlink()
        self.reports(name)

    def test_failures_errors_and_all_skipped(self):
        path = self.results[0]
        baseline = path.read_bytes()
        for status, attr, message in (("skipped", "skipped", "全部跳过"),
                                      ("failure", "failures", "失败/错误"),
                                      ("error", "errors", "失败/错误")):
            with self.subTest(status=status):
                suite = ET.fromstring(baseline)
                suite.set(attr, "1")
                ET.SubElement(suite.find("testcase"), status)
                ET.ElementTree(suite).write(path)
                self.reports(message)

    def test_invalid_xml_structure_and_counts(self):
        path = self.results[0]
        baseline = path.read_text(encoding="utf-8")
        bad_reports = [
            ("<testsuite", "XML 无法解析"),
            ("<testsuites/>", "缺少 testsuite"),
            ("<unexpected/>", "XML 根节点异常"),
            ('<testsuite name="empty" tests="0" skipped="0" failures="0" errors="0"/>', "没有 testcase"),
            (f'<testsuites tests="2">{baseline.split("?>", 1)[1]}</testsuites>', "元素数"),
            (f'<testsuites>{baseline.split("?>", 1)[1]}<testcase/></testsuites>', "非法元素"),
            (baseline.replace('tests="1"', 'tests="99"'), "元素数"),
            (baseline.replace('errors="0"', 'errors="oops"'), "errors"),
            (baseline.replace('skipped="0"', ''), "skipped"),
            (baseline.replace("<testsuite name=", "<testsuite title="), "testsuite 缺少 name"),
            (baseline.replace('name="example"', 'name=" "'), "缺少 name/classname"),
            (baseline.replace('classname=', 'class='), "缺少 name/classname"),
            (baseline.replace("<testcase ", "<garbage "), "非法元素"),
            (baseline.replace("</testsuite>", "<system-err><testcase/></system-err></testsuite>"), "非法元素"),
            (baseline.replace("</testsuite>", "<properties><testcase/></properties></testsuite>"), "非法元素"),
        ]
        for xml, message in bad_reports:
            with self.subTest(message=message):
                path.write_text(xml, encoding="utf-8")
                self.reports(message)

    def test_lint_warning_information_and_ignore(self):
        self.lint.write_text('<issues format="6"><issue severity="Warning"/><issue severity="Information"/>'
                             '<issue severity="Ignore"/></issues>', encoding="utf-8")
        self.assertIn("warnings=1", self.reports())

    def test_lint_fails_closed(self):
        for entry, message in (('<issue severity="Error"/>', "Error=1"),
                               ('<issue severity="Fatal"/>', "Fatal=1"),
                               ('<issue severity="Other"/>', "severity"),
                               ("<issue/>", "severity"), ("<wrong/>", "非法元素"),
                               ("<issue", "XML 无法解析")):
            with self.subTest(entry=entry):
                self.lint.write_text(f'<issues format="6">{entry}</issues>', encoding="utf-8")
                self.reports(message)
        for root in ("<issues/>", '<issues format=" "/>', '<unexpected format="6"/>'):
            with self.subTest(root=root):
                self.lint.write_text(root, encoding="utf-8")
                self.reports("带 format 属性的 issues")

    def test_blocker_blank_and_comment(self):
        for data in (b"", "# 注释\r\n  \t\r\n  # 注释\n".encode()):
            with self.subTest(data=data):
                self.blockers_file.write_bytes(data)
                result = self.cli("blockers", self.blockers_file)
                self.assertEqual(0, result.returncode, result.stderr)

    def test_blocker_fails_closed(self):
        result = self.cli("blockers", self.blockers_file)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(str(self.blockers_file), result.stderr)
        for data, message in ((b"# note\n [code-defect] blocked\n", "行号 2"),
                              (b"# comment\x00\n", "NUL"), (b"#\xff\n", "UTF-8")):
            with self.subTest(message=message):
                self.blockers_file.write_bytes(data)
                result = self.cli("blockers", self.blockers_file)
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stderr)

    def test_publish_history_keeps_tagged_baseline_and_exact_version(self):
        tagged = self.root / "tagged-history.txt"
        pending = self.root / "pending-history.txt"
        baseline = "# historical releases\n606 0.6.6\n700 0.7.0\n"
        tagged.write_text(baseline, encoding="utf-8")
        command = ("history", "--tagged", tagged, "--pending", pending,
                   "--version-name", "0.7.0", "--version-code", "700")
        for snapshot in (baseline, baseline + "# an appended note\n"):
            pending.write_text(snapshot, encoding="utf-8")
            result = self.cli(*command)
            self.assertEqual(0, result.returncode, result.stderr)
        for snapshot, error in (
            ("", "缺少与 tag 和 APK 一致"),
            (baseline.replace("700 0.7.0", "701 0.7.0"), "缺少与 tag 和 APK 一致"),
            (baseline.replace("606 0.6.6\n", ""), "改动了 tag 的版本历史基线"),
            (baseline.replace("606 0.6.6", "605 0.6.6"), "改动了 tag 的版本历史基线"),
            (baseline + "700 0.7.0\n", "重复"),
            (baseline + "700 0.7.1\n", "重复"),
            (baseline + "701 0.7.0\n", "重复"),
            (baseline + "700 0.7.1 extra\n", "格式非法"),
        ):
            with self.subTest(snapshot=snapshot):
                pending.write_text(snapshot, encoding="utf-8")
                result = self.cli(*command)
                self.assertNotEqual(0, result.returncode)
                self.assertIn(error, result.stderr)
        pending.unlink()
        result = self.cli(*command)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(str(pending), result.stderr)
        pending.write_text(baseline, encoding="utf-8")
        tagged.write_text(baseline.replace("700 0.7.0", "701 0.7.0"), encoding="utf-8")
        result = self.cli(*command)
        self.assertNotEqual(0, result.returncode)
        self.assertIn(f"{tagged}: 缺少与 tag 和 APK 一致", result.stderr)

    def test_self_test_rejects_empty_discovery_and_failures(self):
        cases = self.root / "self-tests"
        cases.mkdir()
        script = cases / "test_verify_release_gate.py"
        template = "import unittest\nclass Example(unittest.TestCase):\n    def {}(self):\n        {}\n"
        for name, body, valid in (("example", "pass", False),
                                  ("test_example", "self.fail('failed')", False),
                                  ("test_example", "pass", True)):
            with self.subTest(name=name, body=body):
                script.write_text(template.format(name, body), encoding="utf-8")
                result = self.cli("self-test", cases)
                self.assertEqual(valid, result.returncode == 0, result.stderr)

    def test_stale_apk_and_reports_are_removed(self):
        apk_output = self.root / "app/build/outputs/apk"
        for relative in ("release/app-release.apk", "release/output-metadata.json", "debug/debug.apk"):
            path = apk_output / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("stale output", encoding="utf-8")
        result = self.cli("clean-outputs", self.root)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((apk_output / "release").exists())
        self.assertTrue((apk_output / "debug/debug.apk").exists())
        self.assertFalse(self.lint.exists())
        for directory in SUITES:
            self.assertFalse((self.root / directory).exists())
        self.reports("缺少测试报告")

    def test_candidate_inputs_capture_status_and_sha_without_local_files(self):
        repo = self.root / "candidate"
        repo.mkdir()

        def git(*args):
            return subprocess.check_output(["git", *args], cwd=repo, text=True).strip()

        def write(relative, content):
            path = repo / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
            return path

        git("init", "--quiet")
        write("app/src/main/Modified.kt", "old")
        removed = write("app/src/main/Removed.kt", "delete")
        write("gradle.properties", "unchanged")
        write("app/src/main/credential/CredentialStore.kt", "source")
        write("app/src/nested/local.properties", "excluded from a tracked path")
        git("add", "app", "gradle.properties")
        base = git("write-tree")
        write("app/src/main/Modified.kt", "changed")
        removed.unlink()
        write("app/src/release/Added.kt", "untracked")
        for path in ("app/src/nested/signature.jks", "core/src/.signing/data",
                     "app/src/credentials.json", "app/build/output", "log/evidence"):
            write(path, "excluded")

        manifest = self.root / "inputs.jsonl"
        result = self.cli("inputs", "--root", repo, "--base", base, "--manifest", manifest)
        self.assertEqual(0, result.returncode, result.stderr)
        entries = {item["path"]: (item["status"], item["sha256"])
                   for item in map(json.loads, manifest.read_text(encoding="utf-8").splitlines())}
        self.assertEqual(
            {
                "app/src/main/Modified.kt": ("M", hashlib.sha256(b"changed").hexdigest()),
                "app/src/main/Removed.kt": ("D", None),
                "app/src/main/credential/CredentialStore.kt": ("=", hashlib.sha256(b"source").hexdigest()),
                "app/src/release/Added.kt": ("A", hashlib.sha256(b"untracked").hexdigest()),
                "gradle.properties": ("=", hashlib.sha256(b"unchanged").hexdigest()),
            },
            entries,
        )


if __name__ == "__main__":
    unittest.main()
