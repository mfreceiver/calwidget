"""Self-test for verify_arch_guard.py: synthetic repositories in temp dirs plus a run against the real tree."""

import json
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
REPO = SCRIPTS.parent
sys.path.insert(0, str(SCRIPTS))

import verify_arch_guard as guard  # noqa: E402
import verify_release_gate as gate  # noqa: E402

CORE = "core/src/main/kotlin/cn/vectory/calwidget/core"
APP = "app/src/main/kotlin/cn/vectory/calwidget"
ENV = {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"}


def make_baseline(layer_order=None, edges=(), cycles=(), app_graph=None, ignored_catch=None, run_catching=None, guarded=0):
    """Build a complete baseline of the schema the guard validates."""

    def modules(value):
        return {"core": dict((value or {}).get("core", {})), "app": dict((value or {}).get("app", {}))}

    return {
        "_comment": "test baseline",
        "layer_order": list(layer_order or guard.DEFAULT_LAYER_ORDER),
        "edges": [{"from": a, "to": b, "count": c} for a, b, c in edges],
        "cycles": [list(cycle) for cycle in cycles],
        "app_graph": {"files": dict(app_graph or {})},
        "ignored_catch": modules(ignored_catch),
        "run_catching": modules(run_catching),
        "run_catching_cancellation_guarded": {"app": guarded},
    }


class SyntheticRepo:
    """A throwaway repository with the two production source sets and a baseline file."""

    def __init__(self, root):
        self.root = Path(root)
        for relative in guard.SOURCE_SETS.values():
            (self.root / relative).mkdir(parents=True)
        (self.root / "scripts").mkdir()
        self.set_baseline()

    def set_baseline(self, **kwargs):
        (self.root / guard.BASELINE_NAME).write_text(
            json.dumps(make_baseline(**kwargs), ensure_ascii=False, indent=2), encoding="utf-8"
        )

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(textwrap.dedent(text).lstrip("\n"), encoding="utf-8")
        return relative

    def core(self, package, name, text):
        relative = f"{CORE}/{package.replace('.', '/')}/{name}.kt"
        body = textwrap.dedent(text).strip("\n") + "\n"
        return self.write(relative, f"package {guard.ROOT_PACKAGE}.core.{package}\n{body}")

    def app(self, package, name, text):
        suffix = package.replace(".", "/")
        relative = f"{APP}/{suffix}/{name}.kt" if suffix else f"{APP}/{name}.kt"
        full = f"{guard.ROOT_PACKAGE}.{package}" if package else guard.ROOT_PACKAGE
        body = textwrap.dedent(text).strip("\n") + "\n"
        return self.write(relative, f"package {full}\n{body}")

    def baseline(self):
        return json.loads((self.root / guard.BASELINE_NAME).read_text(encoding="utf-8"))

    def run(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPTS / "verify_arch_guard.py"), "--root", str(self.root), *args],
            capture_output=True,
            text=True,
            timeout=30,
            env=ENV,
        )


def run_real(*args):
    return subprocess.run(
        [sys.executable, str(SCRIPTS / "verify_arch_guard.py"), *args],
        capture_output=True,
        text=True,
        timeout=120,
        env=ENV,
        cwd=REPO,
    )


class StripKotlinTest(unittest.TestCase):
    def test_comments_strings_and_char_literals_are_blanked_but_template_code_survives(self):
        text = textwrap.dedent(
            '''
            package cn.vectory.calwidget.core.model // import cn.vectory.calwidget.core.sync.X
            /* import cn.vectory.calwidget.core.sync.Y /* nested */ still comment */
            /** KDoc [cn.vectory.calwidget.core.sync.Z] AppGraph.events catch (_: Exception) */
            val a = "cn.vectory.calwidget.core.sync.W \\" AppGraph.runCatching"
            val b = """AppGraph.events /* not a comment */ ${AppGraph.events} $name"""
            val q = """hello""""
            val c = '"'
            val d = '\\u0041'
            val e = "x" // catch (_: Exception)
            val f = AppGraph.events
            '''
        ).lstrip("\n")
        stripped = guard.strip_kotlin(text)
        multi = guard.strip_kotlin('val m = $$"$AppGraph"\nval bt = "$`AppGraph`".length\nval lit = "first statement"\n')
        self.assertNotIn("AppGraph", multi.splitlines()[0])
        self.assertIn("$`AppGraph`", multi.splitlines()[1])
        self.assertEqual(multi.splitlines()[2].strip(), "val lit =  0")

        self.assertEqual(len(stripped), len(text))
        self.assertEqual(stripped.count("\n"), text.count("\n"))
        for symbol in ("core.sync.X", "core.sync.Y", "core.sync.Z", "core.sync.W", "hello"):
            self.assertNotIn(symbol, stripped)
        self.assertEqual(stripped.count('"'), 0)
        self.assertNotIn("catch (_: Exception)", stripped)
        self.assertNotIn("not a comment", stripped)
        self.assertEqual(stripped.count("AppGraph.events"), 2)  # the template expression + the real code
        self.assertIn("$name", stripped)
        self.assertEqual(guard.PACKAGE_RE.search(stripped).group("pkg"), f"{guard.ROOT_PACKAGE}.core.model")
        self.assertEqual([(c.name, c.type) for c in guard.catch_clauses(stripped)], [])

    def test_string_braces_stay_balanced_for_templates(self):
        text = 'val more = "more-${if (towardFuture) "end" else "start"}"\n'
        stripped = guard.strip_kotlin(text)
        self.assertIn("${if (towardFuture) ", stripped)
        self.assertEqual(stripped.count("{") - stripped.count("}"), 0)

    def test_split_and_node_mapping(self):
        self.assertEqual(guard.split_qualified("cn.vectory.calwidget.core.domain.MonthGrid.cells"), ("cn.vectory.calwidget.core.domain", "MonthGrid.cells"))
        self.assertEqual(guard.split_qualified("cn.vectory.calwidget.core.model.*"), ("cn.vectory.calwidget.core.model", "*"))
        self.assertEqual(guard.split_qualified("cn.vectory.calwidget.R.id.agenda"), ("cn.vectory.calwidget", "R.id.agenda"))
        self.assertEqual(guard.node_of("cn.vectory.calwidget"), "app.root")
        self.assertEqual(guard.node_of("cn.vectory.calwidget.ui.calendar"), "app.ui")
        self.assertEqual(guard.node_of("cn.vectory.calwidget.core.ical.syntax"), "core.ical.syntax")
        self.assertEqual(guard.node_of("cn.vectory.calwidget.core.ical.edit"), "core.ical.edit")
        self.assertEqual(guard.node_of("cn.vectory.calwidget.core.storage"), "core.storage")
        self.assertIsNone(guard.node_of("kotlinx.coroutines.Job"))
        self.assertIsNone(guard.node_of("cn.vectory.other"))

    def test_lowercase_top_level_symbols_need_a_declared_owner_package(self):
        root = guard.ROOT_PACKAGE
        ical = f"{root}.core.ical"
        declared = {ical: {"fold"}}
        # ``core.ical.fold`` is a top-level function of the declared package core.ical (which declares it),
        # not a sub-package.
        self.assertEqual(guard.split_qualified(f"{ical}.fold", {ical}, declared), (ical, "fold"))
        # A member reached through that function still belongs to core.ical: there is no package ``core.ical.fold.bar``.
        self.assertEqual(guard.split_qualified(f"{ical}.fold.bar", {ical}, declared), (ical, "fold.bar"))
        self.assertEqual(guard.split_qualified(f"{ical}.marker.length", {ical}, {ical: {"marker"}}), (ical, "marker.length"))
        # Without the declaration the all-lower-case path stays a whole package, so it fails closed ...
        self.assertEqual(guard.split_qualified(f"{ical}.fold", {ical}), (f"{ical}.fold", ""))
        self.assertEqual(guard.split_qualified(f"{ical}.fold", set(), declared), (f"{ical}.fold", ""))
        self.assertEqual(guard.split_qualified(f"{ical}.fold", {f"{root}.core.series"}, declared), (f"{ical}.fold", ""))
        # ... and a lower-case symbol of another package does not vouch for it either.
        self.assertEqual(guard.split_qualified(f"{ical}.syntax", {ical, f"{ical}.syntax"}, {ical: {"syntax"}}), (f"{ical}.syntax", ""))
        # The longest declared package prefix owns the reference: an upper-case sub-package is not cut short.
        self.assertEqual(guard.split_qualified(f"{ical}.Sub.Util", {ical, f"{ical}.Sub"}), (f"{ical}.Sub", "Util"))
        # Without a declared package the first upper-case segment starts the symbol, whatever is declared.
        self.assertEqual(guard.split_qualified(f"{ical}.Fold.bar", set(), declared), (ical, "Fold.bar"))
        # Packages outside the application prefix are never owners.
        self.assertEqual(guard.split_qualified("kotlinx.coroutines.fold", {"kotlinx.coroutines"}), ("kotlinx.coroutines.fold", ""))

    def test_top_level_symbols_come_from_depth_zero_declarations_only(self):
        body = guard.strip_kotlin(
            "package p\n"
            "import q.R\n"
            "val marker = 1\n"
            "var `odd name` = 2\n"
            "fun fold(text: String): String = text\n"
            "fun <T> generic(x: T): T = x\n"
            "fun String.extension(): Int = length\n"
            "fun String.`dotted name`(): Int = 1\n"
            "fun interface Callback { fun run() }\n"
            "class Box { fun member() = 1; val property = 2 }\n"
            "interface Thing\n"
            "object Singleton\n"
            "typealias Alias = Map<String, Int>\n"
            "fun local() { fun nested() = 1; val inner = 2; run { val inLambda = 3 } }\n"
            "fun params(box: Box, name: String) = box.member() + name.length\n"
        )
        self.assertEqual(
            guard.top_level_symbols(body),
            {"marker", "odd name", "fold", "generic", "extension", "dotted name", "Callback", "Box", "Thing", "Singleton", "Alias", "local", "params"},
        )

    def test_top_level_symbols_read_nested_generics_and_receivers(self):
        # sol 第 3 轮反例 5: ``fun <T : Comparable<T>> foldDeep`` is a function — the nested ``<...>`` must
        # not hide it, or ``core.ical.foldDeep`` would pass for an unregistered package. Receivers may be
        # nullable, generic, qualified, parenthesised or backtick-quoted; the declared name is the last one.
        body = guard.strip_kotlin(
            "fun <T : Comparable<T>> foldDeep(items: List<T>): T = items.first()\n"
            "fun <T : Comparable<T>> @Mark List<T>.foldAnnotated(): T = first()\n"
            "fun <T> @[Mark Tag] List<T>.foldGrouped(): Int = size\n"
            "fun <T : Comparable<T>> List<List<T>>.foldAll(): T = first().first()\n"
            'fun String?.orBlank(): String = this ?: ""\n'
            "fun `odd Type`.part(): Int = 1\n"
            "fun ((Int) -> Unit).invokeTwice() = 2\n"
            "val <T> List<T>.second: T get() = this[1]\n"
            "fun <T : Map<K, V>, K, V> Map<K, V>.keysOf(v: V): Set<K> = emptySet()\n"
            "fun <T> List<T>.`dotted name`(): Int = 1\n"
        )
        self.assertEqual(
            guard.top_level_symbols(body),
            {"foldDeep", "foldAnnotated", "foldGrouped", "foldAll", "orBlank", "part", "invokeTwice", "second", "keysOf", "dotted name"},
        )
        # The steps of a declaration name: the type list is skipped balanced (line breaks included) ...
        self.assertEqual(guard.declaration_name(body, 0, "fun"), ("foldDeep", body.index(" foldDeep") + len(" foldDeep")))
        self.assertEqual(guard.declaration_name(body, body.index("val <T>"), "val"), ("second", body.index(".second:") + len(".second")))
        self.assertEqual(guard.skip_type_arguments("Map<String,\n    List<Pair<Int, Int>>>", 3), len("Map<String,\n    List<Pair<Int, Int>>>"))
        self.assertEqual(guard.skip_type_arguments("<T : (Int) -> Unit>", 0), len("<T : (Int) -> Unit>"))
        # ... and anything that is not a closed list is the fuse: no name is invented.
        self.assertEqual(guard.skip_type_arguments("(Int) -> Unit", 0), None)
        self.assertEqual(guard.skip_type_arguments("a < b; c > d", 2), None)
        self.assertEqual(guard.skip_type_arguments("a < (b", 2), None)
        self.assertEqual(guard.skip_type_arguments("a < b", 2), None)
        self.assertEqual(guard.declaration_name("fun <T List<T>.broken() = 1", 0, "fun"), (None, len("fun <T List<T>.broken() = 1")))
        self.assertEqual(guard.identifier_at("class", 0), (None, 5))
        self.assertEqual(guard.identifier_at("`class`", 0), ("class", 7))

    def test_qualified_names_ignore_whitespace_and_backticks(self):
        # Comments are blanked (same length) before names are normalised, so the dots keep their positions.
        spaced = guard.strip_kotlin("cn /* c */ . vectory\n    . `calwidget` . core . a")
        self.assertEqual(guard.normalize_qualified(spaced), "cn.vectory.calwidget.core.a")
        code = guard.strip_kotlin("val a = cn /* c */ . vectory . calwidget . core . a . A\nval b = `cn` . vectory .\n    calwidget.core.a.*\nval c = cn.vectory.calwidget.core.a.B\nval d = xc.vectory.calwidget.core.a.C\n")
        self.assertEqual(
            [guard.normalize_qualified(m.group()) for m in guard.QUALIFIED_RE.finditer(code)],
            ["cn.vectory.calwidget.core.a.A", "cn.vectory.calwidget.core.a.*", "cn.vectory.calwidget.core.a.B"],
        )
        self.assertEqual(guard.normalize_qualified(guard.PACKAGE_RE.search(guard.strip_kotlin("package cn . vectory . calwidget . core . a\n")).group("pkg")), "cn.vectory.calwidget.core.a")
        imports = guard.IMPORT_RE.finditer(guard.strip_kotlin("import cn . vectory . calwidget . core . a . A as AA\nimport `cn`.vectory.calwidget.core.a.*\n"))
        self.assertEqual([(guard.normalize_qualified(m.group("path")), m.group("alias")) for m in imports], [("cn.vectory.calwidget.core.a.A", "AA"), ("cn.vectory.calwidget.core.a.*", None)])

    def test_labels_are_not_runcatching_sites(self):
        self.assertEqual(guard.RUN_CATCHING_RE.findall("val x = runCatching { 1 }.onFailure { return@runCatching }"), ["runCatching"])
        self.assertEqual(guard.RUN_CATCHING_RE.findall("fooRunCatching() @runCatching"), [])
        # ``import kotlin.runCatching as ignoreFailure`` is still a runCatching site.
        self.assertEqual(
            [
                m.group()
                for m in guard.find_run_catching_calls(
                    "val x = runCatching { 1 }.onFailure { return@runCatching }; skip@runCatching { 2 }; 跳过@runCatching { 3 }; `return`@runCatching { 4 }"
                )
            ],
            ["runCatching", "runCatching", "runCatching", "runCatching"],
        )
        pattern = guard.run_catching_pattern(["ignoreFailure", "save!"])
        self.assertEqual(
            pattern.findall("ignoreFailure { 1 } `save!` { 2 } runCatching { 3 } notignoreFailure() myignoreFailure save!"),
            ["ignoreFailure", "`save!`", "runCatching"],
        )


class PackageGraphTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="calw-arch-")
        self.addCleanup(self._tmp.cleanup)
        self.repo = SyntheticRepo(self._tmp.name)
        self.repo.set_baseline(layer_order=["core.a", "core.b", "core.c"])

    def test_multi_hop_cycle_fails_and_dag_passes(self):
        # Low -> high layers: core.c, core.b, core.a, so a -> b -> c is the allowed direction.
        self.repo.set_baseline(layer_order=["core.c", "core.b", "core.a"])
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nclass A(val b: B)\n")
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.c.C\nclass B(val c: C)\n")
        self.repo.core("c", "C", f"import {guard.ROOT_PACKAGE}.core.a.A\nclass C(val a: A)\n")

        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("新增环: core.a -> core.b -> core.c -> core.a", result.stderr)
        # The closing edge climbs the layers; the forward edges are listed as cycle evidence only.
        self.assertIn("新增逆向边 core.c -> core.a（分层只允许 core.a -> core.c）: " + f"{CORE}/c/C.kt:2 (import A)", result.stderr)
        self.assertIn(f"    core.a -> core.b: {CORE}/a/A.kt:2 (import B)", result.stderr)
        self.assertIn(f"    core.b -> core.c: {CORE}/b/B.kt:2 (import C)", result.stderr)
        self.assertNotIn("新增环内边", result.stderr)
        self.assertNotIn("架构守卫通过", result.stdout)

        self.repo.core("c", "C", "class C\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stderr, "")
        self.assertIn("架构守卫通过", result.stdout)
        self.assertIn("跨包边 2（遗留 0", result.stdout)

    def test_legacy_cycle_is_exempt_until_strict_but_cannot_grow(self):
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nclass A\nclass A2\n")
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.c.C\nclass B\n")
        self.repo.core("c", "C", f"import {guard.ROOT_PACKAGE}.core.a.A\nclass C\n")
        self.repo.set_baseline(
            layer_order=["core.a", "core.b", "core.c"],
            edges=[("core.a", "core.b", 1), ("core.b", "core.c", 1), ("core.c", "core.a", 1)],
            cycles=[["core.a", "core.b", "core.c"]],
        )
        legacy = self.repo.run()
        self.assertEqual(legacy.returncode, 0, legacy.stdout + legacy.stderr)
        strict = self.repo.run("--strict-no-cycles")
        self.assertEqual(strict.returncode, 1)
        self.assertIn("存在环（--strict-no-cycles）: core.a -> core.b -> core.c -> core.a", strict.stderr)

        # A forward edge inside a legacy cycle still grows the cycle.
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.c.C\nimport {guard.ROOT_PACKAGE}.core.a.A2\nclass B\n")
        grown = self.repo.run()
        self.assertEqual(grown.returncode, 1)
        self.assertIn("新增环内边 core.b -> core.a", grown.stderr)
        self.assertIn(f"{CORE}/b/B.kt:3 (import A2)", grown.stderr)
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.c.C\nclass B\n")

        # A reverse edge into the cycle is reported as such.
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nimport {guard.ROOT_PACKAGE}.core.c.C\nclass A\nclass A2\n")
        reverse = self.repo.run()
        self.assertEqual(reverse.returncode, 1)
        self.assertIn("新增逆向边 core.a -> core.c（分层只允许 core.c -> core.a）", reverse.stderr)
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nclass A\nclass A2\n")

        # More evidence on a legacy edge than the baseline allows.
        self.repo.core("c", "C", f"import {guard.ROOT_PACKAGE}.core.a.A\nimport {guard.ROOT_PACKAGE}.core.a.A2\nclass C\n")
        counted = self.repo.run()
        self.assertEqual(counted.returncode, 1)
        self.assertIn("遗留边 core.c -> core.a 的引用数 2 超过基线 1", counted.stderr)

    def test_comments_and_strings_never_count_as_dependencies_or_ratchets(self):
        self.repo.set_baseline(layer_order=["core.model", "app.ui"])
        self.repo.core(
            "model",
            "Clean",
            f'''
            // import {guard.ROOT_PACKAGE}.core.sync.SyncEngine
            /* {guard.ROOT_PACKAGE}.core.sync.SyncEngine */
            /** [cn.vectory.calwidget.ui.MainActivity] */
            val reflect = Class.forName("android.os.Debug")
            val action = "cn.vectory.calwidget.extra.DRAFT_HANDOFF"
            val sql = """SELECT 1 /* import android.os.Log */"""
            ''',
        )
        self.repo.app(
            "ui",
            "Clean",
            '''
            // AppGraph.events.load()
            /* AppGraph::prepareSync */
            /** AppGraph.settingsRepository */
            val text = "AppGraph.events catch (_: Exception) runCatching"
            val raw = """catch (_: Exception) ${'$'}name"""
            ''',
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("AppGraph 引用 0 处 / 0 文件", result.stdout)
        self.assertIn("catch (_: Exception) core 0 处 / app 0 处", result.stdout)
        self.assertIn("runCatching core 0 处 / app 0 处", result.stdout)
        self.assertIn("跨包边 0", result.stdout)

        self.repo.app("ui", "Template", 'val label = "${AppGraph.events.load()}"\n')
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("AppGraph 引用: 新增文件 app/src/main/kotlin/cn/vectory/calwidget/ui/Template.kt（1 处）", result.stderr)

    def test_alias_import_and_qualified_call_are_dependency_edges(self):
        self.repo.set_baseline(layer_order=["core.model", "core.sync"])
        self.repo.core(
            "model",
            "Alias",
            f'''
            import {guard.ROOT_PACKAGE}.core.sync.SyncEngine as Engine

            class Alias(val engine: Engine)
            ''',
        )
        self.repo.core(
            "model",
            "Qualified",
            f'''
            fun load() = {guard.ROOT_PACKAGE}.core.sync.SyncEngine().run()
            ''',
        )
        self.repo.core(
            "model",
            "Wildcard",
            f'''
            import {guard.ROOT_PACKAGE}.core.sync.*
            import {guard.ROOT_PACKAGE}.core.model.Event
            fun x() = run()
            ''',
        )
        scanned = {
            source.path.rsplit("/", 1)[1]: source
            for source in guard.scan_sources(self.repo.root)
            if source.path.endswith(("Alias.kt", "Qualified.kt"))
        }
        self.assertEqual(
            [(ref.line, ref.package, ref.symbol, ref.kind) for ref in scanned["Alias.kt"].refs],
            [(2, f"{guard.ROOT_PACKAGE}.core.sync", "SyncEngine", "import")],
        )
        self.assertEqual(
            [(ref.line, ref.package, ref.symbol, ref.kind) for ref in scanned["Qualified.kt"].refs],
            [(2, f"{guard.ROOT_PACKAGE}.core.sync", "SyncEngine", "qualified")],
        )

        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("新增逆向边 core.model -> core.sync（分层只允许 core.sync -> core.model）", result.stderr)
        self.assertIn(f"{CORE}/model/Alias.kt:2 (import SyncEngine)", result.stderr)
        self.assertIn(f"{CORE}/model/Qualified.kt:2 (qualified SyncEngine)", result.stderr)
        self.assertIn(f"{CORE}/model/Wildcard.kt:2 (import *)", result.stderr)
        # A same-package reference and an in-node sub-package import are not edges.
        self.assertNotIn("Event", result.stderr)

    def test_qualified_names_with_whitespace_comments_and_backticks_are_edges(self):
        self.repo.set_baseline(layer_order=["core.model", "core.sync"])
        self.repo.core(
            "model",
            "Spaced",
            f'''
            import {guard.ROOT_PACKAGE} . core . sync . SyncEngine as Engine
            val engine = cn /* gap */ . vectory
                . calwidget . core . sync . SyncEngine()
            val other = `cn` . vectory . calwidget . core . sync . SyncEngine
            ''',
        )
        scanned = next(source for source in guard.scan_sources(self.repo.root) if source.path.endswith("Spaced.kt"))
        self.assertEqual(
            [(ref.line, ref.package, ref.symbol, ref.kind) for ref in scanned.refs],
            [
                (2, f"{guard.ROOT_PACKAGE}.core.sync", "SyncEngine", "import"),
                (3, f"{guard.ROOT_PACKAGE}.core.sync", "SyncEngine", "qualified"),
                (5, f"{guard.ROOT_PACKAGE}.core.sync", "SyncEngine", "qualified"),
            ],
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("新增逆向边 core.model -> core.sync（分层只允许 core.sync -> core.model）", result.stderr)
        self.assertIn(f"跨包边 1（遗留 0，证据 3 处）", result.stdout)

    def test_lowercase_top_level_function_belongs_to_its_declared_package(self):
        self.repo.set_baseline(layer_order=["core.ical", "core.series"])
        self.repo.core("ical", "Fold", "fun fold(text: String): String = text\n")
        self.repo.core("series", "Series", f"import {guard.ROOT_PACKAGE}.core.ical.fold\nfun x(t: String) = fold(t) + {guard.ROOT_PACKAGE}.core.ical.fold(t)\n")
        scanned = next(source for source in guard.scan_sources(self.repo.root) if source.path.endswith("Series.kt"))
        # ``core.ical.fold`` is the function ``fold`` of the declared package core.ical (which has sub-package
        # nodes), not an unregistered package node ``core.ical.fold``.
        self.assertEqual(
            [(ref.line, ref.package, ref.symbol, ref.kind) for ref in scanned.refs],
            [(2, f"{guard.ROOT_PACKAGE}.core.ical", "fold", "import"), (3, f"{guard.ROOT_PACKAGE}.core.ical", "fold", "qualified")],
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("跨包边 1（遗留 0，证据 2 处）", result.stdout)

        # Without a declared owner the all-lower-case path is a package that is only referenced: fail closed.
        (self.repo.root / CORE / "ical" / "Fold.kt").unlink()
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"未登记的包节点 core.ical.fold: {CORE}/series/Series.kt", result.stderr)

        # A really declared new package is reported by its own source file.
        self.repo.core("ical.fold", "Util", "object Util\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"未登记的包节点 core.ical.fold: {CORE}/ical/fold/Util.kt", result.stderr)
        self.assertNotIn("未登记的包节点 core.ical:", result.stderr)

    def test_lowercase_symbol_members_and_uppercase_sub_packages_are_attributed_by_declaration(self):
        # ``core.ical.marker.length`` reaches a member of the lower-case top-level property ``marker`` that
        # core.ical declares: the edge goes to core.ical and no package ``core.ical.marker`` is invented.
        self.repo.set_baseline(layer_order=["core.ical", "core.series"])
        self.repo.core("ical", "Marker", "val marker = StringBuilder()\n")
        self.repo.core("series", "Series", f"fun x() = {guard.ROOT_PACKAGE}.core.ical.marker.length\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("跨包边 1（遗留 0，证据 1 处）", result.stdout)
        scanned = next(source for source in guard.scan_sources(self.repo.root) if source.path.endswith("Series.kt"))
        self.assertEqual([(ref.package, ref.symbol) for ref in scanned.refs], [(f"{guard.ROOT_PACKAGE}.core.ical", "marker.length")])

        # An upper-case sub-package that is really declared owns the reference instead of being cut into a symbol.
        self.repo.set_baseline(layer_order=["core.ical", "core.ical.Sub", "core.series"])
        self.repo.core("ical.Sub", "Util", "object Util\n")
        self.repo.core("series", "Series", f"fun x() = {guard.ROOT_PACKAGE}.core.ical.Sub.Util\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("跨包边 1（遗留 0，证据 1 处）", result.stdout)
        scanned = next(source for source in guard.scan_sources(self.repo.root) if source.path.endswith("Series.kt"))
        self.assertEqual([(ref.package, ref.symbol) for ref in scanned.refs], [(f"{guard.ROOT_PACKAGE}.core.ical.Sub", "Util")])

        # Without the declaration the same path is an undeclared package and fails closed.
        (self.repo.root / CORE / "ical" / "Marker.kt").unlink()
        self.repo.core("series", "Series", f"fun x() = {guard.ROOT_PACKAGE}.core.ical.marker.length\n")
        self.repo.set_baseline(layer_order=["core.ical", "core.ical.Sub", "core.series"])
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"未登记的包节点 core.ical.marker: {CORE}/series/Series.kt", result.stderr)
        # A lower-case symbol declared in another package does not vouch for it.
        self.repo.core("series", "Marker", "val marker = 1\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn(f"未登记的包节点 core.ical.marker: {CORE}/series/Series.kt", result.stderr)

    def test_generated_root_symbols_are_not_edges_but_main_activity_is(self):
        self.repo.set_baseline(layer_order=["app.root", "app.widget"])
        self.repo.app("", "MainActivity", "class MainActivity\n")
        self.repo.app("widget", "Loader", f"import {guard.ROOT_PACKAGE}.R\nimport {guard.ROOT_PACKAGE}.BuildConfig\nfun x() = R.id.agenda\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("跨包边 0", result.stdout)
        # app.widget sits above app.root, so a widget may reference the entry Activity (forward edge) ...
        self.repo.app("widget", "Launcher", f"import {guard.ROOT_PACKAGE}.MainActivity\nfun open(c: Context) {{ c.startActivity(Intent(c, MainActivity::class.java)) }}\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("跨包边 1（遗留 0", result.stdout)
        # ... but the root package may not reach down into the widget package.
        self.repo.app("", "Host", f"import {guard.ROOT_PACKAGE}.widget.Loader\nfun host() = Loader\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("新增逆向边 app.root -> app.widget（分层只允许 app.widget -> app.root）", result.stderr)
        self.assertIn(f"{APP}/Host.kt:2 (import Loader)", result.stderr)

    def test_referenced_package_without_sources_is_a_node(self):
        self.repo.set_baseline(layer_order=["core.read", "core.model"])
        self.repo.core("model", "Reader", f"import {guard.ROOT_PACKAGE}.core.read.Timeline\nval t: Timeline? = null\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("包节点 2，跨包边 1", result.stdout)
        self.repo.set_baseline(layer_order=["core.model"])
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("未登记的包节点 core.read: core/src/main/kotlin/cn/vectory/calwidget/core/model/Reader.kt", result.stderr)

    def test_shrunken_legacy_cycle_is_only_a_notice(self):
        self.repo.set_baseline(
            layer_order=["core.a", "core.b", "core.c"],
            edges=[("core.a", "core.b", 1), ("core.b", "core.a", 1), ("core.a", "core.c", 1), ("core.c", "core.a", 1)],
            cycles=[["core.a", "core.b", "core.c"]],
        )
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nimport {guard.ROOT_PACKAGE}.core.c.C\nclass A\n")
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.a.A\nclass B\n")
        self.repo.core("c", "C", "class C\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stderr, "")
        self.assertNotIn("提示", result.stdout)
        tightness = self.repo.run("--check-baseline-tightness")
        self.assertEqual(tightness.returncode, 0, tightness.stdout + tightness.stderr)
        self.assertIn("提示: 遗留环已缩小为 core.a <-> core.b，可收紧基线", tightness.stdout)
        self.assertNotIn("遗留环已消失", tightness.stdout)
        self.assertEqual(self.repo.run("--write-baseline").returncode, 0)
        self.assertEqual(self.repo.baseline()["cycles"], [["core.a", "core.b"]])

    def test_cycle_identity_is_set_equality_not_sorted_names(self):
        # {a, b, c} shrank to {b, c}: a proper subset of the legacy cycle, whatever the sorted names say.
        self.repo.set_baseline(
            layer_order=["core.c", "core.b", "core.a"],
            edges=[("core.b", "core.c", 1), ("core.c", "core.b", 1), ("core.a", "core.b", 1), ("core.a", "core.c", 1)],
            cycles=[["core.a", "core.b", "core.c"]],
        )
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nimport {guard.ROOT_PACKAGE}.core.c.C\nclass A\n")
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.c.C\nclass B\n")
        self.repo.core("c", "C", f"import {guard.ROOT_PACKAGE}.core.b.B\nclass C\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        tightness = self.repo.run("--check-baseline-tightness")
        self.assertEqual(tightness.returncode, 0, tightness.stdout + tightness.stderr)
        self.assertIn("提示: 遗留环已缩小为 core.b <-> core.c，可收紧基线", tightness.stdout)
        self.assertNotIn("新增环", tightness.stderr)

        # A cycle disjoint from the legacy one is new even when its sorted names sort before the legacy ones.
        self.repo.set_baseline(
            layer_order=["core.x", "core.c", "core.b", "core.a"],
            edges=[("core.b", "core.c", 1), ("core.c", "core.b", 1), ("core.a", "core.x", 1), ("core.x", "core.a", 1)],
            cycles=[["core.b", "core.c"]],
        )
        self.repo.core("x", "X", f"import {guard.ROOT_PACKAGE}.core.a.A\nclass X\n")
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.x.X\nclass A\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertRegex(result.stderr, r"新增环: (core\.a -> core\.x -> core\.a|core\.x -> core\.a -> core\.x)")
        self.assertNotIn("遗留环已缩小", result.stdout + result.stderr)

        # One added member makes the legacy cycle grow: not a subset, so it is a new cycle.
        self.repo.set_baseline(
            layer_order=["core.x", "core.c", "core.b", "core.a"],
            edges=[("core.b", "core.c", 1), ("core.c", "core.b", 1), ("core.a", "core.b", 1), ("core.a", "core.c", 1)],
            cycles=[["core.b", "core.c"]],
        )
        self.repo.core("x", "X", "class X\n")
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.b.B\nimport {guard.ROOT_PACKAGE}.core.c.C\nclass A\n")
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.a.A\nimport {guard.ROOT_PACKAGE}.core.c.C\nclass B\n")
        self.repo.core("c", "C", f"import {guard.ROOT_PACKAGE}.core.b.B\nclass C\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("新增环: ", result.stderr)

    def test_unregistered_node_fails_closed(self):
        self.repo.set_baseline(layer_order=["core.model"])
        self.repo.core("model", "Event", "class Event\n")
        self.assertEqual(self.repo.run().returncode, 0)
        self.repo.core("util", "Dates", "object Dates\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("未登记的包节点 core.util: core/src/main/kotlin/cn/vectory/calwidget/core/util/Dates.kt", result.stderr)

    def test_core_may_not_touch_android_or_app(self):
        self.repo.set_baseline(layer_order=["core.model", "app.ui"])
        self.repo.core("model", "Log", "import android.util.Log\nfun log() = Log.w(\"x\")\n")
        self.repo.core("model", "Bridge", f"import {guard.ROOT_PACKAGE}.ui.Theme\nfun theme() = Theme\n")
        self.repo.app("ui", "Theme", "object Theme\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn(":core 不得引入 Android SDK 类: core/src/main/kotlin/cn/vectory/calwidget/core/model/Log.kt:2 (import android.util.Log)", result.stderr)
        self.assertIn(f":core 不得引用 :app: core/src/main/kotlin/cn/vectory/calwidget/core/model/Bridge.kt:2 (import Theme)", result.stderr)

    def test_malformed_baseline_fails_closed(self):
        for broken in (
            "",
            "[]",
            json.dumps({"layer_order": ["core.model"]}),
            json.dumps(make_baseline(layer_order=["core.model"], edges=[("core.model", "core.sync", 1)])),
            json.dumps({**make_baseline(), "ap_graph": {"files": {}}}),
        ):
            with self.subTest(baseline=broken):
                (self.repo.root / guard.BASELINE_NAME).write_text(broken, encoding="utf-8")
                result = self.repo.run()
                self.assertEqual(result.returncode, 1)
                self.assertIn("架构守卫失败:", result.stderr)
        (self.repo.root / guard.BASELINE_NAME).unlink()
        self.assertIn("缺少架构基线文件", self.repo.run().stderr)

    def test_write_baseline_only_tightens(self):
        # core.b is the lower layer, so core.b -> core.a is a legacy (reverse) edge that gets recorded.
        self.repo.set_baseline(layer_order=["core.b", "core.a"], edges=[("core.b", "core.a", 1)])
        self.repo.core("a", "A", "class A\n")
        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.a.A\nclass B\n")
        result = self.repo.run("--write-baseline")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        written = self.repo.baseline()
        self.assertEqual(written["edges"], [{"from": "core.b", "to": "core.a", "count": 1}])
        self.assertEqual(written["layer_order"], ["core.b", "core.a"])

        self.repo.core("b", "B", "class B\n")
        self.assertEqual(self.repo.run("--write-baseline").returncode, 0)
        self.assertEqual(self.repo.baseline()["edges"], [])

        self.repo.core("b", "B", f"import {guard.ROOT_PACKAGE}.core.a.A\nclass B\n")
        refused = self.repo.run("--write-baseline")
        self.assertEqual(refused.returncode, 1)
        self.assertEqual(self.repo.baseline()["edges"], [])
        self.assertIn("新增逆向边 core.b -> core.a", refused.stderr)

    def test_tightness_notices_and_strict_baseline(self):
        # Low -> high: core.c, core.b, core.a. Observed tree: only core.a -> core.c (forward, once).
        self.repo.set_baseline(
            layer_order=["core.c", "core.b", "core.a"],
            edges=[("core.b", "core.a", 1), ("core.a", "core.b", 1), ("core.a", "core.c", 2)],
            cycles=[["core.a", "core.b"]],
            app_graph={f"{APP}/ui/Old.kt": 1},
        )
        self.repo.core("a", "A", f"import {guard.ROOT_PACKAGE}.core.c.C\nclass A\n")
        self.repo.core("c", "C", "class C\n")
        plain = self.repo.run()
        self.assertEqual(plain.returncode, 0, plain.stdout + plain.stderr)
        self.assertNotIn("提示", plain.stdout)

        tightness = self.repo.run("--check-baseline-tightness")
        self.assertEqual(tightness.returncode, 0, tightness.stdout + tightness.stderr)
        self.assertEqual(tightness.stderr, "")
        self.assertEqual(tightness.stdout.count("提示: "), 5)
        for notice in (
            "提示: 遗留环已消失，可从基线移除: core.a <-> core.b",
            "提示: 遗留边 core.a -> core.b 已消失（基线 1），可从基线移除",
            "提示: 遗留边 core.b -> core.a 已消失（基线 1），可从基线移除",
            "提示: 遗留边 core.a -> core.c 的引用数 1 低于基线 2，可收紧",
            "提示: AppGraph 引用: app/src/main/kotlin/cn/vectory/calwidget/ui/Old.kt 已无引用（基线 1），可从基线移除",
        ):
            self.assertIn(notice, tightness.stdout)

        strict = self.repo.run("--strict-baseline")
        self.assertEqual(strict.returncode, 1)
        self.assertEqual(strict.stderr.count("架构守卫失败: 基线可收紧: "), 5)
        self.assertNotIn("提示", strict.stdout)

        # Re-baselining from the observed tree keeps the forward edge out (only legacy edges are
        # recorded) and makes the strict mode green again.
        self.assertEqual(self.repo.run("--write-baseline").returncode, 0)
        written = self.repo.baseline()
        self.assertEqual(written["edges"], [])
        self.assertEqual(written["cycles"], [])
        self.assertEqual(written["app_graph"], {"files": {}})
        self.assertEqual(written["layer_order"], ["core.c", "core.b", "core.a"])
        self.assertEqual(self.repo.run("--strict-baseline").returncode, 0)


    def test_nested_generic_and_receiver_declarations_are_not_packages(self):
        # sol 第 3 轮反例 5: ``fun <T : Comparable<T>> foldDeep`` is a function of core.ical. A top-level scan
        # that cannot read the nested ``<...>`` misses the declaration, and ``core.ical.foldDeep`` then
        # passes for an (unregistered) package instead of being attributed to core.ical.
        root = guard.ROOT_PACKAGE
        self.repo.set_baseline(layer_order=["core.ical", "core.series"])
        self.repo.core(
            "ical",
            "FoldDeep",
            "fun <T : Comparable<T>> foldDeep(items: List<T>): T = items.first()\n"
            "fun <T : Comparable<T>> @Mark List<T>.foldAnnotated(): T = first()\n"
            "fun <T> @[Mark Tag] List<T>.foldGrouped(): Int = size\n"
            "fun <T : Comparable<T>> List<List<T>>.foldAll(): T = first().first()\n"
            'fun String?.orBlank(): String = this ?: ""\n',
        )
        self.repo.core(
            "series",
            "Series",
            f"import {root}.core.ical.foldDeep\n"
            f"fun x(t: List<String>) = foldDeep(t) + {root}.core.ical.foldDeep(t) + {root}.core.ical.foldAnnotated(t) + {root}.core.ical.foldAll(t) + {root}.core.ical.orBlank()\n",
        )
        folded, series = (source for source in guard.scan_sources(self.repo.root) if source.path.endswith(("FoldDeep.kt", "Series.kt")))
        self.assertEqual(folded.symbols, {"foldDeep", "foldAnnotated", "foldGrouped", "foldAll", "orBlank"})
        self.assertEqual(
            [(ref.line, ref.package, ref.symbol, ref.kind) for ref in series.refs],
            [
                (2, f"{root}.core.ical", "foldDeep", "import"),
                (3, f"{root}.core.ical", "foldDeep", "qualified"),
                (3, f"{root}.core.ical", "foldAnnotated", "qualified"),
                (3, f"{root}.core.ical", "foldAll", "qualified"),
                (3, f"{root}.core.ical", "orBlank", "qualified"),
            ],
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("包节点 2，跨包边 1（遗留 0，证据 5 处），环 0（基线 0）", result.stdout)
        self.assertNotIn("core.ical.foldDeep", result.stdout + result.stderr)


class RatchetTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="calw-arch-")
        self.addCleanup(self._tmp.cleanup)
        self.repo = SyntheticRepo(self._tmp.name)
        self.repo.set_baseline(layer_order=["core.model", "app.ui"])
        self.path = f"{APP}/ui/Editor.kt"
        self.guarded = f'''
            fun save() = viewModelScope.launch {{
                runCatching {{ persist() }}
                    .onSuccess {{ AppGraph.widgetRerender?.invoke() }}
                    .onFailure {{ e -> if (e is CancellationException) throw e }}
            }}
            fun load() {{
                try {{ read() }} catch (e: CancellationException) {{ throw e }} catch (_: Exception) {{ Log.w("x") }}
            }}
            '''

    def commit(self, **kwargs):
        self.repo.set_baseline(layer_order=["core.model", "app.ui"], **kwargs)

    def swallow_line(self):
        written = (self.repo.root / self.path).read_text(encoding="utf-8").splitlines()
        return next(number for number, text in enumerate(written, 1) if "catch (_: Exception)" in text)

    def test_baselined_sites_pass(self):
        self.repo.app("ui", "Editor", self.guarded)
        self.commit(
            app_graph={self.path: 1},
            ignored_catch={"app": {self.path: 1}},
            run_catching={"app": {self.path: 1}},
            guarded=1,
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("AppGraph 引用 1 处 / 1 文件；catch (_: Exception) core 0 处 / app 1 处；runCatching core 0 处 / app 1 处（其中 app 重抛 CancellationException 1 处）", result.stdout)

    def test_new_app_graph_file_or_count_fails(self):
        self.repo.app("ui", "Editor", self.guarded)
        self.commit(
            app_graph={self.path: 1},
            ignored_catch={"app": {self.path: 1}},
            run_catching={"app": {self.path: 1}},
            guarded=1,
        )
        self.repo.app("ui", "Other", "fun x() = AppGraph.events.load()\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn(f"AppGraph 引用: 新增文件 {APP}/ui/Other.kt（1 处）", result.stderr)

        self.repo.app("ui", "Editor", self.guarded.replace("fun load()", "fun y() = AppGraph::prepareSync\nfun load()"))
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn(f"AppGraph 引用: {self.path} 有 2 处，超过基线 1", result.stderr)

    def test_app_graph_only_direct_member_accesses_are_counted(self):
        self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])
        root = guard.ROOT_PACKAGE
        # The canonical form, counted once per access whatever the spelling of the access itself.
        for description, text, expected in (
            ("member access", "fun x() = AppGraph.events.load()\n", 1),
            ("backtick member", "fun x() = AppGraph.`series`\n", 1),
            ("backtick-quoted locator with spaces", "fun x() = `AppGraph` . events\n", 1),
            ("safe call on the locator", "fun x() = AppGraph?.events\n", 1),
            ("callable reference", "fun x() = AppGraph::prepareSync\n", 1),
            ("fully qualified access", f"fun x() = {root}.di.AppGraph.events.load()\n", 1),
            ("access across a line break", "fun x() = AppGraph\n    .events\n", 1),
            ("several accesses on one line", "fun x() = AppGraph.series + AppGraph.snoozes + AppGraph.fired::markFired\n", 3),
            ("template expression", 'fun x() = "${AppGraph.events.load()}"\n', 1),
            ("plain import is not a use", f"import {root}.di.AppGraph\nfun x() = AppGraph.events\n", 1),
        ):
            with self.subTest(text=description):
                self.repo.app("ui", "Editor", text)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"AppGraph 引用: 新增文件 {self.path}（{expected} 处）", result.stderr)
                self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"], app_graph={self.path: expected})
                result = self.repo.run()
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])

    def test_app_graph_aliases_bindings_and_escapes_are_rejected_whatever_the_baseline(self):
        # Fail-closed: a name that merely looks like a handle (``g``, ``Locator``, ``graph()``) is not
        # traced. Every way of *writing* the locator into one is a violation at the place it is written,
        # and no baseline entry can allow it.
        root = guard.ROOT_PACKAGE
        for description, text, message in (
            ("import alias", f"import {root}.di.AppGraph as Locator\nfun x() = Locator.events.load()\n", "AppGraph 禁止导入别名"),
            ("member import", f"import {root}.di.AppGraph.events\nfun x() = events.load()\n", "AppGraph 禁止成员导入"),
            ("aliased member import", f"import {root}.di.AppGraph.events as graphEvents\nfun x() = graphEvents.load()\n", "AppGraph 禁止成员导入"),
            ("member function import", f"import {root}.di.AppGraph.events.load\nfun x() = load()\n", "AppGraph 禁止成员导入"),
            ("wildcard member import", f"import {root}.di.AppGraph.events.*\nfun x() = load()\n", "AppGraph 禁止成员导入"),
            ("binding", "fun x() { val g = AppGraph; g.events.load() }\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("typed binding", "fun x() { val g: AppGraph = AppGraph; g.events.load() }\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("nullable parameter", "fun x(g: AppGraph?) = g?.series\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("parameter", "fun x(g: AppGraph) = g.events.load()\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("return type", "fun graph(): AppGraph = AppGraph\nfun y() = graph().events\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("type alias", "typealias G = AppGraph\nfun y() = G.events\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("with", "fun x() = with(AppGraph) { events }\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("argument", "fun x() = listOf<AppGraph>(AppGraph)\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("non-null assert", "fun x() = AppGraph!!.events\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("class reference", "fun x() = AppGraph::class\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("backtick-quoted bare value", "fun x() = `AppGraph`\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("qualified bare value", f"fun x() = {root}.di.AppGraph\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
            ("let", "fun x() = AppGraph.let { g -> g.events }\n", "AppGraph 禁止作用域逃逸函数 .let"),
            ("run", "fun x() = AppGraph.run { events }\n", "AppGraph 禁止作用域逃逸函数 .run"),
            ("apply", "fun x() = AppGraph.apply { }\n", "AppGraph 禁止作用域逃逸函数 .apply"),
            ("also", "fun x() = AppGraph.also { }\n", "AppGraph 禁止作用域逃逸函数 .also"),
            ("takeIf", "fun x() = AppGraph.takeIf { true }\n", "AppGraph 禁止作用域逃逸函数 .takeIf"),
            ("takeUnless", "fun x() = AppGraph.takeUnless { false }\n", "AppGraph 禁止作用域逃逸函数 .takeUnless"),
            ("backtick escape", "fun x() = AppGraph.`let` { it.events }\n", "AppGraph 禁止作用域逃逸函数 .let"),
            # sol 第 4 轮反例 2: ``T.runCatching { this: T }`` / ``T.use { this: T }`` expose the receiver like ``run``.
            ("runCatching", "fun x() = AppGraph.runCatching { events }\n", "AppGraph 禁止作用域逃逸函数 .runCatching"),
            ("use", "fun x() = AppGraph.use { events }\n", "AppGraph 禁止作用域逃逸函数 .use"),
            ("backtick runCatching", "fun x() = AppGraph.`runCatching` { it.events }\n", "AppGraph 禁止作用域逃逸函数 .runCatching"),
            ("runCatching over a safe call", "fun x() = AppGraph?.runCatching { this.events }\n", "AppGraph 禁止作用域逃逸函数 .runCatching"),
            # sol 第 4 轮反例 1: a template that interpolates the whole object is ``toString()`` on the locator.
            # The quotes are blank, so ``"$AppGraph".length`` used to read as the member access ``AppGraph.length``.
            ("template whole object then a member of the String", 'fun x() = "$AppGraph".length\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("braced template whole object", 'fun x() = "${AppGraph}".length\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("braced template whole object inside a larger template", 'fun x() = "graph: ${AppGraph}!"\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("raw template whole object then a member of the String", 'fun x() = """$AppGraph""".length\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("template member text is literal, not an access", 'fun x() = "$AppGraph.events"\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("template whole object next to a char literal", "fun x() = \"$AppGraph\" + 'a'\n", "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("raw template whole object with a trailing quote in the content", 'fun x() = """$AppGraph"""" + c\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("backtick short template interpolation", 'fun x() = "$`AppGraph`".length\n', "AppGraph 禁止字符串模板整体插值（$AppGraph / ${AppGraph} 即 toString() 逃逸）"),
            ("aliased scope escape import", "import kotlin.run as capture\nfun x() = AppGraph.capture { requestSyncIfConfigured() }\n", "AppGraph 禁止作用域逃逸函数 .capture"),
            ("unicode aliased scope escape after wildcard import", "import kotlin.collections.*\nimport kotlin.let as 作用域\nfun x() = AppGraph.`作用域` { it }\n", "AppGraph 禁止作用域逃逸函数 .作用域"),
            ("escape over a safe call", "fun x() = AppGraph?.let { it.events }\n", "AppGraph 禁止作用域逃逸函数 .let"),
            ("declaration outside AppGraph.kt", "object AppGraph\n", "AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）"),
        ):
            with self.subTest(text=description):
                self.repo.app("ui", "Editor", text)
                self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"], app_graph={self.path: 5})
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"{message}: {self.path}:", result.stderr)
                self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])
        # Multi-dollar string literal where single $ is literal must NOT trigger AppGraph escape.
        self.repo.app("ui", "Editor", 'fun x() = $$"$AppGraph"\n')
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("AppGraph 引用 0 处 / 0 文件", result.stdout)

        # Backtick identifiers containing quotes (``"` ``) must not open string literals and hide AppGraph.
        self.repo.app("di", "AppGraph", 'object AppGraph\nprivate fun `"`() = AppGraph\nprivate fun `"tail`() = Unit\n')
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("AppGraph 仅允许直接成员访问", result.stderr)

        # Soft keywords ``catch`` / ``import`` (even after ``else``), infix ``1 reified Cancel``,
        # ``if (true) {}\ncatch()``, ``fun f() =\nimport``, and backtick identifiers with ``AppGraph`` are legal Kotlin.
        self.repo.app("di", "AppGraph", "object AppGraph\n")
        self.repo.app(
            "ui",
            "Editor",
            "import java.util.concurrent.CancellationException as Cancel\n"
            "val import = 1\n"
            "val Cancel = 1\n"
            "val reified = 0\n"
            "infix fun Int.reified(x: Int) = x\n"
            "infix fun Int.Cancel(x: Int) = x\n"
            "infix fun Int.plusValue(x: Int) = x\n"
            "infix fun Int.import(x: Int) = x\n"
            "fun f(c: Boolean) = if (c) 1 else\n    import plusValue 2\n"
            "fun h(c: Boolean) = if (c)\n    import plusValue 2\nelse 0\n"
            "fun g() =\n    import\n"
            "fun parenInfix(a: Int, b: Int) = (\n    a\n    import b\n    as String\n)\n"
            "fun catch() = Unit\n"
            "fun import() = Unit\n"
            "fun caller() {\n    if (true) {}\n    catch()\n    1 reified Cancel\n    val cmp = 0 < reified Cancel 2\n    val type = String::class\n    Cancel()\n}\n"
            "fun Cancel() = Unit\n"
            "fun `uses AppGraph here`() = Unit\n"
            "fun ok() = runCatching { 1 }.onFailure { err -> if (err is Cancel) throw err }\n",
        )
        self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"], run_catching={"app": {self.path: 1}}, guarded=1)
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("AppGraph 引用 0 处 / 0 文件", result.stdout)
        self.assertIn("catch (_: Exception) core 0 处 / app 0 处", result.stdout)
        self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])

    def test_locator_escape_through_a_variable_is_rejected_not_traced(self):
        # sol 第 3 轮反例 4: ``val repository = g?.series; repository?.toString()`` — a variable that merely
        # looks like a handle is not one lexically. Nothing is counted for it ...
        self.repo.set_baseline(layer_order=["core.model", "app.ui"])
        self.repo.app("ui", "Editor", "fun x(g: Repo?) { val repository = g?.series; repository?.toString(); g!!.series }\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("AppGraph 引用 0 处 / 0 文件", result.stdout)
        # ... because the only way to get such a variable out of the locator is an escape, which is
        # rejected where it is written instead of being followed.
        for description, text in (
            ("nullable locator parameter", "fun x(g: AppGraph?) { val repository = g?.series; repository?.toString() }\n"),
            ("non-null assert on the locator", "fun x(g: AppGraph?) = g!!.series\n"),
            ("locator bound to a variable", "fun x() { val g = AppGraph; val repository = g?.series; repository?.toString() }\n"),
        ):
            with self.subTest(text=description):
                self.repo.app("ui", "Editor", text)
                self.repo.set_baseline(layer_order=["core.model", "app.ui"], app_graph={self.path: 9})
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）: {self.path}:2（", result.stderr)
                self.repo.set_baseline(layer_order=["core.model", "app.ui"])

    def test_app_graph_declaration_is_the_only_exempt_occurrence(self):
        self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])
        # The declaration in AppGraph.kt (annotated, hence not at the start of the line) is not a use ...
        self.repo.app("di", "AppGraph", '@SuppressLint("StaticFieldLeak")\nobject AppGraph { val events = 1 }\nfun y() = 2\n')
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("AppGraph 引用 0 处 / 0 文件", result.stdout)
        # ... but inside that file every other occurrence is a use like any other.
        declaration = f"{APP}/di/AppGraph.kt"
        self.repo.app("di", "AppGraph", "object AppGraph { val events = 1; fun reset() { AppGraph.events } }\nfun y() = AppGraph\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"AppGraph 引用: 新增文件 {declaration}（1 处）", result.stderr)
        self.assertIn(f"AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）: {declaration}:3（AppGraph）", result.stderr)

    def test_new_swallows_fail_in_app_and_core(self):
        self.repo.app("ui", "Swallow", "fun x() { try { y() } catch (_: Exception) { } }\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("catch (_: Exception) app: 新增文件", result.stderr)
        self.assertIn("缺少前置的 CancellationException 重抛: app/src/main/kotlin/cn/vectory/calwidget/ui/Swallow.kt:2", result.stderr)
        self.repo.app("ui", "Swallow", "fun x() = runCatching { y() }.getOrNull()\n")
        result = self.repo.run()
        self.assertIn("runCatching app: 新增文件", result.stderr)
        (self.repo.root / f"{APP}/ui/Swallow.kt").unlink()
        self.repo.core("model", "Swallow", "fun x() { try { y() } catch (_: Throwable) { } }\n")
        result = self.repo.run()
        self.assertIn("catch (_: Exception) core: 新增文件", result.stderr)
        self.assertEqual(result.returncode, 1)

    def test_catch_heads_are_read_with_balanced_parentheses_and_unparsable_ones_fail_closed(self):
        # A swallow whose head breaks over lines is still the ratcheted pattern: counted, and unguarded.
        self.repo.app("ui", "Swallow", "fun x() { try { y() } catch (\n    _: Exception\n) { } }\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("catch (_: Exception) app: 新增文件", result.stderr)
        self.assertIn(f"缺少前置的 CancellationException 重抛: {APP}/ui/Swallow.kt:2", result.stderr)
        # A catch head that is not exactly ``name: Type`` is reported, never looked past.
        self.repo.app("ui", "Swallow", "fun x() { try { y() } catch (e) { } }\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"catch 子句头部无法解析（fail-closed）: {APP}/ui/Swallow.kt:2（无法解析 catch 参数「e」）", result.stderr)
        (self.repo.root / f"{APP}/ui/Swallow.kt").unlink()

    def test_catch_clauses_are_parsed_with_balanced_brackets(self):
        code = guard.strip_kotlin(
            textwrap.dedent(
                '''
                fun x() {
                    try { a() }
                    catch (
                        `failure`: kotlin.`Throwable`,
                    ) { Log.w(`failure`) }
                    catch (@Suppress("a(b)") e: IOException) { }
                    catch (e) { }
                    catch (broken
                }
                '''
            )
        )
        clauses = guard.catch_clauses(code)
        self.assertEqual([(c.name, c.type, c.body.strip(), c.error == "") for c in clauses], [
            ("failure", "kotlin.Throwable", "Log.w(`failure`)", True),
            ("e", "IOException", "", True),
            ("", "", "", False),
            ("", "", "", False),
        ])
        self.assertEqual([c.line for c in clauses], [4, 7, 8, 9])
        self.assertEqual(clauses[2].error, "无法解析 catch 参数「e」")
        self.assertEqual(clauses[3].error, "缺少成对的 (…) 参数表")
        # The sibling walk ends at the ``try`` block once every head in between was parsed, and reports the
        # clauses the way the catch list is matched: in source order ...
        siblings, error = guard.preceding_catch_clauses(code, clauses[2].start)
        self.assertEqual([(c.name, c.type) for c in siblings], [("failure", "kotlin.Throwable"), ("e", "IOException")])
        self.assertEqual(error, "")
        # ... and never steps over an unparsable head: the walk stops there and says so.
        siblings, error = guard.preceding_catch_clauses(code, clauses[3].start)
        self.assertEqual(siblings, [])
        self.assertIn("无法解析的 catch 子句头部（无法解析 catch 参数「e」）", error)
        self.assertEqual(guard.preceding_catch_clauses("catch (e: CE) { } catch (_: Exception) { }", 0), ([], "catch 子句之前不是同级代码块"))

    def test_cancellation_guard_cannot_be_dropped(self):
        # The try/catch clause: the rethrowing CancellationException clause must sit right before the swallow.
        self.commit(app_graph={self.path: 1}, run_catching={"app": {self.path: 1}}, ignored_catch={"app": {self.path: 1}})
        self.repo.app("ui", "Editor", self.guarded.replace("try { read() } catch (e: CancellationException) { throw e } catch (_: Exception)", "try { read() } catch (_: Exception)"))
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        line = self.swallow_line()
        self.assertEqual(line, 8)
        self.assertIn(f"缺少前置的 CancellationException 重抛: {self.path}:{line}", result.stderr)
        self.repo.app("ui", "Editor", self.guarded.replace("catch (e: CancellationException) { throw e }", "catch (e: CancellationException) { }"))
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("缺少前置的 CancellationException 重抛", result.stderr)

        # The runCatching clause: without a baseline minimum the guard is not required ...
        self.repo.app("ui", "Editor", self.guarded.replace("if (e is CancellationException) throw e", 'Log.w("failed")'))
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("其中 app 重抛 CancellationException 0 处", result.stdout)
        # ... but it can never drop below the recorded number.
        self.commit(app_graph={self.path: 1}, run_catching={"app": {self.path: 1}}, ignored_catch={"app": {self.path: 1}}, guarded=1)
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("app 中重抛 CancellationException 的 runCatching 只有 0 处，低于基线 1", result.stderr)

        # Backticked brace identifier inside try (call or short template ``$`{` ``) must NOT hide catch clauses.
        self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])
        for snippet in (
            "fun `{`() = Unit\nfun f() { try { `{`() } catch (_: Exception) { } }\n",
            'fun f() { val `{` = 1; try { error("$`{`") } catch (_: Exception) { } }\n',
        ):
            with self.subTest(snippet=snippet):
                self.repo.app("ui", "Editor", snippet)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"catch (_: Exception) app: 新增文件 {self.path}（1 处）", result.stderr)

    def test_qualified_exception_types_and_runcatching_aliases_are_counted(self):
        for caught in ("kotlin.Exception", "java.lang.Exception", "Throwable", "kotlin.Throwable", "java.lang.Throwable", "Boom"):
            with self.subTest(caught=caught):
                self.repo.app("ui", "Swallow", f"import java.lang.Exception as Boom\nfun x() {{ try {{ y() }} catch (_: {caught}) {{ }} }}\n")
                result = self.repo.run()
                self.assertEqual(result.returncode, 1)
                self.assertIn("catch (_: Exception) app: 新增文件", result.stderr)
                self.assertIn(f"缺少前置的 CancellationException 重抛: {APP}/ui/Swallow.kt:3", result.stderr)

        # Narrow catches and named parameters are not the swallowed-exception pattern.
        self.repo.app("ui", "Swallow", "fun x() { try { y() } catch (_: IOException) { } catch (e: Exception) { throw e } }\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("catch (_: Exception) core 0 处 / app 0 处", result.stdout)

        # ``import kotlin.runCatching as ignoreFailure`` is still a runCatching site.
        self.repo.app("ui", "Swallow", "import kotlin.runCatching as ignoreFailure\nfun x() = ignoreFailure { y() }.getOrNull()\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn(f"runCatching app: 新增文件 {APP}/ui/Swallow.kt（1 处）", result.stderr)

    def test_cancellation_guard_must_rethrow_directly_within_the_same_try(self):
        self.commit(app_graph={self.path: 1}, run_catching={"app": {self.path: 1}}, ignored_catch={"app": {self.path: 1}}, guarded=1)
        guard_clause = "catch (e: CancellationException) { throw e }"
        # Strict canonical form: the clause's block must be nothing but ``throw <parameter>``. The
        # control-flow forms the guard used to guess at (``if`` / ``when`` checks, logging first) are no
        # longer interpreted: they are refused, like every other non-canonical spelling.
        for description, broken in (
            ("negated check", "catch (e: CancellationException) { if (e !is CancellationException) throw e }"),
            ("negated check in parentheses", "catch (e: CancellationException) { if (!(e is CancellationException)) throw e }"),
            ("unrelated condition", "catch (e: CancellationException) { if (other) throw e }"),
            ("else branch only", "catch (e: CancellationException) { if (e is CancellationException) Log.w(e) else throw e }"),
            ("nested lambda", "catch (e: CancellationException) { listOf { throw e } }"),
            ("nested conditional", "catch (e: CancellationException) { if (e is CancellationException) { if (other) throw e } }"),
            ("different when subject", "catch (e: CancellationException) { when (other) { is CancellationException -> throw e } }"),
            ("renamed parameter", "catch (e: CancellationException) { throw other }"),
            ("positive if check", "catch (e: CancellationException) { if (e is CancellationException) throw e }"),
            ("when branch", "catch (e: CancellationException) { when (e) { is CancellationException -> throw e } }"),
            ("log then rethrow", 'catch (e: CancellationException) { if (BuildConfig.DEBUG) Log.w(e)\n throw e }'),
            ("braced positive check with logging", "catch (e: CancellationException) { if (e is CancellationException) { Log.w(e); throw e } }"),
            ("throw with a suffix", "catch (e: CancellationException) { throw e.message }"),
            # sol 第 4 轮反例 3: ``throwe`` is an identifier — the blanks were stripped and the residue compared
            # with ``throw<name>``, so ``throwe`` passed for the rethrow of ``e``.
            ("identifier throwe", "catch (e: CancellationException) { throwe }"),
            ("identifier glued to the keyword with a suffix", "catch (e: CancellationException) { throwe.message }"),
            ("throw of another backtick-quoted name", "catch (e: CancellationException) { throw `other` }"),
            ("hard keyword bare throw never matches backtick parameter", "catch (`this`: CancellationException) { throw this }"),
            ("spaces inside backtick type never merge into CancellationException", "catch (e: `Cancel lationException`) { throw e }"),
            ("suffix on the next line", "catch (e: CancellationException) { throw e\n.cause!! }"),
            ("supertype rethrowing first", "catch (e: IllegalStateException) { throw e } catch (e: CancellationException) { throw e }"),
            ("unparsable sibling head", "catch (e: CancellationException) { throw e } catch (broken) { }"),
        ):
            with self.subTest(broken=description):
                self.repo.app("ui", "Editor", self.guarded.replace(guard_clause, broken))
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"缺少前置的 CancellationException 重抛: {self.path}:{self.swallow_line()}", result.stderr)

        # What does count: the canonical rethrow clause, however the parameter and the type are spelled. A
        # qualified type counts only by the full name of the real class (sol 第 4 轮反例 5): the old rule took
        # any ``….CancellationException`` by its last segment, so the non-existent
        # ``kotlinx.coroutines.cancellation.CancellationException`` used to pass here as well.
        for description, valid, extra in (
            ("qualified type, named parameter, clause in between", "catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled } catch (e: IOException) { }", ""),
            ("qualified JVM type", "catch (e: java.util.concurrent.CancellationException) { throw e }", ""),
            ("backtick parameter", "catch (`failure`: CancellationException) { throw `failure` }", ""),
            ("backtick parameter glued to the keyword", "catch (`failure`: CancellationException) { throw`failure` }", ""),
            ("multi-line head and block", "catch (\n    e: CancellationException\n) {\n    throw e\n}", ""),
            ("trailing comma and semicolon", "catch (e: CancellationException,) { throw e; }", ""),
            ("aliased cancellation type", "catch (e: CE) { throw e }", "import kotlin.coroutines.cancellation.CancellationException as CE\n"),
        ):
            with self.subTest(valid=description):
                self.repo.app("ui", "Editor", extra + self.guarded.replace(guard_clause, valid))
                result = self.repo.run()
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("catch (_: Exception) core 0 处 / app 1 处", result.stdout)

        # A rethrow in a later, independent try (or runCatching chain) never guards the earlier swallow.
        cross_try = f'''
            fun load() {{
                try {{ read() }} catch (_: Exception) {{ Log.w("x") }}
                try {{ other() }} catch (e: CancellationException) {{ throw e }}
                try {{ more() }} catch (e: Exception) {{ if (e is CancellationException) throw e }}
            }}
            fun x() = runCatching {{ last() }}.onFailure {{ e -> if (e is CancellationException) throw e }}
            '''
        self.repo.app("ui", "Editor", cross_try)
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(result.stderr.count("缺少前置的 CancellationException 重抛"), 1, result.stderr)
        self.assertIn(f"缺少前置的 CancellationException 重抛: {self.path}:3", result.stderr)

    def test_runcatching_guard_lives_in_the_failure_handler_of_the_same_chain(self):
        code = textwrap.dedent(
            """
            val a = runCatching { x }.onFailure { e -> if (e is CancellationException) throw e }
            val b = runCatching { x }.onFailure { e -> if (e !is CancellationException) throw e }
            val c = runCatching { x }.onFailure { Log.w("x") }
            try { y } catch (e: CancellationException) { throw e }
            val d = runCatching { x }.onSuccess { if (it is CancellationException) throw it }
            val e = runCatching { x }.onFailure { e -> if (e is CancellationException) log(e) else throw e }
            val f = runCatching { x }.recover { throw it }.getOrElse { throw it }
            val g = runCatching { x }.onFailure { e -> if (e is CancellationException) { log(e); throw e } }
            val h = runCatching { x }.onFailure { e -> if (e is CancellationException) log(e) }
            val i = runCatching { x }.onFailure { (e: Throwable) -> if (e is CancellationException) throw e }
            """
        )
        # One verdict per site: a rethrow in a try/catch of its own (statement ``c``) or in a lambda that
        # never sees the failure (``d``) is no guard, ``recover`` / ``getOrElse`` are not passthrough links,
        # and only the canonical first statement of the chain's own ``onFailure`` is.
        self.assertEqual(
            guard.run_catching_guards(code),
            [True, False, False, False, False, False, False, False, True],
        )

        # The aliased import is a runCatching site whose guard counts towards the baseline minimum ...
        self.repo.app(
            "ui",
            "Editor",
            "import kotlin.runCatching as ignoreFailure\nfun x() = ignoreFailure { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
        )
        self.commit(run_catching={"app": {self.path: 1}}, guarded=1)
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("runCatching core 0 处 / app 1 处（其中 app 重抛 CancellationException 1 处）", result.stdout)
        # ... and dropping the guard is still a regression.
        self.repo.app(
            "ui",
            "Editor",
            'import kotlin.runCatching as ignoreFailure\nfun x() = ignoreFailure { persist() }.onFailure { Log.w("x") }\n',
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 1)
        self.assertIn("app 中重抛 CancellationException 的 runCatching 只有 0 处，低于基线 1", result.stderr)

        # Backticked brace identifier inside try (call or short template ``$`{` ``) must NOT hide catch clauses.
        self.repo.set_baseline(layer_order=["core.model", "app.di", "app.ui"])
        for snippet in (
            "fun `{`() = Unit\nfun f() { try { `{`() } catch (_: Exception) { } }\n",
            'fun f() { val `{` = 1; try { error("$`{`") } catch (_: Exception) { } }\n',
        ):
            with self.subTest(snippet=snippet):
                self.repo.app("ui", "Editor", snippet)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"catch (_: Exception) app: 新增文件 {self.path}（1 处）", result.stderr)
        self.commit(run_catching={"app": {self.path: 1}}, guarded=1)

        # Backtick-quoted alias whose name ends in punctuation (``save!``) must still be counted.
        self.repo.app(
            "ui",
            "Editor",
            "import kotlin.runCatching as `save!`\nfun x() = `save!` { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
        )
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("runCatching core 0 处 / app 1 处（其中 app 重抛 CancellationException 1 处）", result.stdout)

        # Backtick-quoted runCatching and plain alias called in backticks must still count.
        for snippet in (
            "fun x() = `runCatching` { persist() }.getOrThrow()\n",
            "import kotlin.runCatching as save\nfun x() = `save` { persist() }.getOrThrow()\n",
            "fun x() = runCatching { persist() }.onFailure { e -> throw e;\n!e.message.isNullOrEmpty() }\n",
        ):
            with self.subTest(snippet=snippet):
                self.repo.app("ui", "Editor", snippet)
                result = self.repo.run()
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("runCatching core 0 处 / app 1 处（其中 app 重抛 CancellationException 1 处）", result.stdout)

        # Nested class / reified type parameter shadowing an imported alias (e.g. ``Cancel``) also invalidates the guard.
        for shadowed_name, code in (
            (
                "CancellationException",
                "class Host {\n"
                "    private class CancellationException : IllegalArgumentException()\n"
                "    fun x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n"
                "}\n",
            ),
            (
                "Cancel",
                "import java.util.concurrent.CancellationException as Cancel\n"
                "class Host {\n"
                "    private class Cancel : Exception()\n"
                "    fun x() = runCatching { persist() }.onFailure { e -> if (e is Cancel) throw e }\n"
                "}\n",
            ),
            (
                "Cancel",
                "import java.util.concurrent.CancellationException as Cancel\n"
                "inline fun <reified Cancel : Throwable> x() = runCatching { persist() }.onFailure { e -> if (e is Cancel) throw e }\n",
            ),
            (
                "CancellationException",
                "annotation class Mark\n"
                "inline fun <reified @Mark CancellationException : Throwable> x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
            ),
            (
                "CancellationException",
                "annotation class Mark_\n"
                "inline fun <@Mark_ reified CancellationException : Throwable> x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
            ),
            (
                "CancellationException",
                'annotation class `Mark_`(val v: String)\n'
                'inline fun <@`Mark_`("x") reified CancellationException : Throwable> x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n',
            ),
            (
                "Cancel",
                "import java.util.concurrent.CancellationException as Cancel\n"
                "inline fun <reified`Cancel` : Throwable> x() = runCatching { persist() }.onFailure { e -> if (e is Cancel) throw e }\n",
            ),
            (
                "Cancel",
                "annotation class Markers { annotation class Mark }\n"
                "import java.util.concurrent.CancellationException as Cancel\n"
                "inline fun <@Markers . Mark reified Cancel : Throwable> x() = runCatching { persist() }.onFailure { e -> if (e is Cancel) throw e }\n",
            ),
        ):
            with self.subTest(shadowed=shadowed_name):
                self.repo.app("ui", "Editor", code)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"{shadowed_name} 名称被本文件的声明遮蔽", result.stderr)
                self.assertIn("其中 app 重抛 CancellationException 0 处", result.stdout)

        # Multi-line ``as`` alias split across a newline (including ``as`name` ``) and backtick-glued ``import`pkg` `` must fail closed.
        for bad_import in (
            "import java.io.IOException\nas CancellationException\nfun x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
            "import kotlin.runCatching\nas discard\nfun x() = discard { persist() }.getOrNull()\n",
            "import kotlin.runCatching\nas`discard` \nfun x() = discard { persist() }.getOrNull()\n",
            "import`java`.io.IOException as CancellationException; private val archProbe = Unit\nfun x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
            "import /*\n*/ java.io.IOException as CancellationException\nfun x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n",
        ):
            with self.subTest(bad_import=bad_import):
                self.repo.app("ui", "Editor", bad_import)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("import 语句不是「import 路径 [as 别名]」规范形式", result.stderr)

        self.repo.app("ui", "Editor", "import`java`.io.IOException as CancellationException\nfun x() = runCatching { persist() }.onFailure { e -> if (e is CancellationException) throw e }\n")
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("CancellationException 名称被 import 绑定到非取消类型", result.stderr)

        # Expression-labeled ``skip@runCatching`` / Unicode ``跳过@runCatching`` / backtick `` `return`@runCatching ``,
        # Unicode bare alias ``丢弃``, and form-feed (\x0c) import aliases are all counted cleanly.
        for snippet, expected_sites in (
            ('fun x() = skip@runCatching { error("x") }.getOrNull()\n', 1),
            ('fun x() = 跳过@runCatching { error("x") }.getOrNull()\n', 1),
            ('fun x() = `return`@runCatching { error("x") }.getOrNull()\n', 1),
            ('import kotlin.runCatching as `丢弃`\nfun x() = 丢弃 { error("x") }.getOrNull()\n', 1),
            ('\x0cimport kotlin.runCatching as discard\nfun x() { discard { 1 }.getOrNull(); discard { 2 }.getOrNull() }\n', 2),
        ):
            with self.subTest(snippet=snippet):
                self.repo.app("ui", "Editor", snippet)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"runCatching core 0 处 / app {expected_sites} 处（其中 app 重抛 CancellationException 0 处）", result.stdout)

    def test_chain_must_be_linked_with_dots_and_end_in_a_guard(self):
        code = textwrap.dedent(
            '''
            val a = runCatching { x }
                ?.onFailure { e -> if (e is CancellationException) throw e }
            val b = runCatching { y }.getOrNull()
            val c = runCatching { z }
            if (c.isFailure) throw CancellationException()
            val d = runCatching { w }.onSuccess({ log(it) }).onFailure({ e -> if (e is CancellationException) throw e })
            val e = runCatching { v }.onSuccess { log(it) }.onSuccess { log(it) }.getOrThrow()
            val f = runCatching { u }.onSuccess { log(it) }.throwOnFailure()
            val g = runCatching { t }.onFailure { e -> if (e is CancellationException) throw e }
                .let { it.getOrNull(0) }
            '''
        )
        # ``?.`` does not link the chain (the canonical form is a plain ``.``), an unwrapping member ends
        # it, a throw after the chain belongs to another statement, and the chain's first ``onFailure``
        # decides — what follows a guarding one cannot catch what it throws.
        self.assertEqual(guard.run_catching_guards(code), [False, False, False, True, True, True, True])

    def test_nested_chains_are_judged_on_their_own(self):
        code = textwrap.dedent(
            '''
            val a = runCatching { x }; val b = runCatching { y }.onFailure { e -> if (e is CancellationException) throw e }
            val c = runCatching { z }.onFailure { runCatching { w }.onFailure { e -> if (e is CancellationException) throw e } }
            val d = runCatching { v }
              ?.map { it }
              .onFailure({ e -> if (e is CancellationException) throw e })
            '''
        )
        # The chain after ``;`` is its own site, the inner chain of ``c`` is judged on its own (the outer
        # chain's ``onFailure`` holds no guard: the nested chain is merely its first statement), and
        # ``?.map`` breaks ``d``.
        self.assertEqual(guard.run_catching_guards(code), [False, True, False, True, False])

    def test_on_failure_guard_accepts_only_the_canonical_first_statement(self):
        for description, text, expected in (
            ("implicit it", "{ throw it }", True),
            ("named parameter", "{ e -> throw e }", True),
            ("brace inside backtick parameter never collides with underscore", "{ `e{` -> throw e_ }", False),
            ("punctuation inside backtick parameter never matches unbackticked throw", "{ `e!!` -> throw e!! }", False),
            ("punctuation inside backtick parameter never matches unbackticked check", "{ `e!!` -> if (e!! is CancellationException) throw `e!!` }", False),
            ("hard keyword backtick parameter never matches bare keyword check", "{ `this` -> if (this is CancellationException) throw `this` }", False),
            ("hard keyword backtick parameter never matches bare keyword throw", "{ `this` -> throw this }", False),
            ("hard keyword backtick parameter guarded with backticks passes", "{ `this` -> if (`this` is CancellationException) throw `this` }", True),
            ("parenthesised parameter", "{ (e) -> throw e }", True),
            ("typed parameter", "{ (e: Throwable) -> throw e }", True),
            ("backtick parameter", "{ `failure` -> throw `failure` }", True),
            ("trailing semicolon", "{ e -> throw e; }", True),
            ("positive check", "{ e -> if (e is CancellationException) throw e }", True),
            ("braced positive check", "{ e -> if (e is CancellationException) { throw e } }", True),
            ("qualified cancellation type", "{ e -> if (e is kotlinx.coroutines.CancellationException) throw e }", True),
            ("statements after the guard", "{ e -> if (e is CancellationException) throw e\nLog.w(e) }", True),
            ("log before the guard", "{ e -> Log.w(e)\nif (e is CancellationException) throw e }", False),
            ("return before the rethrow", "{ e -> if (e is CancellationException) return@onFailure\nthrow e }", False),
            ("return@label inside the check", "{ e -> if (e is CancellationException) return@onFailure }", False),
            ("bare return", "{ e -> if (e is CancellationException) return }", False),
            ("throw with a suffix", "{ e -> throw e.message }", False),
            ("throw e!!", "{ e -> throw e!! }", False),
            ("throw inside a run", "{ e -> throw run { e } }", False),
            ("braced check with logging", "{ e -> if (e is CancellationException) { Log.w(e); throw e } }", False),
            ("braced check, rethrow then more", "{ e -> if (e is CancellationException) { throw e; Log.w(e) } }", False),
            ("else branch", "{ e -> if (e is CancellationException) throw e else Log.w(e) }", False),
            ("else on next line", "{ e -> if (e is CancellationException) throw e\nelse Log.w(e) }", False),
            ("throw with suffix on next line", "{ e -> throw e\n.cause!! }", False),
            ("else-if", "{ e -> if (e is CancellationException) throw e else if (other) throw Other() }", False),
            ("when instead of if", "{ e -> when (e) { is CancellationException -> throw e } }", False),
            ("typed parameter without parentheses", "{ e: Throwable -> throw e }", False),
            ("destructured parameter", "{ (a, b) -> throw a }", False),
            ("annotated parameter", '{ @Suppress("x") e -> throw e }', False),
            ("function type parameter", "{ (f: (Int) -> Unit) -> throw f }", False),
            ("another parameter thrown", "{ e -> throw other }", False),
            ("throw of the type", "{ e -> throw CancellationException() }", False),
        ):
            with self.subTest(text=description):
                # The text between the lambda's braces.
                self.assertEqual(guard.on_failure_rethrows(text[1:-1]), expected, text)

    def test_runcatching_guard_rejects_compound_conditions_and_reswallowing_chains(self):
        # Only the direct ``param is CancellationException`` check guards: a compound condition rethrows
        # the cancellation only when its other term holds too, a negation never does.
        guarded = "runCatching { x }"
        direct = f"{guarded}.onFailure {{ e -> if (e is CancellationException) throw e }}"
        for broken in (
            f"{guarded}.onFailure {{ e -> if (e is CancellationException && false) throw e }}",
            f"{guarded}.onFailure {{ e -> if (e is CancellationException || debug) throw e }}",
            f"{guarded}.onFailure {{ e -> if (!(e is CancellationException)) throw e }}",
            f"{guarded}.onFailure {{ e -> if (e is CancellationException && e !is Other) throw e }}",
            f"{guarded}.onFailure {{ e -> if (e is CancellationException == enabled) throw e }}",
            f"{guarded}.onFailure {{ e -> if ((e as Throwable) is CancellationException) throw e }}",
            f"{guarded}.onFailure {{ e -> if (e is CancellationException) throw other }}",
            # ``.recoverCatching`` captures the rethrow again: a link that swallows the value afterwards loses it.
            f"{guarded}.recoverCatching {{ throw it }}.getOrNull()",
            f"{guarded}.recoverCatching {{ e -> if (e is CancellationException) throw e }}.getOrDefault(0)",
            f"{guarded}.recoverCatching {{ throw it }}.onSuccess {{ log(it) }}",
            # Neither ``recover`` nor ``getOrElse`` is a passthrough link: the rethrow lives in a lambda
            # the chain is free to call or not to call, and the chain is not read that far.
            f"{guarded}.recover {{ throw it }}.getOrNull()",
            f"{guarded}.recoverCatching {{ throw it }}.getOrThrow()",
            f"{guarded}.recoverCatching {{ throw it }}.getOrElse {{ throw it }}",
            f"{guarded}.recoverCatching {{ throw it }}",
            f"{guarded}.recoverCatching {{ throw it }}.let {{ Result.success(Unit) }}.getOrThrow()",
        ):
            with self.subTest(broken=broken):
                self.assertEqual(guard.run_catching_guards(broken), [False], broken)
        # The two canonical guards: the guarding ``onFailure``, and the forced Result (``getOrThrow`` /
        # ``throwOnFailure``), each after any number of ``onSuccess`` steps.
        for valid in (
            direct,
            f"{guarded}.onFailure {{ throw it }}.getOrNull()",
            f"{guarded}.onFailure {{ throw it }}",
            f"{guarded}.getOrThrow()",
            f"{guarded}.throwOnFailure()",
            f"{guarded}.onSuccess {{ log(it) }}.getOrThrow()",
            f"{guarded}.onSuccess {{ log(it) }}.onSuccess {{ log(it) }}.onFailure {{ e -> throw e }}",
        ):
            with self.subTest(valid=valid):
                self.assertEqual(guard.run_catching_guards(valid), [True], valid)

        # Through the ratchet: a compound condition is no guard, so the minimum is undershot ...
        self.repo.app("ui", "Editor", f"fun x() = {guarded}.onFailure {{ e -> if (e is CancellationException && false) throw e }}\n")
        self.commit(run_catching={"app": {self.path: 1}}, guarded=1)
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("其中 app 重抛 CancellationException 0 处", result.stdout)
        self.assertIn("app 中重抛 CancellationException 的 runCatching 只有 0 处，低于基线 1", result.stderr)
        # ... a second chain after ``;`` on the same line, a nested chain and a re-swallowed rethrow are
        # each at most one guard, never the second one an inflated baseline would claim.
        for description, body, sites in (
            ("second chain after a semicolon", f"fun x() {{ val a = {guarded}; val b = {direct} }}", 2),
            ("nested chain", f"fun x() = {guarded}.onFailure {{ {direct} }}", 2),
            ("re-swallowed rethrow", f"fun x() = {guarded}.recoverCatching {{ throw it }}.getOrNull()", 1),
        ):
            with self.subTest(body=description):
                self.repo.app("ui", "Editor", body + "\n")
                self.commit(run_catching={"app": {self.path: sites}}, guarded=2)
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                expected = 0 if sites == 1 else 1
                self.assertIn(f"其中 app 重抛 CancellationException {expected} 处", result.stdout)
                self.assertIn(f"app 中重抛 CancellationException 的 runCatching 只有 {expected} 处，低于基线 2", result.stderr)
        # The direct guard on its own still meets the minimum.
        self.repo.app("ui", "Editor", f"fun x() = {direct}\n")
        self.commit(run_catching={"app": {self.path: 1}}, guarded=1)
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_non_canonical_guards_do_not_count_through_the_ratchet(self):
        # sol 第 3 轮反例 1、2: a chain that *looks* guarded is not one — the rethrow is not the lambda's
        # first statement, or it is captured again and the Result replaced through ``let``.
        self.commit(run_catching={"app": {self.path: 1}}, guarded=1)
        for description, chain in (
            ("return@onFailure before the rethrow", "runCatching { x }.onFailure { e -> if (e is CancellationException) return@onFailure\nthrow e }"),
            ("string literal first statement before the rethrow", 'runCatching { x }.onFailure { e -> "first statement"\nif (e is CancellationException) throw e }'),
            ("char literal first statement before the rethrow", "runCatching { x }.onFailure { e -> 'x'\nif (e is CancellationException) throw e }"),
            ("nullable decoy never matches backticked Decoy? alias", "import java.io.IOException as Decoy\nimport java.util.concurrent.CancellationException as `Decoy?`\nfun x() = runCatching { x }.onFailure { e -> if (e is Decoy?) throw e }"),
            ("rethrow recaptured, Result replaced through let", "runCatching { x }.recoverCatching { throw it }.let { Result.success(Unit) }.getOrThrow()"),
        ):
            with self.subTest(chain=description):
                if "\n" in chain and "import " in chain:
                    self.repo.app("ui", "Editor", chain + "\n")
                else:
                    self.repo.app("ui", "Editor", f"fun x() = {chain}\n")
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("其中 app 重抛 CancellationException 0 处", result.stdout)
                self.assertIn("app 中重抛 CancellationException 的 runCatching 只有 0 处，低于基线 1", result.stderr)

    def test_unparsable_sibling_head_is_never_skipped(self):
        # sol 第 3 轮反例 3: a sibling clause the old single-line regex could not read used to end the
        # walk early — the canonical rethrow behind it then passed for the guard. Every preceding head is
        # now taken with balanced parentheses, and one that cannot be parsed fails closed.
        self.commit(app_graph={self.path: 1}, run_catching={"app": {self.path: 1}}, ignored_catch={"app": {self.path: 1}}, guarded=1)
        for description, clauses in (
            ("backtick supertype swallowing before the rethrow", "catch (`failure`: IllegalStateException) { Log.w(`failure`) } catch (e: CancellationException) { throw e } catch (_: Exception)"),
            ("backtick supertype rethrowing before the rethrow", "catch (`failure`: IllegalStateException) { throw `failure` } catch (e: CancellationException) { throw e } catch (_: Exception)"),
            ("unparsable sibling head", "catch (e: CancellationException) { throw e } catch (broken) { } catch (_: Exception)"),
            ("multi-line sibling head swallowing", "catch (e: IllegalStateException\n) { } catch (e: CancellationException) { throw e } catch (_: Exception)"),
        ):
            with self.subTest(broken=description):
                self.repo.app("ui", "Editor", self.guarded.replace("catch (e: CancellationException) { throw e } catch (_: Exception)", clauses))
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"缺少前置的 CancellationException 重抛: {self.path}:{self.swallow_line()}", result.stderr)
        # A backtick-quoted parameter of the guarding clause itself is canonical and guards.
        canonical = self.guarded.replace(
            "catch (e: CancellationException) { throw e } catch (_: Exception)",
            "catch (`cancelled`: CancellationException) { throw `cancelled` } catch (`failure`: IllegalStateException) { } catch (_: Exception)",
        )
        self.repo.app("ui", "Editor", canonical)
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("catch (_: Exception) core 0 处 / app 1 处", result.stdout)

    def test_catch_types_with_backticks_and_nested_try_clauses(self):
        # Backticked and qualified catch types are the swallowed-exception pattern too.
        for caught in ("kotlin.`Throwable`", "`Exception`", "kotlin . `Exception`", "@Suppress(\"x\") _: java.lang.Exception"):
            with self.subTest(caught=caught):
                parameter = caught if caught.startswith("@") else f"_: {caught}"
                self.repo.app("ui", "Swallow", f"fun x() {{ try {{ y() }} catch ({parameter}) {{ }} }}\n")
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("catch (_: Exception) app: 新增文件", result.stderr)
                self.assertIn(f"缺少前置的 CancellationException 重抛: {APP}/ui/Swallow.kt:2", result.stderr)
        (self.repo.root / f"{APP}/ui/Swallow.kt").unlink()

        # A sibling clause with a nested try/catch between the guard and the swallow does not interrupt
        # the walk: the CancellationException clause of the same try still guards the trailing swallow.
        nested_middle = self.guarded.replace(
            "catch (e: CancellationException) { throw e } catch (_: Exception)",
            "catch (e: CancellationException) { throw e } catch (e: IllegalStateException) { try { z() } catch (x: IllegalStateException) { } } catch (_: Exception)",
        )
        self.commit(app_graph={self.path: 1}, run_catching={"app": {self.path: 1}}, ignored_catch={"app": {self.path: 1}}, guarded=1)
        self.repo.app("ui", "Editor", nested_middle)
        result = self.repo.run()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("catch (_: Exception) core 0 处 / app 1 处", result.stdout)

        # But a broad sibling clause before the guard that swallows the exception leaves it unguarded ...
        for description, clauses in (
            ("swallowing supertype first", "catch (e: IllegalStateException) { Log.w(e) } catch (e: CancellationException) { throw e } catch (_: Exception)"),
            ("named Exception swallow first", "catch (e: Exception) { Log.w(e) } catch (e: CancellationException) { throw e } catch (_: Exception)"),
            ("guard only inside a nested try", "catch (e: IllegalStateException) { try { z() } catch (y: CancellationException) { throw y } } catch (_: Exception)"),
            ("guard clause of a later try", "catch (e: IllegalStateException) { } catch (_: Exception)"),
        ):
            with self.subTest(broken=description):
                self.repo.app("ui", "Editor", self.guarded.replace("catch (e: CancellationException) { throw e } catch (_: Exception)", clauses))
                result = self.repo.run()
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn(f"缺少前置的 CancellationException 重抛: {self.path}:{self.swallow_line()}", result.stderr)

        # ... and so does a supertype of CancellationException reached through an import alias.
        aliased = "import java.lang.IllegalStateException as ISE\n" + self.guarded.replace(
            "catch (e: CancellationException) { throw e } catch (_: Exception)",
            "catch (e: ISE) { Log.w(e) } catch (e: CancellationException) { throw e } catch (_: Exception)")
        self.repo.app("ui", "Editor", aliased)
        result = self.repo.run()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn(f"缺少前置的 CancellationException 重抛: {self.path}:{self.swallow_line()}", result.stderr)


class LinksTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="calw-links-")
        self.addCleanup(self._tmp.cleanup)
        self.repo = SyntheticRepo(self._tmp.name)
        self.repo.set_baseline(layer_order=["core.model"])
        self.repo.core("model", "Event", "class Event\n")

    def docs(self, readme, design="design\n"):
        self.repo.write("README.md", readme)
        self.repo.write("AGENTS.md", "agents\n")
        self.repo.write("docs/DESIGN.md", design)
        self.repo.write("docs/REQUIREMENTS.md", "one\ntwo\nthree\n")

    def test_valid_links_pass(self):
        self.docs(
            textwrap.dedent(
                """
                - [design](docs/DESIGN.md) and [lines](docs/DESIGN.md#L1-L2) and [one](./docs/REQUIREMENTS.md#L3)
                - [`agents`](AGENTS.md) ![logo](docs/DESIGN.md "title")
                - <docs/REQUIREMENTS.md> [ref][req]
                - [web](https://example.com/x) [mail](mailto:a@b.c) [anchor](#section) [abs](/etc/passwd)
                - `code [not](docs/missing.md)`

                [req]: docs/REQUIREMENTS.md
                """
            ),
            "design [requirements](./REQUIREMENTS.md) [agents](../AGENTS.md)\n```text\n[ignored](docs/missing.md)\n```\n",
        )
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("文档链接核验 9 个相对链接", result.stdout)

    def test_missing_targets_fail_with_location(self):
        self.docs("- [missing](docs/missing.md)\n", "[req](NOT_THERE.md)\n")
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 1)
        self.assertIn("README.md:1: 链接目标不存在: docs/missing.md", result.stderr)
        self.assertIn("docs/DESIGN.md:1: 链接目标不存在: NOT_THERE.md", result.stderr)

    def test_line_anchors_must_be_in_range(self):
        # docs/REQUIREMENTS.md is three lines plus a trailing newline: that is 3 lines, not 4.
        self.docs("- [too far](docs/REQUIREMENTS.md#L99) [reversed](docs/REQUIREMENTS.md#L3-L1) [four](docs/REQUIREMENTS.md#L4) [ok](docs/REQUIREMENTS.md#L3)\n")
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 1)
        self.assertIn("README.md:1: 行锚 L99 超出 docs/REQUIREMENTS.md 的范围（共 3 行）", result.stderr)
        self.assertIn("行锚 L3-L1 超出", result.stderr)
        self.assertIn("README.md:1: 行锚 L4 超出 docs/REQUIREMENTS.md 的范围（共 3 行）", result.stderr)
        self.assertEqual(result.stderr.count("架构守卫失败: "), 3, result.stderr)

    def test_broken_link_after_a_fence_reports_its_real_line(self):
        # Fenced lines are blanked one-for-one, so the line numbers after a fence stay the real ones.
        self.docs(
            textwrap.dedent(
                """
                intro
                ```kotlin
                val a = 1
                [ignored inside the fence](docs/missing.md)
                ```
                - [broken](docs/missing.md)
                - [fine](docs/REQUIREMENTS.md#L3)
                """
            )
        )
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stderr.count("架构守卫失败: "), 1, result.stderr)
        self.assertIn("README.md:6: 链接目标不存在: docs/missing.md", result.stderr)
        # An unclosed fence blanks everything after it, so the links inside it are not checked at all.
        self.docs("one\n```kotlin\n[still code](docs/missing.md)\n- [broken too](docs/missing.md)\n")
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_fence_closes_only_with_the_same_character_and_at_least_the_same_length(self):
        # CommonMark fence rules: a ```` ``` ```` line inside a four-backtick fence is content, and the
        # ``~~~`` line inside a tilde fence is too; the broken link after the real closer is still found
        # at its exact line, while the links inside are never checked.
        for description, readme, line in (
            ("four backticks containing three", 'intro\n````kotlin\n```\n[inside](docs/missing.md)\n```kotlin\n[also inside](docs/missing2.md)\n````\n- [after](docs/missing3.md)\n', 8),
            ("four tildes containing three", "~~~~\n~~~\n[inside](docs/missing.md)\n```\n[still inside](docs/missing2.md)\n~~~~\n- [after](docs/missing3.md)\n", 7),
            ("other character is not a closer", "```text\n~~~\n[inside](docs/missing.md)\n```kotlin\n[still inside](docs/missing2.md)\n```\n- [after](docs/missing3.md)\n", 7),
            ("four-space indentation is not a closer", "```\n    ```\n[inside](docs/missing.md)\n```\n- [after](docs/missing3.md)\n", 5),
            ("five backticks need five", "`````\n````\n[inside](docs/missing.md)\n`````\n- [after](docs/missing3.md)\n", 5),
            ("longer closer closes", "````\n```\n[inside](docs/missing.md)\n`````\n- [after](docs/missing3.md)\n", 5),
        ):
            with self.subTest(fence=description):
                self.docs(readme)
                result = self.repo.run("--verify-links")
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertEqual(result.stderr.count("架构守卫失败: "), 1, result.stderr)
                self.assertIn(f"README.md:{line}: 链接目标不存在: docs/missing3.md", result.stderr)
                self.assertEqual(result.stderr.count("docs/missing.md"), 0, result.stderr)
                self.assertEqual(result.stderr.count("docs/missing2.md"), 0, result.stderr)
        # A backtick fence with a backtick in its info string is not a fence at all, so its content is text.
        self.docs("``` not `a` fence\n- [broken](docs/missing.md)\n```\n")
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 1)
        self.assertIn("README.md:2: 链接目标不存在: docs/missing.md", result.stderr)
        self.assertEqual(guard.markdown_text("````\n```\n[x](a)\n```\n````\n[y](b)\n~~~~\n~~~\n[z](c)\n~~~~\n"), "\n\n\n\n\n[y](b)\n\n\n\n\n")

    def test_missing_document_fails(self):
        (self.repo.root / "README.md").write_text("x", encoding="utf-8")
        result = self.repo.run("--verify-links")
        self.assertEqual(result.returncode, 1)
        self.assertIn("AGENTS.md: 缺少文档", result.stderr)
        self.assertIn("docs/DESIGN.md: 缺少文档", result.stderr)


class ReportsTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="calw-reports-")
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self._src = tempfile.TemporaryDirectory(prefix="calw-reports-src-")
        self.addCleanup(self._src.cleanup)
        self.repo = SyntheticRepo(self._src.name)
        self.repo.set_baseline(layer_order=["core.model"])
        self.repo.core("model", "Event", "class Event\n")

    def write_all(self, status_of=None):
        for relative, required in gate.REPORTS.values():
            directory = self.root / relative
            directory.mkdir(parents=True, exist_ok=True)
            for stale in directory.glob("*.xml"):
                stale.unlink()
            for name in sorted(required):
                status = (status_of or {}).get(name, "passed")
                # Gradle-style consistent attributes: the counts match the testcase elements below.
                tally = {"skipped": (1, 1, 0, 0), "failure": (1, 0, 1, 0), "error": (1, 0, 0, 1)}.get(status, (1, 0, 0, 0))
                attributes = dict(zip(gate.COUNTS, (str(value) for value in tally)))
                suite = ET.Element("testsuite", name=name, **attributes)
                case = ET.SubElement(suite, "testcase", name="example", classname=name, time="0")
                if status != "passed":
                    ET.SubElement(case, status)
                ET.ElementTree(suite).write(directory / f"TEST-{name}.xml", encoding="utf-8", xml_declaration=True)

    def run_guard(self, *args):
        return self.repo.run("--verify-reports-dir", str(self.root), *args)

    def test_clean_reports_pass(self):
        self.write_all()
        result = self.run_guard()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(f"core={len(gate.REPORTS['core'][1])} 套通过/0 失败/0 跳过", result.stdout)
        self.assertIn("app=2 套通过/0 失败/0 跳过", result.stdout)
        self.assertIn("build-logic=1 套通过/0 失败/0 跳过", result.stdout)

    def test_missing_required_suite_fails(self):
        self.write_all()
        victim = sorted(gate.REPORTS["app"][1])[0]
        (self.root / gate.REPORTS["app"][0] / f"TEST-{victim}.xml").unlink()
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertIn(f"缺少实际执行的套件: {victim}", result.stderr)

    def test_skipped_failed_and_empty_suites_fail(self):
        victim = sorted(gate.REPORTS["app"][1])[0]
        for status, message in (("skipped", "存在 1 个跳过的用例"), ("failure", "存在 1 个失败/错误的用例"), ("error", "存在 1 个失败/错误的用例")):
            with self.subTest(status=status):
                self.write_all({victim: status})
                result = self.run_guard()
                self.assertEqual(result.returncode, 1)
                self.assertIn(message, result.stderr)
                self.assertIn(f"缺少实际执行的套件: {victim}", result.stderr)

        self.root.joinpath(*gate.REPORTS["build-logic"][0].split("/")).mkdir(parents=True, exist_ok=True)
        empty = ET.Element("testsuite", name="CalwJvmLibraryConventionTest", tests="0", skipped="0", failures="0", errors="0")
        for stale in (self.root / gate.REPORTS["build-logic"][0]).glob("*.xml"):
            stale.unlink()
        ET.ElementTree(empty).write(self.root / gate.REPORTS["build-logic"][0] / "TEST-empty.xml", encoding="utf-8", xml_declaration=True)
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertIn("没有用例", result.stderr)

    def test_missing_reports_fail_unless_allowed(self):
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stderr.count("缺少测试报告目录"), 3)
        result = self.run_guard("--allow-missing-reports")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("core=缺失（已允许）", result.stdout)

        self.write_all()
        for stale in (self.root / gate.REPORTS["core"][0]).glob("*.xml"):
            stale.unlink()
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertIn("缺少测试报告 XML", result.stderr)

    def write_raw(self, module, filename, text):
        directory = self.root.joinpath(*gate.REPORTS[module][0].split("/"))
        directory.mkdir(parents=True, exist_ok=True)
        directory.joinpath(filename).write_text(text, encoding="utf-8")

    def test_misnamed_suite_does_not_count_for_a_required_one(self):
        self.write_all()
        victim = sorted(gate.REPORTS["app"][1])[0]
        (self.root / gate.REPORTS["app"][0] / f"TEST-{victim}.xml").unlink()
        # Well-formed XML whose testcase carries the required classname, but under a suite with another name.
        self.write_raw(
            "app",
            "TEST-wrong.xml",
            f'<testsuite name="wrong.Name" tests="1" skipped="0" failures="0" errors="0">'
            f'<testcase name="example" classname="{victim}" time="0"/></testsuite>',
        )
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertIn(f"缺少实际执行的套件: {victim}", result.stderr)
        self.assertIn("app=1 套通过/0 失败/0 跳过", result.stdout)

        # An empty suite name is not a suite either.
        self.write_raw(
            "app",
            "TEST-wrong.xml",
            '<testsuite name="" tests="1" skipped="0" failures="0" errors="0">'
            f'<testcase name="example" classname="{victim}" time="0"/></testsuite>',
        )
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertIn("testsuite 缺少 name 或重复", result.stderr)
        self.assertIn(f"缺少实际执行的套件: {victim}", result.stderr)

    def test_illegal_junit_nesting_fails(self):
        self.write_all()
        victim = sorted(gate.REPORTS["app"][1])[0]
        self.write_raw(
            "app",
            f"TEST-{victim}.xml",
            f'<testsuite name="{victim}" tests="1" skipped="0" failures="0" errors="0">'
            f'<testcase name="example" classname="{victim}" time="0"><illegal/></testcase></testsuite>',
        )
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertRegex(result.stderr, r"含非法元素 \['illegal'\]")
        self.assertIn(f"缺少实际执行的套件: {victim}", result.stderr)

        self.write_raw("app", f"TEST-{victim}.xml", f'<testsuite name="{victim}" tests="1" skipped="0" failures="0" errors="0"><foo/></testsuite>')
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertRegex(result.stderr, r"含非法元素 \['foo'\]")

        self.write_raw(
            "build-logic",
            "TEST-logic.xml",
            '<testsuites><foo/><testsuite name="CalwJvmLibraryConventionTest" tests="1" skipped="0" failures="0" errors="0">'
            '<testcase name="example" classname="CalwJvmLibraryConventionTest" time="0"/></testsuite></testsuites>',
        )
        for stale in (self.root / gate.REPORTS["build-logic"][0]).glob("*.xml"):
            if stale.name != "TEST-logic.xml":
                stale.unlink()
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertRegex(result.stderr, r"testsuites 含非法元素 \['foo'\]")

    def test_suite_counts_must_match_their_testcases(self):
        self.write_all()
        victim = sorted(gate.REPORTS["app"][1])[0]
        # (description, tests/skipped/failures/errors attributes, testcase children, expected message)
        cases = (
            ("failures attribute without a failure element", (1, 0, 1, 0), "", r"failures='1' 与元素数 0 不符"),
            ("errors attribute without an error element", (1, 0, 0, 1), "", r"errors='1' 与元素数 0 不符"),
            ("tests attribute larger than the testcase count", (2, 0, 0, 0), "", r"tests='2' 与元素数 1 不符"),
            ("skipped attribute without a skipped element", (1, 1, 0, 0), "", r"skipped='1' 与元素数 0 不符"),
            ("failure element without the failures attribute", (1, 0, 0, 0), '<failure message="x"/>', r"failures='0' 与元素数 1 不符"),
            ("skipped element without the skipped attribute", (1, 0, 0, 0), "<skipped/>", r"skipped='0' 与元素数 1 不符"),
            ("missing tests attribute", None, "", r"tests=None 与元素数 1 不符"),
        )
        for description, counts, children, message in cases:
            with self.subTest(case=description):
                attributes = "" if counts is None else " ".join(f'{attr}="{value}"' for attr, value in zip(gate.COUNTS, counts))
                self.write_raw(
                    "app",
                    f"TEST-{victim}.xml",
                    f'<testsuite name="{victim}" {attributes}>'
                    f'<testcase name="example" classname="{victim}" time="0">{children}</testcase></testsuite>',
                )
                result = self.run_guard()
                self.assertEqual(result.returncode, 1)
                self.assertRegex(result.stderr, message)
                self.assertIn(f"缺少实际执行的套件: {victim}", result.stderr)

        # The aggregate counts of a <testsuites> wrapper must match the testcases below it as well.
        self.write_raw(
            "app",
            f"TEST-{victim}.xml",
            '<testsuites name="app" tests="5" skipped="0" failures="0" errors="0">'
            f'<testsuite name="{victim}" tests="1" skipped="0" failures="0" errors="0">'
            f'<testcase name="example" classname="{victim}" time="0"/></testsuite></testsuites>',
        )
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertRegex(result.stderr, r"tests='5' 与元素数 1 不符")
        # Matching aggregates pass.
        self.write_raw(
            "app",
            f"TEST-{victim}.xml",
            '<testsuites name="app" tests="1" skipped="0" failures="0" errors="0">'
            f'<testsuite name="{victim}" tests="1" skipped="0" failures="0" errors="0">'
            f'<testcase name="example" classname="{victim}" time="0"/></testsuite></testsuites>',
        )
        result = self.run_guard()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("app=2 套通过/0 失败/0 跳过", result.stdout)

    def test_partially_skipped_suite_counts_each_skipped_case_once(self):
        # A suite with one passed and one skipped testcase is structurally valid for the gate (so the suite
        # counts as executed), but the guard's zero-skipped rule still rejects it — once per skipped case.
        self.write_all()
        victim = sorted(gate.REPORTS["app"][1])[0]
        self.write_raw(
            "app",
            f"TEST-{victim}.xml",
            f'<testsuite name="{victim}" tests="2" skipped="1" failures="0" errors="0">'
            f'<testcase name="ok" classname="{victim}" time="0"/>'
            f'<testcase name="later" classname="{victim}" time="0"><skipped/></testcase></testsuite>',
        )
        result = self.run_guard()
        self.assertEqual(result.returncode, 1)
        self.assertIn("app=2 套通过/0 失败/1 跳过", result.stdout)
        self.assertEqual(result.stderr.count("架构守卫失败: "), 1, result.stderr)
        self.assertIn("存在 1 个跳过的用例", result.stderr)


class RealRepositoryTest(unittest.TestCase):
    def test_real_tree_passes_with_committed_baseline(self):
        result = run_real()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stderr, "")
        self.assertIn("架构守卫通过", result.stdout)

    def test_committed_baseline_is_tight_and_links_resolve(self):
        strict = run_real("--strict-baseline", "--verify-links")
        self.assertEqual(strict.returncode, 0, strict.stdout + strict.stderr)
        self.assertIn("文档链接核验", strict.stdout)
        self.assertNotIn("基线可收紧", strict.stderr)

    def test_strict_no_cycles_reflects_the_legacy_cycles(self):
        baseline = json.loads((REPO / guard.BASELINE_NAME).read_text(encoding="utf-8"))
        guard.validate_baseline(baseline, REPO / guard.BASELINE_NAME)
        strict = run_real("--strict-no-cycles")
        self.assertEqual(strict.returncode, 1 if baseline["cycles"] else 0, strict.stdout + strict.stderr)
        self.assertEqual(strict.stderr.count("存在环（--strict-no-cycles）"), len(baseline["cycles"]))

    def test_real_tree_matches_the_canonical_forms_behind_the_committed_baseline(self):
        files = guard.scan_sources(REPO)
        counts, violations = guard.count_patterns(files)
        self.assertEqual(violations, [])
        self.assertEqual(guard.check_cancellation_guards(files), [])
        # 16 files with 40 direct member accesses, 13 swallowed catches each behind a canonical rethrow,
        # one guarded runCatching chain — exactly what the committed baseline records.
        self.assertEqual(len(counts["app_graph"]["files"]), 16)
        self.assertEqual(sum(counts["app_graph"]["files"].values()), 40)
        self.assertEqual(sum(counts["ignored_catch"]["app"].values()), 13)
        self.assertEqual(counts["run_catching_cancellation_guarded"]["app"], 1)
        baseline = json.loads((REPO / guard.BASELINE_NAME).read_text(encoding="utf-8"))
        self.assertEqual(counts["app_graph"]["files"], baseline["app_graph"]["files"])
        self.assertEqual(counts["ignored_catch"]["app"], baseline["ignored_catch"]["app"])


if __name__ == "__main__":
    unittest.main()
