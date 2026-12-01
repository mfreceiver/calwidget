#!/usr/bin/env python3
"""Verify the reports of a freshly scheduled release build."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import unittest
import xml.etree.ElementTree as ET


MAIN_TASKS = (":core:test", ":app:testDebugUnitTest", ":app:assembleRelease", ":app:lintDebug")
PREFIX = "cn.vectory.calwidget"
REPORTS = {
    "core": ("core/build/test-results/test", {
        *(f"{PREFIX}.core.series.{name}Test" for name in (
            "TemporalDomain", "OccurrenceIdCodec", "ExpansionProperty", "OracleDifferential",
            "RecurrenceGolden", "ResourceZoneResolver", "ExpansionBudget", "EffectiveOccurrence",
        )),
        *(f"{PREFIX}.core.storage.{name}Test" for name in (
            "OccurrenceMutationState", "SchemaMigration", "SeriesSnapshot",
        )),
    }),
    "app": ("app/build/test-results/testDebugUnitTest", {
        f"{PREFIX}.ui.detail.OccurrenceConsumerTest",
        f"{PREFIX}.reminder.ReminderIdentityTest",
    }),
    "build-logic": ("build-logic/build/test-results/test", {"CalwJvmLibraryConventionTest"}),
}
COUNTS = ("tests", "skipped", "failures", "errors")
LINT_REPORT = "app/build/reports/lint-results-debug.xml"
APK_OUTPUT = "app/build/outputs/apk/release"


def verify_blockers(path):
    if not path.is_file():
        raise ValueError(f"{path}: 缺少阻断清单或路径不是普通文件")
    data = path.read_bytes()
    if b"\x00" in data:
        raise ValueError(f"{path}: 阻断清单含 NUL")
    try:
        lines = data.decode("utf-8").split("\n")
    except UnicodeDecodeError as exc:
        raise ValueError(f"{path}: 阻断清单不是 UTF-8") from exc
    active = [str(n) for n, line in enumerate(lines, 1)
              if line.strip() and not line.lstrip().startswith("#")]
    if active:
        raise ValueError(f"{path}: 存在发版阻断项（行号 {', '.join(active)}）")


def verify_log(path, tasks):
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except UnicodeDecodeError as exc:
        raise ValueError(f"{path}: Gradle 日志不是 UTF-8") from exc
    successes = []
    records = {}
    for i, line in enumerate(lines):
        if line.startswith("BUILD FAILED"):
            raise ValueError(f"{path}: {line}")
        if re.fullmatch(r"BUILD SUCCESSFUL(?: in .+)?", line):
            successes.append(i)
        if match := re.fullmatch(r"> Task (:\S+)(?:\s+(.+))?", line.rstrip()):
            task, outcome = match.groups()
            if outcome == "FAILED":
                raise ValueError(f"{path}: {line}")
            records.setdefault(task, []).append((i, outcome))
    if len(successes) != 1:
        raise ValueError(f"{path}: 应仅有一次 BUILD SUCCESSFUL，且无 BUILD FAILED")
    for task in tasks:
        matches = records.get(task, [])
        if not matches:
            raise ValueError(f"{path}: 缺少任务执行记录 {task}")
        if len(matches) != 1:
            raise ValueError(f"{path}: 任务日志重复 {task}")
        i, outcome = matches[0]
        if i >= successes[0] or outcome is not None:
            raise ValueError(f"{path}: 任务未实际执行或记录晚于构建结束: {lines[i]}")


def check_children(node, allowed, context):
    unknown = {child.tag for child in node} - allowed
    if unknown:
        raise ValueError(f"{context}: {node.tag} 含非法元素 {sorted(unknown)}")


def check_counts(node, observed, context, required=False):
    for attr, count in zip(COUNTS, observed):
        value = node.get(attr)
        if value is None and not required:
            continue
        if value is None or not re.fullmatch(r"[0-9]+", value) or int(value) != count:
            raise ValueError(f"{context}: {attr}={value!r} 与元素数 {count} 不符")


def xml_root(path):
    try:
        return ET.parse(path).getroot()
    except (ET.ParseError, LookupError) as exc:
        raise ValueError(f"{path}: XML 无法解析: {exc}") from exc


def junit_suites(top, path):
    if top.tag == "testsuite":
        return [top]
    if top.tag == "testsuites" and len(top):
        check_children(top, {"testsuite"}, path)
        return list(top)
    raise ValueError(f"{path}: 缺少 testsuite 或 XML 根节点异常 ({top.tag})")


def check_junit_metadata(node, context):
    for child in node:
        if child.tag == "properties":
            check_children(child, {"property"}, context)
            for prop in child:
                check_children(prop, set(), context)
        elif child.tag != "testcase":
            check_children(child, set(), context)


def inspect_suite(suite, context):
    meta = {"properties", "system-out", "system-err"}
    outcomes = {"skipped", "failure", "error"}
    check_children(suite, meta | {"testcase"}, context)
    cases = suite.findall("testcase")
    if not cases:
        raise ValueError(f"{context}: 没有 testcase")
    actual = [len(cases), 0, 0, 0]
    passed_classes = set()
    for case in cases:
        classname = case.get("classname")
        if not (classname or "").strip() or not case.get("name", "").strip():
            raise ValueError(f"{context}: testcase 缺少 name/classname")
        check_children(case, meta | outcomes, context)
        status = [child.tag for child in case if child.tag in outcomes]
        if len(status) > 1:
            raise ValueError(f"{context}: testcase 有多个结果: {case.get('name')}")
        if status:
            actual[("skipped", "failure", "error").index(status[0]) + 1] += 1
        else:
            passed_classes.add(classname)
        check_junit_metadata(case, context)
    check_junit_metadata(suite, context)
    check_counts(suite, actual, context, required=True)
    if actual[1] == actual[0]:
        raise ValueError(f"{context}: 测试报告全部跳过")
    if actual[2] or actual[3]:
        raise ValueError(f"{context}: 测试存在失败/错误: failures={actual[2]} errors={actual[3]}")
    return actual, passed_classes


def sum_counts(left, right):
    return [a + b for a, b in zip(left, right)]


def verify_junit(directory, required):
    files = sorted(directory.glob("*.xml"))
    if not files:
        raise ValueError(f"{directory}: 缺少测试报告")
    module_counts = [0, 0, 0, 0]
    passed = set()
    seen = set()
    for path in files:
        top = xml_root(path)
        file_counts = [0, 0, 0, 0]
        for suite in junit_suites(top, path):
            name = suite.get("name")
            if not (name or "").strip() or name in seen:
                raise ValueError(f"{path}: testsuite 缺少 name 或重复: {name}")
            seen.add(name)
            counts, classes = inspect_suite(suite, f"{path} ({name})")
            if name in classes:
                passed.add(name)
            file_counts = sum_counts(file_counts, counts)
        if top.tag == "testsuites":
            check_counts(top, file_counts, path)
        module_counts = sum_counts(module_counts, file_counts)
    if missing := required - passed:
        raise ValueError(f"{directory}: 缺少实际执行的套件: {', '.join(sorted(missing))}")
    return module_counts


def verify_lint(path):
    root = xml_root(path)
    if root.tag != "issues" or not root.get("format", "").strip():
        raise ValueError(f"{path}: 预期带 format 属性的 issues 根节点")
    check_children(root, {"issue", "lint-report-metadata"}, path)
    levels = [issue.get("severity") for issue in root.iter("issue")]
    invalid = [level for level in levels if level not in ("Fatal", "Error", "Warning", "Information", "Ignore")]
    if invalid:
        raise ValueError(f"{path}: lint 包含未知/缺失 severity: {invalid}")
    if "Fatal" in levels or "Error" in levels:
        raise ValueError(f"{path}: lint 存在 Error={levels.count('Error')} Fatal={levels.count('Fatal')}")
    return levels.count("Warning")


def verify_reports(args):
    verify_log(args.main_log, MAIN_TASKS)
    verify_log(args.included_log, (":test",))
    totals = {name: verify_junit(args.root / path, required)
              for name, (path, required) in REPORTS.items()}
    warnings = verify_lint(args.root / LINT_REPORT)
    tests, skipped, failures, errors = map(sum, zip(*totals.values()))
    by_task = " ".join(f"{name}={t}/{f}f/{e}e/{s}s/{t-s}run"
                       for name, (t, s, f, e) in totals.items())
    args.summary.write_text(
        f"tests={tests} skipped={skipped} failures={failures} errors={errors}\n"
        f"by_task: {by_task}\n"
        f"lint: errors=0 fatal=0 warnings={warnings}\n",
        encoding="utf-8",
    )


def parse_history(path, data):
    try:
        lines = data.decode("utf-8").split("\n")
    except UnicodeDecodeError as exc:
        raise ValueError(f"{path}: 版本历史不是 UTF-8") from exc
    entries = {}
    codes = set()
    for number, line in enumerate(lines, 1):
        if "\x00" in line:
            raise ValueError(f"{path}:{number}: 版本历史含 NUL")
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        match = re.fullmatch(r"([0-9]+)[ \t]+([0-9]+\.[0-9]+\.[0-9]+)", line)
        if not match:
            raise ValueError(f"{path}:{number}: 版本历史行格式非法")
        code = int(match[1])
        version = match[2]
        if version in entries or code in codes:
            raise ValueError(f"{path}:{number}: 版本历史的版本名或 versionCode 重复")
        entries[version] = code
        codes.add(code)
    return entries


def verify_history(args):
    tagged = args.tagged.read_bytes()
    pending = args.pending.read_bytes()
    for path, data in ((args.tagged, tagged), (args.pending, pending)):
        if parse_history(path, data).get(args.version_name) != args.version_code:
            raise ValueError(f"{path}: 缺少与 tag 和 APK 一致的版本历史行 "
                             f"{args.version_code} {args.version_name}")
    if pending != tagged and (not tagged.endswith(b"\n") or not pending.startswith(tagged)):
        raise ValueError(f"{args.pending}: 待推提交改动了 tag 的版本历史基线")


def self_test(directory):
    suite = unittest.defaultTestLoader.discover(str(directory), pattern="test_verify_release_gate.py")
    result = unittest.TextTestRunner().run(suite)
    if result.testsRun < 1 or not result.wasSuccessful():
        raise ValueError(f"{directory}: 发版门禁自测须发现并通过至少一项用例")


def clean_outputs(root):
    directories = [root / path for path, _ in REPORTS.values()] + [root / APK_OUTPUT]
    lint = root / LINT_REPORT
    for path in [*directories, lint]:
        for parent in path.relative_to(root).parents:
            if (root / parent).is_symlink():
                raise ValueError(f"{root / parent}: 清理路径含符号链接")
    for path in directories:
        if path.exists() or path.is_symlink():
            shutil.rmtree(path)
    lint.unlink(missing_ok=True)


# Include the module trees, Gradle configuration/wrapper and scripts used by the gate.
INPUT_PATHS = (
    "app", "core", "build-logic", "gradle", "gradlew", "build.gradle.kts",
    "gradle.properties", "settings.gradle.kts", "scripts/verify_release_gate.py",
    "scripts/test_verify_release_gate.py", "scripts/release_build.sh", "scripts/release_assert_apk.sh",
)
EXCLUDED_DIRS = {
    ".git", ".gradle", ".idea", ".kotlin", ".signing", ".cxx", ".externalnativebuild",
    "__pycache__",
}


def is_build_input(relative):
    parts = relative.lower().split("/")
    *parents, name = parts
    return (
        not EXCLUDED_DIRS.intersection(parents)
        and not (len(parents) > 1 and parts[1] == "build")
        and name not in {"local.properties", "keystore.properties", ".netrc"}
        and not name.endswith((".apk", ".aab", ".jks", ".keystore", ".p12", ".pem", ".key",
                               ".db", ".db-wal", ".db-shm", ".env"))
        and ".env." not in name
        and not (any(word in name for word in ("credential", "secret", "password", "token"))
                 and name.endswith((".json", ".properties", ".txt", ".yaml", ".yml")))
    )


def git_paths(root, *command):
    result = subprocess.run(["git", *command], cwd=root, stdout=subprocess.PIPE, check=True)
    return {path.decode("utf-8") for path in result.stdout.split(b"\0") if path}


def write_inputs(root, base, manifest):
    current = git_paths(root, "ls-files", "-z", "--cached", "--others", "--exclude-standard",
                        "--", *INPUT_PATHS)
    previous = changed = set()
    if base:
        previous = git_paths(root, "ls-tree", "-r", "-z", "--name-only", base, "--", *INPUT_PATHS)
        changed = git_paths(root, "diff", "-z", "--name-only", "--no-renames", base, "--", *INPUT_PATHS)
    with manifest.open("w", encoding="utf-8") as output:
        for relative in sorted(current | previous):
            if not is_build_input(relative):
                continue
            path = root / relative
            if relative in current and any(
                (root / part).is_symlink() for part in (Path(relative), *Path(relative).parents)
            ):
                raise ValueError(f"{relative}: 构建输入包含符号链接")
            if relative not in current or not path.exists():
                if relative in previous:
                    output.write(json.dumps({"path": relative, "status": "D", "sha256": None}) + "\n")
                continue
            status = "A" if relative not in previous else "M" if relative in changed else "="
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            output.write(json.dumps({"path": relative, "status": status, "sha256": digest}) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subcommands = parser.add_subparsers(dest="command", required=True)
    subcommands.add_parser("blockers").add_argument("file", type=Path)
    reports = subcommands.add_parser("reports")
    for option in ("root", "main-log", "included-log", "summary"):
        reports.add_argument(f"--{option}", type=Path, required=True)
    history = subcommands.add_parser("history")
    history.add_argument("--tagged", type=Path, required=True)
    history.add_argument("--pending", type=Path, required=True)
    history.add_argument("--version-name", required=True)
    history.add_argument("--version-code", type=int, required=True)
    subcommands.add_parser("self-test").add_argument("directory", type=Path)
    subcommands.add_parser("clean-outputs").add_argument("root", type=Path)
    inputs = subcommands.add_parser("inputs")
    inputs.add_argument("--root", type=Path, required=True)
    inputs.add_argument("--base")
    inputs.add_argument("--manifest", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "blockers":
            verify_blockers(args.file)
        elif args.command == "reports":
            verify_reports(args)
        elif args.command == "history":
            verify_history(args)
        elif args.command == "self-test":
            self_test(args.directory)
        elif args.command == "clean-outputs":
            clean_outputs(args.root)
        elif args.command == "inputs":
            write_inputs(args.root, args.base, args.manifest)
    except (OSError, ValueError, ImportError, subprocess.CalledProcessError) as exc:
        print(f"发版门禁失败: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
