#!/usr/bin/env python3
"""Static architecture guard for CalWidget: deterministic lexical package graph, strict canonical form,
fail-closed ratchet.

Contract boundary
=================
This script is a **deterministic lexical package graph + strict canonical form (Canonical-Form) +
fail-closed ratchet**. It lexically scans the production Kotlin sources of :core and :app (comments and the
contents of strings are blanked, everything else is taken verbatim), derives the package graph and the
ratchets from that text alone, and REJECTS every construct that is not written in the canonical form it
recognises: refusing a non-canonical spelling of something correct is preferred over letting a bypass
through.

It is NOT a Kotlin semantic analyser. It does not prove semantic equivalence for arbitrary Kotlin control
flow, type-alias / inheritance trees or cross-scope data flow, and it makes no statement about the real
cancellation semantics of the code — those are the responsibility of the unit tests. The guarantee is a
closed-world lexical one: every way of *writing* an alias, a binding or an escape of the ``AppGraph``
locator — or of swallowing a cancellation — is rejected at the place where it is written, so a passing
tree cannot contain a use through such a name in the first place.

Checks (each one fails closed)
==============================
1. package-graph regressions — new reverse edges or new dependency cycles that are not listed as legacy in
   scripts/arch-baseline.json (``--strict-no-cycles`` rejects every cycle);
2. ``AppGraph`` service-locator references — the only tolerated form is a direct member access
   ``AppGraph.<m>`` / ``AppGraph?.<m>`` / ``AppGraph?.<m>`` / ``AppGraph::<m>`` whose member is not a
   scope-escaping function (``let`` / ``run`` / ``apply`` / ``also`` / ``with`` / ``takeIf`` / ``takeUnless`` /
   ``runCatching`` / ``use``); each one counts +1 towards the per-file ratchet in the baseline. Every other
   occurrence of the name — bare, backtick-quoted or qualified — is a violation that no baseline can allow:
   ``import …AppGraph as X`` (also with a backtick-quoted alias), ``import …AppGraph.<member>`` (``.*``
   included), ``val g = AppGraph``, ``g: AppGraph?``, ``fun f(): AppGraph``, ``typealias G = AppGraph``,
   ``with(AppGraph)``, ``AppGraph.let { }``, ``AppGraph!!``, ``AppGraph::class``. A string template that
   interpolates the whole object — ``"$AppGraph"``, a raw string holding only ``$AppGraph``,
   ``"${AppGraph}"`` — hands it to
   ``toString()``: it is that bare escape too, whatever follows the literal (``"$AppGraph".length`` is never
   read as ``AppGraph.length``; the ``$`` / ``${`` of the template survive stripping and mark the occurrence).
   Only the ``object AppGraph`` declaration in AppGraph.kt itself is exempt. Every ``import`` line must be
   the one canonical ``import path [as alias]`` statement — any other spelling is rejected — so that no alias
   of AppGraph, ``runCatching`` or an exception type can hide from the ratchets;
3. silently swallowed exceptions — ``catch (_: Exception)`` and ``runCatching`` sites are ratcheted per
   file, and in :app
   - a ``catch (_: Exception)`` clause is guarded only when the first preceding sibling clause of the same
     ``try`` — in source order, the order the clauses are matched in — that would intercept a
     ``CancellationException`` catches exactly ``CancellationException`` (or an import alias of the real
     class) and its block is nothing but ``throw <parameter>`` — the keyword and the parameter as two tokens
     (``throwe`` is an identifier). A supertype clause that intercepts first, statements before the rethrow,
     ``if`` / ``when`` guards, and any catch head the sibling walk cannot parse are all unguarded;
   - a ``runCatching`` chain is cancellation-guarded only as
     ``runCatching { … }.onSuccess { … }.onFailure { p -> <guard> … }`` — ``<guard>`` being the first
     statement of the lambda and exactly ``throw p``, ``if (p is CancellationException) throw p`` or
     ``if (p is CancellationException) { throw p }``, with no ``else`` branch and with nothing that continues
     the expression — not even over a line break (``throw p`` followed by ``else`` / ``.cause!!`` on the next
     line is not the guard) — or as ``runCatching { … }.onSuccess { … }.getOrThrow()`` / ``.throwOnFailure()``.
     Links must be plain ``.`` and only ``.onSuccess`` may pass the Result on; any other link (``?.``,
     ``let``, ``recover``, ``recoverCatching``, ``map``, ``also`` …) or the plain end of the chain leaves it
     unguarded;
   - the name ``CancellationException`` vouches for a guard only where it denotes the real class
     (``kotlin.coroutines.cancellation`` / ``kotlinx.coroutines`` / ``java.util.concurrent``, on the JVM): an
     import that binds another class to that name — ``import foo.Bar.CancellationException`` or
     ``import x.Y as CancellationException`` — or a top-level declaration of the same name in the file takes
     the name out of the file's cancellation types (and is reported), an alias of anything but the real class
     is never a cancellation type, and a qualified catch / ``is`` type counts only by its full name;
   and the number of guarded ``runCatching`` chains in :app must not drop below the baseline. Every catch
   head in either module must be exactly one ``name: QualifiedType`` parameter — a union such as
   ``catch (_: Exception | Error)`` is a violation, not an uncounted clause.

Optional checks: ``--verify-links`` (relative file links in the key documents resolve) and
``--verify-reports-dir`` (the JUnit XML reports required by verify_release_gate.py exist, are structurally
valid JUnit with counts matching their testcases, ran without failures and — on top of the gate's rules —
without a single skipped test).
``--check-baseline-tightness`` reports baseline entries the sources no longer need; ``--strict-baseline`` turns
those into failures; ``--write-baseline`` regenerates the baseline from a passing tree so it can only get tighter.

Standard library only (the report check imports the sibling script ``verify_release_gate.py``, which is
standard-library only as well). Exit status 0 when every check passes, 1 otherwise.
"""

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import unquote

ROOT_PACKAGE = "cn.vectory.calwidget"
BASELINE_NAME = "scripts/arch-baseline.json"
SOURCE_SETS = {"core": "core/src/main/kotlin", "app": "app/src/main/kotlin"}
SOURCE_SUFFIXES = (".kt", ".java")
LINK_FILES = ("docs/DESIGN.md", "README.md", "AGENTS.md")
# Generated classes living in the root package; every package needs them, so they are not architecture edges.
GENERATED_ROOT_SYMBOLS = {"R", "BuildConfig"}
# Packages whose direct sub-packages become separate graph nodes (everything else is folded into core.<pkg>).
DETAILED_PACKAGES = {"core.ical"}
# Lowest layer first. The baseline file is authoritative; this is only the bootstrap order.
DEFAULT_LAYER_ORDER = [
    "core.model",
    "core.vcard",
    "core.ical.syntax",
    "core.ical",
    "core.ical.edit",
    "core.series",
    "core.domain",
    "core.reminder",
    "core.storage",
    "core.read",
    "core.dav",
    "core.caldav",
    "core.carddav",
    "core.sync",
    "app.data",
    "app.syncadapter",
    "app.di",
    "app.reminder",
    "app.widget",
    "app.ui",
    "app.root",
]
BASELINE_COMMENT = (
    "架构守卫棘轮基线，由 scripts/verify_arch_guard.py 读取。layer_order 为分层顺序（低 -> 高），"
    "只允许高层依赖低层；edges 是历史遗留的逆向边/环内边及其引用数上限；cycles 是历史遗留的强连通分量；"
    "app_graph / ignored_catch / run_catching 是逐文件的出现次数上限；"
    "run_catching_cancellation_guarded 是 :app 中重抛 CancellationException 的 runCatching 链的下限。"
    "只允许收紧：用 --write-baseline 在通过门禁的源码树上重新生成，禁止手工放宽。"
)
BASELINE_SECTIONS = (
    "layer_order",
    "edges",
    "cycles",
    "app_graph",
    "ignored_catch",
    "run_catching",
    "run_catching_cancellation_guarded",
)
BASELINE_KEYS = ("_comment",) + BASELINE_SECTIONS

# A Kotlin identifier segment: a plain Unicode identifier or a backtick-quoted one.
IDENT_SEGMENT = r"(?:[^\W\d]\w*|`[^`\n]+`)"
IDENTIFIER_RE = re.compile(r"[^\W\d]\w*")
IDENT_SEGMENT_RE = re.compile(IDENT_SEGMENT)
# Dots inside a qualified name may be surrounded by legal whitespace and line breaks.
QUALIFIED_NAME = rf"(?:{IDENT_SEGMENT}|\*)(?:\s*\.\s*(?:{IDENT_SEGMENT}|\*))*"
PACKAGE_RE = re.compile(rf"(?m)^[ \t]*package[ \t]+(?P<pkg>{QUALIFIED_NAME})[ \t]*;?[ \t]*$")
# One import statement per line: ``import path`` or ``import path as alias`` (the alias may be backtick-quoted).
# Any ``import`` keyword that does not open such a statement is rejected (``scan_file``), so an alias can
# never hide from the ratchets by being spelled in a way this pattern does not know.
IMPORT_RE = re.compile(
    rf"(?m)^[ \t]*import(?:[ \t]+|(?=`))(?P<path>{QUALIFIED_NAME})(?:(?:[ \t]+|(?<=`))as(?:[ \t]+|(?=`))(?P<alias>{IDENT_SEGMENT}))?[ \t]*;?[ \t]*$"
)
QUALIFIED_RE = re.compile(
    rf"(?<![\w.`])(?:cn|`cn`)\s*\.\s*(?:vectory|`vectory`)\s*\.\s*(?:calwidget|`calwidget`)"
    rf"(?:\s*\.\s*(?:{IDENT_SEGMENT}|\*))+"
)
ANDROID_CODE_RE = re.compile(r"(?<![\w.`])androidx?\s*\.\s*")
BRACKETS = {"(": ")", "[": "]", "{": "}"}
OPENERS = {closer: opener for opener, closer in BRACKETS.items()}
# ``catch`` is a hard keyword: outside backticks every occurrence opens a clause, whatever its spelling.
CATCH_KEYWORD_RE = re.compile(r"(?<![\w`])catch(?![\w`])")
# Annotations in front of a catch parameter; their arguments may nest parentheses once.
CATCH_ANNOTATIONS_RE = re.compile(r"^(?:@[\w.]+(?:\s*\((?:[^()]|\([^()]*\))*\))?\s+)+")
# The parameter itself: one ``name: Type`` — the name may be backtick-quoted, the type one qualified name whose
# segments may be backtick-quoted and broken over lines. Nothing else is a canonical head: a union
# (``A | B``), generics, a nullable mark, brackets, braces, semicolons or a second parameter fail closed.
CATCH_PARAMETER_RE = re.compile(rf"(?P<name>{IDENT_SEGMENT})\s*:\s*(?P<type>{IDENT_SEGMENT}(?:\s*\.\s*{IDENT_SEGMENT})*)")
# ``import`` is a soft keyword too: in the file header every directive must be ``import path [as alias]``; a
# backtick may follow ``import`` directly (``import`java`.io.IOException``), while `` `import` `` is an identifier.
IMPORT_KEYWORD_RE = re.compile(r"(?<![\w`])import(?!\w)")
# Catch types that swallow every failure, in their short and qualified spellings.
IGNORED_EXCEPTION_TYPES = frozenset(
    ("Exception", "kotlin.Exception", "java.lang.Exception", "Throwable", "kotlin.Throwable", "java.lang.Throwable")
)
# Exception supertypes of CancellationException: a clause catching one of them gets the cancellation first.
CANCELLATION_SUPERTYPES = frozenset(
    (
        "RuntimeException",
        "java.lang.RuntimeException",
        "kotlin.RuntimeException",
        "IllegalStateException",
        "java.lang.IllegalStateException",
        "kotlin.IllegalStateException",
    )
)
CANCELLATION_EXCEPTION = "CancellationException"
# The real class by its full name — the Kotlin stdlib one (which is ``java.util.concurrent``'s on the JVM) and
# kotlinx.coroutines' alias for it. A same-named class of any other package, or an import alias of such a class,
# is not a cancellation type.
CANCELLATION_EXCEPTION_FQNS = frozenset(
    (
        "kotlin.coroutines.cancellation.CancellationException",
        "kotlinx.coroutines.CancellationException",
        "java.util.concurrent.CancellationException",
    )
)
RUN_CATCHING_RE = re.compile(r"(?<![\w@])runCatching\b")
# The canonical parameter in front of a lambda's ``->``: ``p``, ``(p)`` or ``(p: Type)``; nothing else.
LAMBDA_PARAMETER_RE = re.compile(
    rf"(?:(?P<bare>{IDENT_SEGMENT})|\(\s*(?P<paren>{IDENT_SEGMENT})(?:\s*:\s*(?P<type>[\w.`\s?]+?))?\s*\))"
)
# ``.getOrThrow()`` / ``.throwOnFailure()``: the call, and nothing but the call.
EMPTY_CALL_RE = re.compile(r"\s*\(\s*\)")
APP_GRAPH_NAME = f"{ROOT_PACKAGE}.di.AppGraph"
APP_GRAPH_PACKAGE = f"{ROOT_PACKAGE}.di"
# The one place where the name is declared rather than used.
APP_GRAPH_DECLARATION_FILE = f"{SOURCE_SETS['app']}/{ROOT_PACKAGE.replace('.', '/')}/di/AppGraph.kt"
# ``AppGraph`` however it is spelled — bare, backtick-quoted, or as the tail of a qualified name.
APP_GRAPH_TOKEN_RE = re.compile(r"(?<![\w`])(?:`AppGraph`|AppGraph)(?![\w`])")
# A direct member access: ``.``, ``?.`` or ``::`` followed by the member's name.
MEMBER_ACCESS_RE = re.compile(rf"\s*(?P<access>\?\.|\.|::)\s*(?P<member>{IDENT_SEGMENT})")
# Scope functions whose lambda receives the receiver (``it`` / ``this``): they hand the locator on under another
# name. ``runCatching`` (``T.runCatching { this: T }``) and ``use`` (``T.use { this: T }``) are the standard
# library extensions that expose the receiver the same way; ``with`` is listed for completeness (``with(AppGraph)`` is
# a bare use anyway).
ESCAPE_FUNCTIONS = frozenset(("let", "run", "apply", "also", "with", "takeIf", "takeUnless", "runCatching", "use"))
ESCAPE_FUNCTION_FQNS = frozenset({f"kotlin.{name}" for name in ESCAPE_FUNCTIONS} | {"kotlin.io.use"})
# What continues the expression in front of it instead of opening a new statement: a postfix / navigation
# operator (``.``, ``?.``, ``!!``), a call, an index, a trailing lambda opening, a binary operator or an infix
# keyword. Kotlin allows a line break in front of every one of them, so a line break after ``throw p`` — or
# after the ``{ throw p }`` of an ``if`` — proves nothing on its own about where the statement ends.
EXPRESSION_CONTINUATION_RE = re.compile(r"(?:\.\.?|\?\.|!!|!=|[?\[({+\-*/%<>=&|:]|(?<![\w`])(?:else|is|as|in)(?![\w`]))")
# Kotlin's hard keywords can never be a declared name or a member unless backtick-quoted.
HARD_KEYWORDS = frozenset(
    "as as? break class continue do else false for fun if in interface is null object package return super "
    "throw this true try typealias typeof val var when while".split()
)
DECLARATION_KEYWORDS = frozenset(("fun", "val", "var", "class", "interface", "object", "typealias"))
LINK_RE = re.compile(
    r"!?\[(?:[^\]\[]|\[[^\]\[]*\])*\]\(\s*(?P<target><[^>\s]+>|[^)\s]+)"
    r"(?:\s+\"[^\"]*\"|\s+'[^']*')?\s*\)"
)
LINK_DEFINITION_RE = re.compile(r"(?m)^[ \t]{0,3}\[[^\]\s]+\]:\s*(?P<target><[^>\s]+>|\S+)")
SCHEME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.\-]*:")
LINE_ANCHOR_RE = re.compile(r"^L(\d+)(?:-L?(\d+))?$")
FENCE_RE = re.compile(r"^ {0,3}(`{3,}|~{3,})(.*)$")  # a Markdown code fence: its character run and its info string


class GuardError(Exception):
    """A condition that must fail the guard."""


@dataclass(frozen=True)
class Import:
    line: int
    path: str  # normalized qualified name (no backticks, no whitespace)
    alias: str  # empty when the import is not renamed


@dataclass(frozen=True)
class RawReference:
    """A qualified name seen in an import or in the code, before package/symbol attribution."""

    line: int
    path: str
    kind: str  # "import" or "qualified"


@dataclass(frozen=True)
class Reference:
    line: int
    package: str
    symbol: str
    kind: str  # "import" or "qualified"


@dataclass
class SourceFile:
    path: str  # relative to the repository root, POSIX separators
    module: str  # "core" or "app"
    package: str
    node: str
    body: str  # stripped code without package/import lines
    imports: list = field(default_factory=list)
    raw_refs: list = field(default_factory=list)
    refs: list = field(default_factory=list)  # resolved by scan_sources once every package is known
    app_graph_import_violations: list = field(default_factory=list)  # alias / member imports of the AppGraph object
    escape_aliases: dict = field(default_factory=dict)  # ``import kotlin.<escape> as X``
    run_catching_aliases: list = field(default_factory=list)  # ``import kotlin.runCatching as X``
    ignored_types: set = field(default_factory=lambda: set(IGNORED_EXCEPTION_TYPES))
    cancellation_types: set = field(default_factory=lambda: {CANCELLATION_EXCEPTION})
    cancellation_supertypes: set = field(default_factory=lambda: set(CANCELLATION_SUPERTYPES))
    cancellation_shadows: list = field(default_factory=list)  # imports / declarations that bind the name to another class
    symbols: set = field(default_factory=set)  # top-level names declared in this file
    android: list = field(default_factory=list)


@dataclass
class Evidence:
    path: str
    line: int
    symbol: str
    kind: str


@dataclass
class Graph:
    nodes: set = field(default_factory=set)
    edges: dict = field(default_factory=dict)  # (source node, target node) -> [Evidence]
    examples: dict = field(default_factory=dict)  # node -> first file path


@dataclass(frozen=True)
class CatchClause:
    """One ``catch (name: Type) { … }`` clause; ``error`` is set when head or block are not in that form."""

    start: int  # offset of the ``catch`` keyword
    line: int
    name: str  # parameter name without backticks; "" when unparsable
    type: str  # normalised parameter type; "" when unparsable
    body: str  # text between the clause's braces; "" when unparsable
    error: str  # "" when the clause is well-formed


# --------------------------------------------------------------------------- lexical layer


def strip_kotlin(text):
    """Blank comments and string/char contents while keeping code and ``${...}``/``$name`` template code.

    The result has the same length as *text* with newlines preserved, so match offsets map back to line numbers.
    """
    out = list(text)
    size = len(text)

    def blank(start, stop):
        for k in range(start, min(stop, size)):
            if out[k] != "\n":
                out[k] = " "

    def ident_start(ch):
        return ch.isalpha() or ch == "_"

    def ident_char(ch):
        return ch.isalnum() or ch == "_"

    def block_comment(i):
        depth, j = 1, i + 2
        while j < size and depth:
            if text.startswith("/*", j):
                depth, j = depth + 1, j + 2
            elif text.startswith("*/", j):
                depth, j = depth - 1, j + 2
            else:
                j += 1
        if depth:
            raise GuardError(f"第 {line_of(text, i)} 行: 块注释未闭合")
        return j

    def char_literal(i):
        j = i + 1
        if text.startswith("\\u", j):
            j += 6
        elif text.startswith("\\", j):
            j += 2
        else:
            j += 1
        if text.startswith("'", j):
            j += 1
        blank(i, j)
        if j - i >= 2:
            out[i + 1] = "0"
        return j

    def string(i, raw, interp_len=1):
        quote = '"""' if raw else '"'
        blank(i, i + len(quote))
        j = i + len(quote)
        has_interp = False
        while j < size:
            if not raw and text[j] == "\\":
                blank(j, j + 2)
                j += 2
            elif text[j] == '"':
                if not raw:
                    blank(j, j + 1)
                    if not has_interp:
                        out[i + 1] = "0"
                    return j + 1
                # A raw string is closed by the last three quotes of a run of three or more; the quotes in front of
                # them are content ("""hello"""" holds ``hello"``), and a run of one or two is content as well.
                # Closing at the first ``"""`` would turn that content into the opening of a new string.
                run = 1
                while text.startswith('"', j + run):
                    run += 1
                blank(j, j + run)
                if run >= 3:
                    if not has_interp:
                        out[i + 1] = "0"
                    return j + run
                j += run
            elif text[j] == "$":
                runs = 1
                while j + runs < size and text[j + runs] == "$":
                    runs += 1
                if runs >= interp_len and text.startswith("{", j + runs):
                    # Keep the last "${" and the closing "}" so braces and template markers stay intact.
                    blank(j, j + runs - 1)
                    has_interp = True
                    j = code(j + runs + 1, nested=True)
                elif runs >= interp_len and j + runs < size and text[j + runs] == "`":
                    end_bt = text.find("`", j + runs + 1)
                    if end_bt != -1 and "\n" not in text[j + runs + 1:end_bt]:
                        blank(j, j + runs - 1)
                        has_interp = True
                        j = end_bt + 1
                    else:
                        blank(j, j + runs)
                        j += runs
                elif runs >= interp_len and j + runs < size and ident_start(text[j + runs]):
                    blank(j, j + runs - 1)
                    has_interp = True
                    j += runs + 1
                    while j < size and ident_char(text[j]):
                        j += 1
                else:
                    blank(j, j + runs)
                    j += runs
            else:
                blank(j, j + 1)
                j += 1
        raise GuardError(f"第 {line_of(text, i)} 行: 字符串未闭合")

    def code(i, nested):
        depth = 0
        while i < size:
            if text[i] == "\x0c":
                out[i] = " "
                i += 1
            elif text.startswith("//", i):
                j = text.find("\n", i)
                j = size if j < 0 else j
                blank(i, j)
                i = j
            elif text.startswith("/*", i):
                j = block_comment(i)
                blank(i, j)
                i = j
            elif text[i] == "$":
                runs = 1
                while i + runs < size and text[i + runs] == "$":
                    runs += 1
                if text.startswith('"""', i + runs):
                    blank(i, i + runs)
                    i = string(i + runs, True, runs)
                elif text.startswith('"', i + runs):
                    blank(i, i + runs)
                    i = string(i + runs, False, runs)
                else:
                    i += 1
            elif text.startswith('"""', i):
                i = string(i, True)
            elif text[i] == '"':
                i = string(i, False)
            elif text[i] == "'":
                i = char_literal(i)
            elif text[i] == "`":
                end_bt = text.find("`", i + 1)
                if end_bt == -1 or "\n" in text[i + 1:end_bt]:
                    raise GuardError(f"第 {line_of(text, i)} 行: 反引号标识符未闭合")
                i = end_bt + 1
            elif text[i] == "{":
                depth, i = depth + 1, i + 1
            elif text[i] == "}":
                if nested and depth == 0:
                    return i + 1
                depth, i = max(depth - 1, 0), i + 1
            else:
                i += 1
        if nested:
            raise GuardError("字符串模板的 ${ 未闭合")
        return i

    code(0, nested=False)
    return "".join(out)


def line_of(text, index):
    return text.count("\n", 0, index) + 1


def blank_spans(text, spans):
    out = list(text)
    for start, end in spans:
        for k in range(start, end):
            if out[k] != "\n":
                out[k] = " "
    return "".join(out)


def normalize_qualified(name):
    """Canonical form of a qualified name: backticks dropped, whitespace around dots removed."""
    return re.sub(r"\s*\.\s*", ".", name.replace("`", ""))


def closing_bracket(code, start):
    """Index just past the bracket group that opens at *start*; ``None`` when it is unbalanced. Backtick
    identifiers such as `` `{` `` are skipped intact so brackets inside them never affect balance."""
    closer = BRACKETS.get(code[start]) if start < len(code) else None
    if closer is None:
        return None
    depth, index, size = 0, start, len(code)
    while index < size:
        char = code[index]
        if char == "`":
            end_bt = code.find("`", index + 1)
            index = end_bt + 1 if end_bt != -1 and "\n" not in code[index + 1:end_bt] else index + 1
            continue
        if char in BRACKETS:
            depth += 1
        elif char in BRACKETS.values():
            depth -= 1
            if depth == 0:
                return index + 1 if char == closer else None
        index += 1
    return None


def matching_open_bracket(code, close_index):
    """Index of the bracket that opens the group closed at *close_index*; ``None`` when unbalanced. Backtick
    identifiers are skipped intact backwards."""
    closer = code[close_index]
    opener = OPENERS.get(closer)
    if opener is None:
        return None
    depth, index = 0, close_index
    while index >= 0:
        char = code[index]
        if char == "`":
            line_start = code.rfind("\n", 0, index) + 1
            start_bt = code.rfind("`", line_start, index)
            if start_bt != -1:
                index = start_bt - 1
                continue
        if char == closer:
            depth += 1
        elif char == opener:
            depth -= 1
            if depth == 0:
                return index
        index -= 1
    return None


def brace_block(code, start):
    """``(text, end)`` of the ``{ … }`` block starting at *start*: *text* is what lies between the braces and
    *end* just past the closing one; ``None`` when there is no block or its brackets do not balance."""
    if start >= len(code) or code[start] != "{":
        return None
    end = closing_bracket(code, start)
    if end is None:
        return None
    return code[start + 1:end - 1], end


def keyword_at(code, index, word):
    """True when *word* stands alone at *index*, glued to no identifier character or backtick on either side;
    the start and the end of *code* are boundaries too (an empty neighbour is not a backtick)."""
    if index < 0 or not code.startswith(word, index):
        return False
    before = code[index - 1] if index else ""
    after = code[index + len(word): index + len(word) + 1]
    return (
        not (before and (before.isalnum() or before in "_`"))
        and not (after and (after.isalnum() or after in "_`"))
    )


def skip_whitespace(code, index):
    while index < len(code) and code[index].isspace():
        index += 1
    return index


def skip_whitespace_back(code, index):
    """Largest ``k <= index`` such that ``code[k:index]`` holds no whitespace."""
    while index > 0 and code[index - 1].isspace():
        index -= 1
    return index


def skip_type_arguments(code, start):
    """Index just past the ``<...>`` list opening at *start*; ``None`` when it is not a closed list.

    The angle brackets are balanced (``Map<String, List<Int>>``), their elements may hold balanced ``(...)``
    groups (function types such as ``(Int) -> Unit``) and line breaks; the ``>`` of a function type's
    ``->`` is part of the arrow, never a closer. A brace, a bracket, a semicolon or a stray closer inside
    the list is the fuse — ``a < b; c > d`` is not a type list.
    """
    depth, index, size = 0, start, len(code)
    while index < size:
        char = code[index]
        if char == "`":
            end_bt = code.find("`", index + 1)
            index = end_bt + 1 if end_bt != -1 and "\n" not in code[index + 1:end_bt] else index + 1
            continue
        if char == "<":
            depth += 1
        elif char == ">":
            depth -= 1
            if depth == 0:
                return index + 1
        elif char == "-" and code.startswith("->", index):
            index += 2
            continue
        elif char == "(":
            end = closing_bracket(code, index)
            if end is None:
                return None
            index = end
            continue
        elif char == "[" and index > 0 and code[index - 1] in ("@", ":"):
            end = closing_bracket(code, index)
            if end is None:
                return None
            index = end
            continue
        elif char in "{};[])]":
            return None
        index += 1
    return None


def skip_annotations(code, start):
    """Index just past the annotations at *start* and the blanks behind them — ``@Mark``, ``@Mark("x")``,
    ``@Mark.Inner(...)``, ``@receiver:Mark`` — so that an annotated receiver type (``@Mark List<T>.foldDeep``)
    still reads as a receiver. *start* itself when no annotation opens there or an annotation's arguments do not
    balance: no name is invented on top of a broken one."""
    cursor, size = start, len(code)
    while cursor < size and code[cursor] == "@":
        if cursor + 1 < size and code[cursor + 1] == "[":
            end = closing_bracket(code, cursor + 1)
            if end is None:
                return start
            cursor = skip_whitespace(code, end)
            continue
        match = IDENT_SEGMENT_RE.match(code, cursor + 1)
        if match is None:
            return start
        probe = skip_whitespace(code, match.end())
        if probe < size and code[probe] == ":":  # a use-site target: ``@receiver:Mark`` or ``@receiver:[Mark]``
            probe = skip_whitespace(code, probe + 1)
            if probe < size and code[probe] == "[":
                end = closing_bracket(code, probe)
                if end is None:
                    return start
                cursor = skip_whitespace(code, end)
                continue
            match = IDENT_SEGMENT_RE.match(code, probe)
            if match is None:
                return start
            probe = skip_whitespace(code, match.end())
        while probe < size and code[probe] == ".":  # a qualified annotation name: ``@Mark.Inner`` or ``@Mark . Inner``
            match = IDENT_SEGMENT_RE.match(code, skip_whitespace(code, probe + 1))
            if match is None:
                return start
            probe = skip_whitespace(code, match.end())
        if probe < size and code[probe] == "(":
            end = closing_bracket(code, probe)
            if end is None:
                return start
            probe = skip_whitespace(code, end)
        cursor = probe
    return cursor


def identifier_at(code, index):
    """``(name, end)`` of the identifier — plain or backtick-quoted — starting at *index*; the name is
    ``None`` when there is no identifier there or it is a hard keyword (the ``interface`` of
    ``fun interface Callback``); *end* is just past the token that was looked at."""
    match = IDENT_SEGMENT_RE.match(code, index)
    if not match:
        return None, index
    text = match.group()
    name = text.strip("`")
    if "`" not in text and name in HARD_KEYWORDS:
        return None, match.end()
    return name, match.end()


def declaration_name(code, index, keyword):
    """The name declared by the ``fun`` / ``val`` / ``var`` / ``class`` / ``interface`` / ``object`` /
    ``typealias`` keyword at *index*, as ``(name, end)`` with *end* just past the name.

    ``fun`` / ``val`` / ``var`` may carry a ``<...>`` type-parameter list — balanced, possibly nested
    (``fun <T : Comparable<T>> foldDeep``) — and a receiver type in front of the name: plain, qualified,
    generic, nullable, annotated (``fun <T> @Mark List<T>.foldDeep()``, ``fun @Mark("x") String.f()``,
    ``fun @receiver:Mark String.g()``) or a parenthesised function type (``fun String?.safe()``,
    ``val <T> List<T>.second``, ``fun ((Int) -> Unit).invokeTwice()``); the name is the last segment.
    ``class`` / ``interface`` / ``object`` / ``typealias`` take a single identifier. ``(None, end)`` when the
    keyword is not followed by
    a name — ``fun interface`` names the interface (seen at its own keyword), ``object : Runnable { }`` and
    ``Foo::class`` name nothing — or when a type list, an annotation or a receiver cannot be balanced: no
    name is invented.
    """
    size = len(code)
    before = skip_whitespace_back(code, index)
    if keyword == "class" and before >= 2 and code[before - 2:before] == "::":
        return None, index + len("class")
    cursor = skip_whitespace(code, index + len(keyword))
    if keyword in ("fun", "val", "var") and cursor < size and code[cursor] == "<":
        cursor = skip_type_arguments(code, cursor)
        if cursor is None:
            return None, size
        cursor = skip_whitespace(code, cursor)
    if keyword not in ("fun", "val", "var"):
        return identifier_at(code, cursor)
    name = None
    while cursor < size:
        if code[cursor] == "@":  # annotations on the receiver type: a receiver part, never the name
            after = skip_annotations(code, cursor)
            if after == cursor:
                return None, cursor
            cursor, name = after, None
            continue
        if code[cursor] == "(":  # a parenthesised (function) type: a receiver part, never the name
            end = closing_bracket(code, cursor)
            if end is None:
                return None, size
            cursor, name = end, None
        else:
            name, cursor = identifier_at(code, cursor)
            if name is None:
                return None, cursor
        cursor = skip_whitespace(code, cursor)
        if cursor < size and code[cursor] == "<":  # ``List<T>.``: a generic receiver part
            end = skip_type_arguments(code, cursor)
            if end is None:
                return None, size
            cursor, name = skip_whitespace(code, end), None
        if cursor < size and code[cursor] == "?":  # ``String?.``: a nullable receiver part
            cursor, name = skip_whitespace(code, cursor + 1), None
        if cursor >= size or code[cursor] != ".":
            return name, cursor
        cursor = skip_whitespace(code, cursor + 1)
    return None, cursor


def top_level_symbols(body):
    """Names declared at the top level of a stripped Kotlin body: functions (also generic and extension
    ones), properties, classes / interfaces / objects and type aliases. Only the text outside every bracket
    group is scanned, so declarations nested in a brace block (class members, local functions, lambdas) or
    in a parameter list are never top-level and never count."""
    names = set()
    index, size, depth = 0, len(body), 0
    while index < size:
        char = body[index]
        if char in BRACKETS:  # a bracket group
            end = closing_bracket(body, index) if depth == 0 else None
            if end is not None:  # nothing inside a group opened at depth 0 is top-level: skip it whole
                index = end
                continue
            depth, index = depth + 1, index + 1  # unbalanced: keep counting, the scan stays inside the group
            continue
        if char in BRACKETS.values():
            depth, index = max(depth - 1, 0), index + 1
            continue
        if char == "`":  # a backtick-quoted identifier is one token, never a keyword
            close = body.find("`", index + 1)
            if 0 <= close and "\n" not in body[index:close]:
                index = close + 1
                continue
        token = IDENTIFIER_RE.match(body, index)
        if token:
            if depth == 0 and token.group() in DECLARATION_KEYWORDS and body[max(index - 2, 0):index] != "::":
                name, _ = declaration_name(body, index, token.group())
                if name:
                    names.add(name)
            index = token.end()
            continue
        index += 1
    return names


def split_qualified(path, declared=(), symbols=None):
    """Split ``a.b.C.d`` into package ``a.b`` and symbol ``C.d``.

    The longest prefix of *path* that is a package really declared in the source tree (*declared*) owns the
    reference — even when a later package segment is upper-case (``core.ical.Sub.Util``) — and the next
    segment is the top-level symbol it names: an upper-case or ``*`` segment always, a lower-case one
    (``core.ical.fold``, ``core.ical.marker.length``) only when *symbols* (package -> top-level names
    declared there) confirms it. A lower-case tail nobody declared is an undeclared package, which stays a
    whole package reference so that an unregistered package still fails closed instead of silently becoming
    a symbol. When no declared package is a prefix at all, the first upper-case or ``*`` segment starts the
    symbol and an all-lower-case path is a whole package.
    """
    parts = path.split(".")
    owner = 0
    for index in range(len(parts), 0, -1):
        if ".".join(parts[:index]) in declared:
            owner = index
            break
    if not owner:
        index = 0
        while index < len(parts) and parts[index] != "*" and not parts[index][:1].isupper():
            index += 1
        if index < len(parts):
            return ".".join(parts[:index]), ".".join(parts[index:])
        return path, ""
    if owner == len(parts):
        return path, ""  # a package that is really declared is never mistaken for a symbol
    first = parts[owner]
    package = ".".join(parts[:owner])
    if first == "*" or first[:1].isupper() or (symbols is not None and first in symbols.get(package, ())):
        return package, ".".join(parts[owner:])
    return path, ""


def node_of(package):
    """Map a package name to its graph node, or ``None`` when it is outside the application prefix."""
    parts = package.split(".")
    if parts[:3] != ROOT_PACKAGE.split("."):
        return None
    rest = parts[3:]
    if not rest:
        return "app.root"
    if rest[0] == "core":
        if len(rest) == 1:
            return "core"
        if len(rest) >= 3 and f"core.{rest[1]}" in DETAILED_PACKAGES:
            return f"core.{rest[1]}.{rest[2]}"
        return f"core.{rest[1]}"
    return f"app.{rest[0]}"


def is_android(path):
    return path == "android" or path.startswith("android.") or path == "androidx" or path.startswith("androidx.")


# --------------------------------------------------------------------------- scanning


def record_import(source, imported, alias, line):
    """Remember the imports that matter for the ratchets: runCatching and the exception types, each with the
    name it brings into the file — the alias, or the last segment of an import that is not renamed. The
    AppGraph locator may not be aliased nor imported member-wise at all: both are fail-closed violations that
    no baseline can allow, recorded on the file.

    The name ``CancellationException`` vouches for a cancellation guard only while it denotes the real class.
    An import that binds some other class to it — ``import foo.Bar.CancellationException`` or
    ``import x.Y as CancellationException`` — takes it out of the file's cancellation types and is recorded
    as a violation; an alias of anything but the real class is never a cancellation type. The broad and the
    supertype names (``Exception`` / ``Throwable`` / ``IllegalStateException`` …) are never taken out: an
    import that rebinds one of them to something narrower can only make the guard count too much, never
    too little."""
    if imported == APP_GRAPH_NAME and alias:
        source.app_graph_import_violations.append(
            f"AppGraph 禁止导入别名: {source.path}:{line}（import {imported} as {alias}）"
        )
    elif imported.startswith(APP_GRAPH_NAME + "."):
        source.app_graph_import_violations.append(f"AppGraph 禁止成员导入: {source.path}:{line}（import {imported}）")
    simple = imported.rsplit(".", 1)[-1]
    bound = alias or (simple if simple != imported else "")
    if not bound:
        return
    if imported in IGNORED_EXCEPTION_TYPES:
        source.ignored_types.add(bound)
    if imported in CANCELLATION_SUPERTYPES:
        source.cancellation_supertypes.add(bound)
    if imported in CANCELLATION_EXCEPTION_FQNS:
        source.cancellation_types.add(bound)
    elif bound == CANCELLATION_EXCEPTION:
        source.cancellation_types.discard(CANCELLATION_EXCEPTION)
        source.cancellation_shadows.append(
            f"CancellationException 名称被 import 绑定到非取消类型（不得作为取消守卫）: {source.path}:{line}"
            f"（import {imported}{' as ' + alias if alias else ''}）"
        )
    if imported in ESCAPE_FUNCTION_FQNS and alias:
        source.escape_aliases[alias] = imported.rsplit(".", 1)[-1]
    if imported == "kotlin.runCatching":
        source.run_catching_aliases.append(bound)


def scan_file(root, path, module):
    relative = path.relative_to(root).as_posix()
    try:
        text = path.read_text(encoding="utf-8")
    except UnicodeDecodeError as exc:
        raise GuardError(f"{relative}: 源码不是 UTF-8") from exc
    code = strip_kotlin(text)
    package_match = PACKAGE_RE.search(code)
    if not package_match:
        raise GuardError(f"{relative}: 缺少 package 声明")
    package = normalize_qualified(package_match.group("pkg"))
    node = node_of(package)
    if node is None or node.split(".", 1)[0] != module:
        raise GuardError(f"{relative}: package {package} 不在 :{module} 的包根下")
    source = SourceFile(relative, module, package, node, "")
    spans = [(package_match.start(), package_match.end())]
    statements = set()  # offsets of the ``import`` keywords that opened a parsed statement
    # In Kotlin grammar, import directives live strictly before the first depth-0 top-level declaration and at depth 0.
    first_decl = len(code)
    for decl_match in re.finditer(rf"(?<![\w`.])(?:{'|'.join(sorted(DECLARATION_KEYWORDS))})(?![\w`])", code):
        if not inside_backtick(code, decl_match.start(), decl_match.end()) and bracket_depth(code, decl_match.start()) == 0:
            first_decl = decl_match.start()
            break
    for match in IMPORT_RE.finditer(code):
        if bracket_depth(code, match.start()) != 0:
            continue
        line = line_of(code, match.start())
        imported = normalize_qualified(match.group("path"))
        alias = (match.group("alias") or "").strip("`")
        after_import = skip_whitespace(code, match.end())
        if not alias and re.match(r"as(?:\s+|(?=`))", code[after_import:]):
            raise GuardError(f"{relative}:{line_of(code, after_import)}: import 语句不是「import 路径 [as 别名]」规范形式")
        statements.add(code.index("import", match.start()))
        source.imports.append(Import(line, imported, alias))
        source.raw_refs.append(RawReference(line, imported, "import"))
        spans.append((match.start(), match.end()))
        record_import(source, imported, alias, line)
        if module == "core" and is_android(imported):
            source.android.append(f"{relative}:{line} (import {imported})")
    source.body = blank_spans(code, spans)
    # Fail closed: an ``import`` directive in the file header (depth 0, before any top-level declaration) that is
    # not ``import path [as alias]`` could hide an alias. Once top-level declarations begin (or inside ``if (c)`` /
    # ``else`` / ``=`` expressions), soft-keyword uses like ``fun f(c: Boolean) = if (c)\nimport plusValue 2`` are
    # regular Kotlin expressions, not import directives.
    for match in IMPORT_KEYWORD_RE.finditer(source.body):
        pos = match.start()
        if pos >= first_decl or inside_backtick(source.body, pos):
            continue
        line_start = source.body.rfind("\n", 0, pos) + 1
        before = source.body[line_start:pos].lstrip(" \t")
        if before and not before.endswith(";"):
            continue
        prev_idx = skip_whitespace_back(source.body, pos)
        if prev_idx > 0 and (
            source.body[prev_idx - 1] in ("=", "(", "[", ",", ":", "+", "-", "*", "/", "%", "&", "|", "<", ">")
            or keyword_at(source.body, prev_idx - len("else"), "else")
        ):
            continue
        after_kw = skip_whitespace(source.body, match.end())
        if not IDENT_SEGMENT_RE.match(source.body, after_kw):
            continue
        if bracket_depth(source.body, pos) == 0:
            raise GuardError(f"{relative}:{line_of(source.body, pos)}: import 语句不是「import 路径 [as 别名]」规范形式")
    if module == "core":
        for match in ANDROID_CODE_RE.finditer(source.body):
            source.android.append(f"{relative}:{line_of(source.body, match.start())} (全限定名 {match.group().strip()})")
    for match in QUALIFIED_RE.finditer(source.body):
        if inside_backtick(source.body, match.start(), match.end()):
            continue
        qualified = normalize_qualified(match.group())
        source.raw_refs.append(RawReference(line_of(source.body, match.start()), qualified, "qualified"))
    if path.suffix == ".kt":
        source.symbols = top_level_symbols(source.body)
        declared_types = set()
        for match in re.finditer(r"(?<![\w`])(?:class|interface|object|typealias)(?![\w`])", source.body):
            if inside_backtick(source.body, match.start(), match.end()):
                continue
            decl_name, _ = declaration_name(source.body, match.start(), match.group())
            if decl_name:
                declared_types.add(decl_name)
        for fun_match in re.finditer(r"(?<![\w`])fun(?![\w`])", source.body):
            if inside_backtick(source.body, fun_match.start(), fun_match.end()):
                continue
            lt = skip_whitespace(source.body, fun_match.end())
            if lt >= len(source.body) or source.body[lt] != "<":
                continue
            end_tp = skip_type_arguments(source.body, lt)
            if end_tp is None:
                continue
            for param_spec in split_top_level_commas(source.body[lt + 1:end_tp - 1]):
                declared_name = reified_type_parameter_name(param_spec)
                if declared_name:
                    declared_types.add(declared_name)
    else:  # Java sources are not scanned for declarations: the class keyword is enough for this one name
        declared_types = {
            match.group(1).strip("`")
            for match in re.finditer(rf"(?<![\w.])class\s+({IDENT_SEGMENT})", source.body)
        }
    for shadowed_name in sorted(source.cancellation_types & declared_types):
        # Any ``class`` / ``interface`` / ``object`` / ``typealias`` in this file matching a cancellation type
        # (including an imported alias such as ``Cancel``) shadows that name inside the file.
        source.cancellation_types.discard(shadowed_name)
        source.cancellation_shadows.append(
            f"{shadowed_name} 名称被本文件的声明遮蔽（不得作为取消守卫）: {relative}"
        )
    return source


def scan_sources(root):
    files = []
    for module, relative in SOURCE_SETS.items():
        base = root / relative
        if not base.is_dir():
            raise GuardError(f"{base}: 缺少源码目录")
        for path in sorted(base.rglob("*")):
            if path.is_file() and path.suffix in SOURCE_SUFFIXES:
                files.append(scan_file(root, path, module))
    # Lower-case top-level symbols can only be attributed once every declared package and symbol is known.
    declared = {source.package for source in files}
    symbols = {}
    for source in files:
        symbols.setdefault(source.package, set()).update(source.symbols)
    for source in files:
        for raw in source.raw_refs:
            package, symbol = split_qualified(raw.path, declared, symbols)
            source.refs.append(Reference(raw.line, package, symbol, raw.kind))
    return files


def build_graph(files):
    graph = Graph()
    for source in files:
        graph.nodes.add(source.node)
        graph.examples.setdefault(source.node, source.path)
    for source in files:
        for ref in source.refs:
            target = node_of(ref.package)
            if target is None or target == source.node:
                continue  # external library, or a reference inside the same node
            if ref.package == ROOT_PACKAGE and ref.symbol.split(".")[0] in GENERATED_ROOT_SYMBOLS:
                continue
            # A package that is only referenced (no sources of its own yet) is still a graph node.
            graph.nodes.add(target)
            graph.examples.setdefault(target, source.path)
            evidence = Evidence(source.path, ref.line, ref.symbol or "*", ref.kind)
            graph.edges.setdefault((source.node, target), []).append(evidence)
    return graph


def tarjan_scc(graph):
    """Iterative Tarjan; returns strongly connected components as sets of nodes."""
    adjacency = {node: sorted(targets) for node, targets in successors(graph).items()}
    index, low, on_stack, stack = {}, {}, set(), []
    counter = 0
    components = []
    for root in sorted(graph.nodes):
        if root in index:
            continue
        index[root] = low[root] = counter
        counter += 1
        stack.append(root)
        on_stack.add(root)
        work = [(root, iter(adjacency[root]))]
        while work:
            node, edges = work[-1]
            descended = False
            for nxt in edges:
                if nxt not in index:
                    index[nxt] = low[nxt] = counter
                    counter += 1
                    stack.append(nxt)
                    on_stack.add(nxt)
                    work.append((nxt, iter(adjacency[nxt])))
                    descended = True
                    break
                if nxt in on_stack:
                    low[node] = min(low[node], index[nxt])
            if not descended:
                work.pop()
                if work:
                    parent = work[-1][0]
                    low[parent] = min(low[parent], low[node])
                if low[node] == index[node]:
                    component = set()
                    while True:
                        member = stack.pop()
                        on_stack.discard(member)
                        component.add(member)
                        if member == node:
                            break
                    components.append(component)
    return components


def successors(graph):
    result = {node: set() for node in graph.nodes}
    for source, target in graph.edges:
        result.setdefault(source, set()).add(target)
        result.setdefault(target, set())
    return result


def cycle_path(graph, component, adjacency):
    """Return one cycle ``[a, b, ..., a]`` inside *component* for evidence output."""
    start = min(component)
    stack = [(start, [start])]
    seen = {start}
    while stack:
        node, path = stack.pop()
        for nxt in sorted((target for target in adjacency[node] if target in component), reverse=True):
            if nxt == start:
                return path + [start]
            if nxt not in seen:
                seen.add(nxt)
                stack.append((nxt, path + [nxt]))
    return [start, start]


def describe_evidence(evidence, limit=3):
    shown = [f"{item.path}:{item.line} ({item.kind} {item.symbol})" for item in evidence[:limit]]
    more = f"，共 {len(evidence)} 处" if len(evidence) > limit else ""
    return "，".join(shown) + more


# --------------------------------------------------------------------------- counting


def bracket_depth(code, index):
    """Nesting depth of all bracket kinds put together at *index* (ignoring brackets inside backticks)."""
    clean = re.sub(r"`[^`\n]*`", "", code[:index])
    return sum(clean.count(opener) for opener in BRACKETS) - sum(
        clean.count(closer) for closer in BRACKETS.values()
    )


def split_top_level_commas(text):
    """Split a type-parameter list body on commas at top-level depth (skipping nested brackets, ``<…>`` and backticks)."""
    parts, start, angle, index, size = [], 0, 0, 0, len(text)
    while index < size:
        char = text[index]
        if char == "`":
            end_bt = text.find("`", index + 1)
            index = end_bt + 1 if end_bt != -1 and "\n" not in text[index + 1:end_bt] else index + 1
            continue
        if char in BRACKETS:
            end = closing_bracket(text, index)
            index = end if end is not None else index + 1
            continue
        if char == "<":
            angle += 1
        elif char == ">":
            angle = max(angle - 1, 0)
        elif char == "," and angle == 0:
            parts.append(text[start:index])
            start = index + 1
        index += 1
    parts.append(text[start:])
    return parts


def reified_type_parameter_name(param_spec):
    """Declared parameter name when *param_spec* inside ``fun <…>`` carries ``reified``; ``None`` otherwise."""
    cursor = skip_whitespace(param_spec, 0)
    size = len(param_spec)
    saw_reified = False
    while cursor < size:
        nxt = skip_annotations(param_spec, cursor)
        if nxt != cursor:
            cursor = nxt
            continue
        if any(
            param_spec.startswith(kw, cursor)
            and (cursor + len(kw) == size or not (param_spec[cursor + len(kw)].isalnum() or param_spec[cursor + len(kw)] == "_"))
            for kw in ("reified",)
        ):
            saw_reified = True
            cursor = skip_whitespace(param_spec, cursor + len("reified"))
            continue
        for kw in ("in", "out"):
            if param_spec.startswith(kw, cursor) and (
                cursor + len(kw) == size or not (param_spec[cursor + len(kw)].isalnum() or param_spec[cursor + len(kw)] == "_")
            ):
                cursor = skip_whitespace(param_spec, cursor + len(kw))
                break
        else:
            break
        continue
    if not saw_reified:
        return None
    ident = IDENT_SEGMENT_RE.match(param_spec, cursor)
    return ident.group().strip("`") if ident else None


def is_app_graph_declaration(source, code, match):
    """The ``object AppGraph`` declaration in AppGraph.kt itself: the one occurrence that is not a use."""
    if source.path != APP_GRAPH_DECLARATION_FILE or source.package != APP_GRAPH_PACKAGE:
        return False
    if not keyword_at(code, skip_whitespace_back(code, match.start()) - len("object"), "object"):
        return False
    return bracket_depth(code, match.start()) == 0


def occurrence_snippet(code, match):
    """The rest of the line from the occurrence on, collapsed and cut short, for a violation message."""
    end = code.find("\n", match.end())
    return re.sub(r"\s+", " ", code[match.start(): end if end >= 0 else len(code)]).strip()[:60]


def app_graph_references(source):
    """``(count, violations)`` for the AppGraph locator in the stripped body of *source*.

    Fail-closed: the only tolerated form is a direct member access — ``AppGraph.<m>``, ``AppGraph?.<m>`` or
    ``AppGraph::<m>`` whose member is not a scope-escaping function — and each one counts once towards the
    per-file ratchet. Every other occurrence of the name (bare, backtick-quoted or qualified: an alias, an
    assignment, an argument, a type, ``!!``, a ``KClass`` reference) is a violation that no baseline can
    allow: it would hand the locator on under a name a lexical guard cannot follow, so it is rejected where
    it is written instead of being traced. A string template that interpolates the whole object —
    ``"$AppGraph"``, a raw string holding only ``$AppGraph``, ``"${AppGraph}"`` — hands it to ``toString()``
    and is that bare
    escape too, whatever follows the literal: the quotes are blank, so ``"$AppGraph".length`` must never be
    read as ``AppGraph.length``. The ``$`` / ``${`` of the template survive stripping and mark the occurrence;
    a member access inside a template (``"${AppGraph.events}"``) counts like any other. The ``object
    AppGraph`` declaration itself is not a use."""
    code = source.body
    count, violations = 0, []
    for match in APP_GRAPH_TOKEN_RE.finditer(code):
        if inside_backtick(code, match.start(), match.end()):
            continue
        if is_app_graph_declaration(source, code, match):
            continue
        location = f"{source.path}:{line_of(code, match.start())}"
        start, end = match.start(), match.end()
        interpolated = start > 0 and code[start - 1] == "$"  # ``$AppGraph``
        braced = code[max(start - 2, 0):start] == "${" and code[end:end + 1] == "}"  # ``${AppGraph}``
        if interpolated or braced:
            violations.append(
                f"AppGraph 禁止字符串模板整体插值（$AppGraph / ${{AppGraph}} 即 toString() 逃逸）: {location}"
                f"（{occurrence_snippet(code, match)}）"
            )
            continue
        access = MEMBER_ACCESS_RE.match(code, match.end())
        member = access.group("member").strip("`") if access else ""
        if not member or member in HARD_KEYWORDS:
            violations.append(
                f"AppGraph 仅允许直接成员访问 AppGraph.<成员>（禁止别名/赋值/传参/逃逸）: {location}"
                f"（{occurrence_snippet(code, match)}）"
            )
        elif member in ESCAPE_FUNCTIONS or member in source.escape_aliases:
            violations.append(f"AppGraph 禁止作用域逃逸函数 .{member}: {location}")
        else:
            count += 1
    return count, violations


def is_bare_identifier(name):
    """True when *name* can legally stand unbackticked as a Kotlin identifier (neither punctuation nor hard keyword)."""
    return IDENTIFIER_RE.fullmatch(name) is not None and name not in HARD_KEYWORDS


def run_catching_pattern(aliases=()):
    """``runCatching`` plus every name it was imported under (``import kotlin.runCatching as X``), matched in
    both plain and backtick-quoted spellings starting at the opening token boundary."""
    plain, quoted = [], []
    for name in {"runCatching", *aliases}:
        quoted.append(re.escape(name))
        if is_bare_identifier(name):
            plain.append(re.escape(name))
    alternatives = [rf"(?<![\w`])`(?:{'|'.join(sorted(quoted, key=len, reverse=True))})`(?![\w`])"]
    if plain:
        alternatives.append(rf"(?<![\w`])(?:{'|'.join(sorted(plain, key=len, reverse=True))})(?![\w`])")
    return re.compile("|".join(alternatives))


def is_label_or_annotation_non_call(code, start):
    """True when ``@`` right before *start* is a plain jump/this/super label (``return@runCatching``) or bare
    annotation (``@runCatching``), as opposed to an expression label opening a call (``跳过@runCatching { … }``
    or backtick-quoted `` `return`@runCatching { … } ``)."""
    if start == 0 or code[start - 1] != "@":
        return False
    prefix = re.search(r"([^\W\d]\w*|`[^`\n]+`)[ \t]*$", code[:start - 1])
    if prefix is None:
        return True
    token = prefix.group(1)
    if token.startswith("`"):
        return False
    return token in ("return", "break", "continue", "this", "super")


def find_run_catching_calls(code, aliases=()):
    """Matches of real ``runCatching`` (or aliased) calls in *code*, excluding jump labels and annotations."""
    return [
        match
        for match in run_catching_pattern(aliases).finditer(code)
        if not inside_backtick(code, match.start(), match.end())
        and not is_label_or_annotation_non_call(code, match.start())
    ]


def lambda_argument(code, index):
    """``(text, end)`` of the lambda a chained ``onSuccess`` / ``onFailure`` call receives at *index*: its
    trailing ``{ ... }``, or a ``({ ... })`` argument holding nothing but that lambda; ``None`` otherwise."""
    cursor = skip_whitespace(code, index)
    block = brace_block(code, cursor)
    if block:
        return block
    if cursor < len(code) and code[cursor] == "(":
        end = closing_bracket(code, cursor)
        if end is not None:
            block = brace_block(code, skip_whitespace(code, cursor + 1))
            if block and skip_whitespace(code, block[1]) == end - 1:
                return block[0], end  # past the ``)``: the next link of the chain follows it
    return None


def top_level_arrows(text):
    """Offsets of every ``->`` outside any bracket group of *text*, or ``None`` when a group is unbalanced."""
    arrows, index, size = [], 0, len(text)
    while index < size:
        char = text[index]
        if char == "`":
            end_bt = text.find("`", index + 1)
            index = end_bt + 1 if end_bt != -1 and "\n" not in text[index + 1:end_bt] else index + 1
            continue
        if char in BRACKETS:
            end = closing_bracket(text, index)
            if end is None:
                return None
            index = end
        elif text.startswith("->", index):
            arrows.append(index)
            index += 2
        else:
            index += 1
    return arrows


def split_lambda_parameter(text):
    """``(parameter, body)`` of a lambda whose braces hold *text*: the implicit ``it`` when there is no
    top-level ``->``, otherwise the canonical single parameter in front of the first one — ``p``, ``(p)`` or
    ``(p: Type)``, the name optionally backtick-quoted — and whatever follows the arrow. ``None`` when the
    parameter is written in any other way (typed without parentheses, destructured, annotated, a function
    type) or a second top-level ``->`` is left over: fail closed."""
    arrows = top_level_arrows(text)
    if arrows is None:
        return None
    if not arrows:
        return "it", text
    if len(arrows) > 1:
        return None
    match = LAMBDA_PARAMETER_RE.fullmatch(text[: arrows[0]].strip())
    if match is None:
        return None
    return (match.group("bare") or match.group("paren")).strip("`"), text[arrows[0] + 2:]


def cancellation_type_re(cancellation_types):
    """Alternation matching every spelling of CancellationException that counts in the file: the real class by
    its full name, or one of the simple names that denote it there. Names that are only valid in backticks
    (such as `` `Decoy?` ``) require backticks so ``e is Decoy?`` can never match an alias named ``Decoy?``."""
    alternatives = [re.escape(name) for name in sorted(CANCELLATION_EXCEPTION_FQNS, key=len, reverse=True)]
    if cancellation_types:
        ordered = sorted(cancellation_types, key=len, reverse=True)
        quoted = "|".join(rf"`{re.escape(name)}`" for name in ordered)
        alternatives.append(rf"(?<![\w.`])(?:{quoted})(?![\w`])")
        plain = [re.escape(name) for name in ordered if is_bare_identifier(name)]
        if plain:
            alternatives.append(rf"(?<![\w.`])(?:{'|'.join(plain)})(?![\w`])")
    return rf"(?:{'|'.join(alternatives)})"


def ends_statement(tail, in_if=False):
    """True when *tail* — what follows a guard statement inside a lambda — closes that statement instead of
    continuing it: ``;`` terminates the statement unless followed by ``else`` on an ``if`` guard; otherwise a
    line break is required and the next non-blank token must not continue the expression."""
    rest = tail.lstrip(" \t")
    if rest.startswith(";"):
        after_semi = rest[1:].lstrip()
        if in_if and re.match(r"else(?![\w`])", after_semi):
            return False
        return True
    if rest and not rest.startswith("\n"):
        return False
    rest = rest.lstrip()
    return not EXPRESSION_CONTINUATION_RE.match(rest)


def throw_pattern(param):
    """``throw`` followed by exactly the parameter, as two tokens: a name that is only legal in backticks
    (such as `` `e!!` `` or hard keyword `` `this` ``) matches only in backticks."""
    if is_bare_identifier(param):
        return rf"throw(?:\s+{re.escape(param)}(?![\w`])|\s*`{re.escape(param)}`)"
    return rf"throw\s*`{re.escape(param)}`"


def rethrow_only(body, param):
    """True when *body* is nothing but ``throw <param>`` — blanks and semicolons around it (the text of a
    catch block or of an ``if``'s braces). Stripping the blanks first and comparing with ``throw<param>``
    would read the identifier ``throwe`` as the rethrow ``throw e``."""
    return re.fullmatch(rf"[\s;]*{throw_pattern(param)}[\s;]*", body) is not None


def on_failure_rethrows(text, cancellation_types=frozenset({CANCELLATION_EXCEPTION})):
    """True when the ``onFailure`` lambda whose braces hold *text* is the canonical cancellation guard: its
    first statement, for its own parameter ``p``, is exactly ``throw p``,
    ``if (p is CancellationException) throw p`` or ``if (p is CancellationException) { throw p }``, each
    followed by nothing but the end of the statement (``ends_statement``).

    Anything else is unguarded: a ``return@onFailure`` or logging first, a compound or negated condition,
    an ``else`` or another suffix on the same expression — or on the next line — extra statements inside the
    braces, or a parameter not written in the canonical form."""
    split = split_lambda_parameter(text)
    if split is None:
        return False
    param, body = split
    reference = rf"(?:`{re.escape(param)}`|{re.escape(param)}(?![\w`]))" if is_bare_identifier(param) else rf"`{re.escape(param)}`"
    thrown = re.compile(throw_pattern(param))
    condition = rf"if\s*\(\s*{reference}\s+is\s+{cancellation_type_re(cancellation_types)}\s*\)\s*"
    first = body.lstrip()
    statement = thrown.match(first)
    if statement and ends_statement(first[statement.end():]):
        return True
    check = re.match(condition, first)
    if check is None:
        return False
    rest = first[check.end():]
    statement = thrown.match(rest)
    if statement and ends_statement(rest[statement.end():], in_if=True):
        return True
    block = brace_block(rest, 0)
    return (
        block is not None
        and rethrow_only(block[0], param)
        and ends_statement(rest[block[1]:], in_if=True)
    )


def run_catching_guarded(code, start, cancellation_types=frozenset({CANCELLATION_EXCEPTION})):
    """True when the runCatching chain starting at *start* is one of the two canonical cancellation guards.

    1. ``runCatching { … }`` followed — over plain ``.`` links, through zero or more ``.onSuccess { … }`` /
       ``.onSuccess({ … })`` steps — by ``.onFailure { p -> <guard> … }`` / ``.onFailure({ … })`` whose first
       statement is the guard (``on_failure_rethrows``);
    2. the same chain ending in ``.getOrThrow()`` or ``.throwOnFailure()``.

    Fail-closed: the block must be a trailing ``{ … }``; a ``?.`` link, any other member (``let``,
    ``recover``, ``recoverCatching``, ``map``, ``also``, ``getOrNull``, ``isFailure`` …) or the plain end of
    the chain leaves it unguarded. Nothing that follows a guarding ``.onFailure`` or ``.getOrThrow()`` can
    catch what it throws, so the chain is not read any further."""
    name = IDENT_SEGMENT_RE.match(code, start)
    block = brace_block(code, skip_whitespace(code, name.end())) if name else None
    if block is None:
        return False
    cursor = block[1]
    while True:
        cursor = skip_whitespace(code, cursor)
        if cursor >= len(code) or code[cursor] != ".":  # ``?.``, ``;``, a new statement, the end: unguarded
            return False
        member = IDENT_SEGMENT_RE.match(code, skip_whitespace(code, cursor + 1))
        if member is None:
            return False
        name = member.group().strip("`")
        if name in ("getOrThrow", "throwOnFailure"):
            return EMPTY_CALL_RE.match(code, member.end()) is not None
        if name not in ("onSuccess", "onFailure"):
            return False
        argument = lambda_argument(code, member.end())
        if argument is None:
            return False
        if name == "onFailure":
            return on_failure_rethrows(argument[0], cancellation_types)
        cursor = argument[1]


def run_catching_guards(code, aliases=(), cancellation_types=frozenset({CANCELLATION_EXCEPTION})):
    """For every runCatching site in *code*, in source order, whether its chain is a canonical cancellation guard."""
    return [
        run_catching_guarded(code, match.start(), cancellation_types)
        for match in find_run_catching_calls(code, aliases)
    ]


def parse_catch_parameter(head):
    """``(name, normalised type)`` of the ``name: Type`` parameter inside a ``catch ( … )`` head — the head may
    break over several lines, end with a trailing comma and carry annotations in front of the name; the name
    may be backtick-quoted and the type qualified and backtick-quoted (``kotlin.`Throwable```). ``(None,
    reason)`` for anything else, so the callers fail closed instead of looking past it."""
    text = head.strip()
    if text.endswith(","):
        text = text[:-1].rstrip()
    match = CATCH_PARAMETER_RE.fullmatch(CATCH_ANNOTATIONS_RE.sub("", text))
    if match is None:
        return None, f"无法解析 catch 参数「{re.sub(r'\s+', ' ', head.strip())}」"
    return match.group("name").strip("`"), normalize_qualified(match.group("type"))


def catch_at(code, start):
    """The ``catch`` clause whose keyword is at *start*. The ``( … )`` head is taken with balanced
    parentheses; a head that is not one closed ``( name: Type )`` list, or a missing / unbalanced block,
    comes back with ``error`` set."""
    line = line_of(code, start)
    cursor = skip_whitespace(code, start + len("catch"))
    end = closing_bracket(code, cursor) if cursor < len(code) and code[cursor] == "(" else None
    if end is None:
        return CatchClause(start, line, "", "", "", "缺少成对的 (…) 参数表")
    name, type_name = parse_catch_parameter(code[cursor + 1:end - 1])
    if name is None:
        return CatchClause(start, line, "", "", "", type_name)
    block = brace_block(code, skip_whitespace(code, end))
    if block is None:
        return CatchClause(start, line, name, type_name, "", "缺少成对的 { … } 代码块")
    return CatchClause(start, line, name, type_name, block[0], "")


def inside_backtick(code, start, end=None):
    """True when the range ``[start, end)`` sits strictly inside a backtick-quoted identifier (e.g. ``AppGraph``
    inside `` `uses AppGraph here` ``) rather than spanning the whole backtick token or living outside backticks."""
    if end is None:
        end = start + 1
    for match in re.finditer(r"`[^`\n]+`", code):
        bt_start, bt_end = match.span()
        if bt_start >= end:
            break
        if bt_start <= start and end <= bt_end and (bt_start, bt_end) != (start, end):
            return True
    return False


def in_try_chain(code, clause_start):
    """True when *clause_start* follows a ``try { … }`` chain of sibling brace blocks (ignoring calls like
    ``if (true) {}\ncatch()`` whose preceding block is not ``try``)."""
    cursor = clause_start
    while True:
        before = skip_whitespace_back(code, cursor)
        if before == 0 or code[before - 1] != "}":
            return False
        block_open = matching_open_bracket(code, before - 1)
        if block_open is None:
            return False
        head = skip_whitespace_back(code, block_open)
        if head == 0:
            return False
        if code[head - 1] != ")":
            return keyword_at(code, head - len("try"), "try")
        paren_open = matching_open_bracket(code, head - 1)
        if paren_open is None:
            return False
        keyword = skip_whitespace_back(code, paren_open) - len("catch")
        if not keyword_at(code, keyword, "catch"):
            return False
        cursor = keyword


def catch_clauses(code):
    """Every ``catch`` clause of *code* in source order. ``catch`` is a soft keyword, so only occurrences
    anchored to a ``try { … }`` block chain open a clause (ignoring ``fun catch()`` and ``if (true) {}\ncatch()``)."""
    return [
        catch_at(code, match.start())
        for match in CATCH_KEYWORD_RE.finditer(code)
        if not inside_backtick(code, match.start(), match.end()) and in_try_chain(code, match.start())
    ]


def preceding_catch_clauses(code, clause_start):
    """``(clauses, error)``: the sibling ``catch`` clauses that precede the one whose keyword is at
    *clause_start* on the same ``try``, oldest first.

    The walk follows the chain of brace blocks backwards — clause block, ``}``, ``catch (…) {``, …, down to
    the ``{`` opened by ``try`` — so a ``try / catch`` nested inside an earlier clause body is skipped over
    and never passes for a sibling. Fail-closed: whatever the walk cannot parse — a block that is not
    closed, a head that is not ``catch (name: Type) {``, a list not opened by ``try`` — is reported in
    *error* and never skipped over; the caller then treats the clause as unguarded."""
    clauses = []
    cursor = clause_start

    def done(error):
        # The walk collects nearest first; a catch list is matched in source order, so report it that way.
        return clauses[::-1], error

    while True:
        before = skip_whitespace_back(code, cursor)
        if before == 0 or code[before - 1] != "}":
            return done("catch 子句之前不是同级代码块")
        block_open = matching_open_bracket(code, before - 1)
        if block_open is None:
            return done("catch 子句代码块的括号不平衡")
        head = skip_whitespace_back(code, block_open)
        if head == 0:
            return done("catch 子句代码块之前没有内容")
        if code[head - 1] != ")":  # not a clause head: only the ``try`` block may open the clause list
            if keyword_at(code, head - len("try"), "try"):
                return done("")
            return done("catch 子句列表不是由 try 代码块开启")
        paren_open = matching_open_bracket(code, head - 1)
        if paren_open is None:
            return done("catch 参数表的括号不平衡")
        keyword = skip_whitespace_back(code, paren_open) - len("catch")
        if not keyword_at(code, keyword, "catch"):
            return done("catch 子句代码块之前不是 catch 参数表")
        clause = catch_at(code, keyword)
        if clause.error:
            return done(f"无法解析的 catch 子句头部（{clause.error}）")
        clauses.append(clause)
        cursor = keyword


def rethrows_only(clause):
    """True when the clause's block is nothing but ``throw <its parameter>`` (whitespace and semicolons apart,
    ``throw`` and the parameter as two tokens: ``rethrow_only``)."""
    return rethrow_only(clause.body, clause.name)


def is_cancellation_type(type_name, cancellation_types):
    """True when a catch parameter type *type_name* is the real CancellationException: a simple name that
    denotes it in the file, or the class by its full name. A qualified name is never taken by its last
    segment — ``foo.Bar.CancellationException`` is a class of another package."""
    if "." in type_name:
        return type_name in CANCELLATION_EXCEPTION_FQNS
    return type_name in cancellation_types


def intercepts_cancellation(type_name, ignored_types, cancellation_types, supertypes):
    """True when a clause catching *type_name* receives a CancellationException first: it is the type itself,
    one of its ancestors (``RuntimeException`` / ``IllegalStateException``, also under an import alias) or a
    broad ``Exception`` / ``Throwable`` catch."""
    return is_cancellation_type(type_name, cancellation_types) or type_name in ignored_types or type_name in supertypes


def catch_guard(code, clause, ignored_types, cancellation_types, supertypes):
    """``(guarded, reason)`` for a ``catch (_: Exception)`` clause: the first preceding sibling clause of the
    same ``try`` — in source order, the order a catch list is matched in — that would intercept a
    CancellationException decides. It guards only when it catches exactly ``CancellationException`` (or an
    import alias) and its block is nothing but ``throw <parameter>``; a supertype intercepting first
    (whatever its block does), statements before the rethrow, ``if`` / ``when`` guards and a sibling walk
    that cannot parse every head all leave the clause unguarded."""
    siblings, error = preceding_catch_clauses(code, clause.start)
    if error:
        return False, f"无法确认同一 try 的前序子句: {error}"
    for previous in siblings:
        if not intercepts_cancellation(previous.type, ignored_types, cancellation_types, supertypes):
            continue
        if not is_cancellation_type(previous.type, cancellation_types):
            return False, f"先截获 CancellationException 的是 catch ({previous.name}: {previous.type})"
        if not rethrows_only(previous):
            return False, f"catch ({previous.name}: {previous.type}) 的代码块不是仅 throw {previous.name}"
        return True, ""
    return False, "之前没有重抛 CancellationException 的子句"


def unguarded_ignored_catches(clauses, code, ignored_types, cancellation_types, supertypes):
    """``(clause, reason)`` for every ``catch (_: Exception)`` clause of *clauses* that is not guarded by a
    canonical CancellationException rethrow of the same ``try`` (``catch_guard``)."""
    result = []
    for clause in clauses:
        if clause.error or clause.name != "_" or clause.type not in ignored_types:
            continue
        guarded, reason = catch_guard(code, clause, ignored_types, cancellation_types, supertypes)
        if not guarded:
            result.append((clause, reason))
    return result


def count_patterns(files):
    """``(counts, violations)``: the observed ratchet counts, plus the violations that no baseline can allow —
    catch heads that are not in the canonical form, AppGraph occurrences that are not direct member accesses
    (alias / member imports included) and imports / declarations that rebind the name ``CancellationException``
    to another class."""
    counts = {
        "app_graph": {"files": {}},
        "ignored_catch": {"core": {}, "app": {}},
        "run_catching": {"core": {}, "app": {}},
        "run_catching_cancellation_guarded": {"app": 0},
    }
    violations = []
    for source in files:
        clauses = catch_clauses(source.body)
        violations += [
            f"catch 子句头部无法解析（fail-closed）: {source.path}:{clause.line}（{clause.error}）"
            for clause in clauses
            if clause.error
        ]
        ignored = sum(1 for clause in clauses if not clause.error and clause.name == "_" and clause.type in source.ignored_types)
        if ignored:
            counts["ignored_catch"][source.module][source.path] = ignored
        running = len(find_run_catching_calls(source.body, source.run_catching_aliases))
        if running:
            counts["run_catching"][source.module][source.path] = running
        violations += source.app_graph_import_violations
        violations += source.cancellation_shadows
        if source.module == "app":
            graph_refs, graph_violations = app_graph_references(source)
            violations += graph_violations
            if graph_refs:
                counts["app_graph"]["files"][source.path] = graph_refs
            counts["run_catching_cancellation_guarded"]["app"] += sum(
                run_catching_guards(source.body, source.run_catching_aliases, source.cancellation_types)
            )
    return counts, violations


# --------------------------------------------------------------------------- baseline


def load_baseline(path):
    if not path.is_file():
        raise GuardError(f"{path}: 缺少架构基线文件")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise GuardError(f"{path}: 基线不是合法 JSON: {exc}") from exc
    validate_baseline(data, path)
    return data


def _require(condition, message):
    if not condition:
        raise GuardError(message)


def _check_count_map(mapping, label, path):
    _require(isinstance(mapping, dict), f"{path}: {label} 必须是对象")
    for key, value in mapping.items():
        _require(isinstance(key, str) and key, f"{path}: {label} 的键必须是文件路径")
        _require(
            isinstance(value, int) and not isinstance(value, bool) and value >= 0,
            f"{path}: {label}[{key}] 必须是非负整数",
        )


def validate_baseline(data, path):
    _require(isinstance(data, dict), f"{path}: 基线必须是 JSON 对象")
    missing = [key for key in BASELINE_SECTIONS if key not in data]
    _require(not missing, f"{path}: 基线缺少字段 {missing}")
    unknown = sorted(set(data) - set(BASELINE_KEYS))
    _require(not unknown, f"{path}: 基线含未知字段 {unknown}（拼错的键会让棘轮静默失效）")
    order = data["layer_order"]
    _require(isinstance(order, list) and order, f"{path}: layer_order 必须是非空数组")
    _require(all(isinstance(node, str) and node for node in order), f"{path}: layer_order 必须是字符串数组")
    _require(len(set(order)) == len(order), f"{path}: layer_order 存在重复节点")
    known = set(order)
    edges = data["edges"]
    _require(isinstance(edges, list), f"{path}: edges 必须是数组")
    seen_edges = set()
    for entry in edges:
        _require(isinstance(entry, dict) and set(entry) == {"from", "to", "count"}, f"{path}: edges 条目必须只含 from/to/count")
        _require(
            entry["from"] in known and entry["to"] in known,
            f"{path}: 边 {entry['from']} -> {entry['to']} 的节点未登记在 layer_order",
        )
        _require(entry["from"] != entry["to"], f"{path}: 边 {entry['from']} -> {entry['to']} 是自环")
        key = (entry["from"], entry["to"])
        _require(key not in seen_edges, f"{path}: 边 {entry['from']} -> {entry['to']} 重复")
        seen_edges.add(key)
        _require(
            isinstance(entry["count"], int) and not isinstance(entry["count"], bool) and entry["count"] >= 1,
            f"{path}: 边 {entry['from']} -> {entry['to']} 的 count 必须是正整数",
        )
    cycles = data["cycles"]
    _require(isinstance(cycles, list), f"{path}: cycles 必须是数组")
    seen_cycles = set()
    for cycle in cycles:
        _require(isinstance(cycle, list) and len(cycle) >= 2, f"{path}: cycles 条目必须是最少两个节点的数组")
        _require(all(node in known for node in cycle), f"{path}: 环 {cycle} 含未登记节点")
        key = tuple(sorted(set(cycle)))
        _require(len(key) == len(cycle), f"{path}: 环 {cycle} 含重复节点")
        _require(key not in seen_cycles, f"{path}: 环 {cycle} 重复")
        seen_cycles.add(key)
    _require(isinstance(data["app_graph"], dict) and set(data["app_graph"]) == {"files"}, f"{path}: app_graph 必须只含 files")
    _check_count_map(data["app_graph"]["files"], "app_graph.files", path)
    for section in ("ignored_catch", "run_catching"):
        value = data[section]
        _require(isinstance(value, dict) and set(value) == {"core", "app"}, f"{path}: {section} 必须只含 core/app")
        for module in ("core", "app"):
            _check_count_map(value[module], f"{section}.{module}", path)
    guarded = data["run_catching_cancellation_guarded"]
    _require(isinstance(guarded, dict) and set(guarded) == {"app"}, f"{path}: run_catching_cancellation_guarded 必须只含 app")
    _check_count_map(guarded, "run_catching_cancellation_guarded", path)


def observed_baseline(graph, files, order, comment):
    rank = {node: index for index, node in enumerate(order)}
    components = tarjan_scc(graph)
    component_of = {node: i for i, component in enumerate(components) for node in component}
    edges = []
    for (source, target), evidence in sorted(graph.edges.items()):
        if rank[source] < rank[target] or component_of[source] == component_of[target]:
            edges.append({"from": source, "to": target, "count": len(evidence)})
    cycles = sorted(sorted(component) for component in components if len(component) > 1)
    data = {"_comment": comment, "layer_order": list(order), "edges": edges, "cycles": cycles}
    data.update(count_patterns(files)[0])
    return data


def baseline_order(baseline):
    if baseline is None:
        return list(DEFAULT_LAYER_ORDER)
    return list(baseline["layer_order"])


def write_baseline(path, baseline):
    path.write_text(json.dumps(baseline, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


# --------------------------------------------------------------------------- checks


def check_graph(graph, baseline, strict_no_cycles):
    violations, notices = [], []
    order = baseline["layer_order"]
    rank = {node: index for index, node in enumerate(order)}
    for node in sorted(graph.nodes - rank.keys()):
        violations.append(
            f"未登记的包节点 {node}: {graph.examples[node]}（请在 {BASELINE_NAME} 的 layer_order 中登记其分层）"
        )
    components = tarjan_scc(graph)
    component_of = {node: i for i, component in enumerate(components) for node in component}
    component_keys = {i: frozenset(component) for i, component in enumerate(components)}
    edges = successors(graph)
    # Cycle identity is set equality: a legacy cycle may only shrink (a proper subset of its members);
    # any added member, or a cycle disjoint from the legacy ones, is new whatever its sorted name says.
    known_cycles = {frozenset(cycle) for cycle in baseline["cycles"]}
    seen_cycles, reported_cycles = set(), set()
    for component in components:
        if len(component) < 2:
            continue
        key = frozenset(component)
        seen_cycles.add(key)
        if strict_no_cycles:
            verdict = "存在环（--strict-no-cycles）"
        elif key in known_cycles:
            continue  # exactly a legacy cycle
        elif any(key < known for known in known_cycles):
            notices.append(f"遗留环已缩小为 {' <-> '.join(sorted(key))}，可收紧基线")
            continue
        else:
            verdict = "新增环"
        reported_cycles.add(key)
        path = cycle_path(graph, component, edges)
        lines = [f"{verdict}: {' -> '.join(path)}"]
        for source, target in zip(path, path[1:]):
            lines.append(f"    {source} -> {target}: {describe_evidence(graph.edges[(source, target)], 2)}")
        violations.append("\n".join(lines))
    for cycle in baseline["cycles"]:
        legacy = frozenset(cycle)
        if any(seen <= legacy for seen in seen_cycles):
            continue  # unchanged, or already reported as shrunk / strict above
        notices.append(f"遗留环已消失，可从基线移除: {' <-> '.join(cycle)}")
    known_edges = {(entry["from"], entry["to"]): entry for entry in baseline["edges"]}
    for (source, target), evidence in sorted(graph.edges.items()):
        if source not in rank or target not in rank:
            continue  # already reported as an unregistered node
        entry = known_edges.get((source, target))
        if entry is None:
            if rank[source] < rank[target]:
                violations.append(
                    f"新增逆向边 {source} -> {target}（分层只允许 {target} -> {source}）: {describe_evidence(evidence)}"
                )
            elif component_of[source] == component_of[target]:
                if component_keys[component_of[source]] not in reported_cycles:
                    # Edges of a cycle that is already reported above are listed with that cycle.
                    violations.append(f"新增环内边 {source} -> {target}: {describe_evidence(evidence)}")
        elif len(evidence) > entry["count"]:
            violations.append(
                f"遗留边 {source} -> {target} 的引用数 {len(evidence)} 超过基线 {entry['count']}: {describe_evidence(evidence)}"
            )
        elif len(evidence) < entry["count"]:
            notices.append(f"遗留边 {source} -> {target} 的引用数 {len(evidence)} 低于基线 {entry['count']}，可收紧")
        elif rank[source] > rank[target] and component_of[source] != component_of[target]:
            # Still present, but a baseline entry that is no longer reverse or cyclic is dead weight.
            notices.append(f"遗留边 {source} -> {target} 已是正向无环边，可从基线移除")
    for (source, target), entry in known_edges.items():
        if (source, target) not in graph.edges:
            notices.append(f"遗留边 {source} -> {target} 已消失（基线 {entry['count']}），可从基线移除")
    return violations, notices


def check_ratchet(label, allowed, observed):
    violations, notices = [], []
    for path, count in sorted(observed.items()):
        limit = allowed.get(path)
        if limit is None:
            violations.append(f"{label}: 新增文件 {path}（{count} 处）")
        elif count > limit:
            violations.append(f"{label}: {path} 有 {count} 处，超过基线 {limit}")
        elif count < limit:
            notices.append(f"{label}: {path} 实际 {count} 处低于基线 {limit}，可收紧")
    for path, limit in sorted(allowed.items()):
        if path not in observed:
            notices.append(f"{label}: {path} 已无引用（基线 {limit}），可从基线移除")
    return violations, notices


def check_cancellation_guards(files):
    violations = []
    for source in files:
        if source.module != "app":
            continue
        for clause, reason in unguarded_ignored_catches(
            catch_clauses(source.body),
            source.body,
            source.ignored_types,
            source.cancellation_types,
            source.cancellation_supertypes,
        ):
            violations.append(
                f"catch (_: Exception) 缺少前置的 CancellationException 重抛: {source.path}:{clause.line}（{reason}）"
            )
    return violations


def check_ratchets(files, baseline):
    violations, notices = [], []
    counts, violations = count_patterns(files)
    checks = [
        ("AppGraph 引用", baseline["app_graph"]["files"], counts["app_graph"]["files"]),
        ("catch (_: Exception) core", baseline["ignored_catch"]["core"], counts["ignored_catch"]["core"]),
        ("catch (_: Exception) app", baseline["ignored_catch"]["app"], counts["ignored_catch"]["app"]),
        ("runCatching core", baseline["run_catching"]["core"], counts["run_catching"]["core"]),
        ("runCatching app", baseline["run_catching"]["app"], counts["run_catching"]["app"]),
    ]
    for label, allowed, observed in checks:
        new_violations, new_notices = check_ratchet(label, allowed, observed)
        violations += new_violations
        notices += new_notices
    guarded = counts["run_catching_cancellation_guarded"]["app"]
    minimum = baseline["run_catching_cancellation_guarded"]["app"]
    if guarded < minimum:
        violations.append(
            f"app 中重抛 CancellationException 的 runCatching 只有 {guarded} 处，低于基线 {minimum}（异常处理模式退化）"
        )
    elif guarded > minimum:
        notices.append(f"app 中重抛 CancellationException 的 runCatching 有 {guarded} 处，高于基线 {minimum}，可收紧")
    violations += check_cancellation_guards(files)
    return counts, violations, notices


def check_module_boundaries(files):
    violations = []
    for source in files:
        if source.module != "core":
            continue
        for item in source.android:
            violations.append(f":core 不得引入 Android SDK 类: {item}")
        for ref in source.refs:
            target = node_of(ref.package)
            if target is not None and target.startswith("app."):
                violations.append(f":core 不得引用 :app: {source.path}:{ref.line} ({ref.kind} {ref.symbol})")
    return violations


# --------------------------------------------------------------------------- documents and reports


def markdown_text(text):
    """Blank fenced code blocks and inline code spans so only rendered links are inspected.

    Fences follow the CommonMark rules: an opening fence is a line starting (after at most three spaces) with
    at least three backticks or tildes (a backtick fence carries no backtick in its info string); it is closed
    only by a line of the same character, at least as long, followed by nothing but whitespace. A shorter
    run, the other character (``~~~`` inside a ```` ``` ```` block) or a longer run inside the block
    (```` ``` ```` inside a ````` ```` ````` block) does not close it. Fence lines and the lines inside a
    fence become empty lines, so every remaining line keeps the line number it has in the original document.
    """
    lines = []
    fence = None  # (character, length) of the fence that is currently open
    for line in text.split("\n"):
        match = FENCE_RE.match(line)
        run, info = (match.group(1), match.group(2)) if match else ("", "")
        if fence is None:
            opens = bool(run) and not (run[0] == "`" and "`" in info)
            fence = (run[0], len(run)) if opens else None
            lines.append("" if opens else re.sub(r"`+[^`\n]*`+", "", line))
        elif run and run[0] == fence[0] and len(run) >= fence[1] and not info.strip():
            fence = None
            lines.append("")
        else:
            lines.append("")
    return "\n".join(lines)


def verify_links(root):
    violations = []
    checked = 0
    for relative in LINK_FILES:
        path = root / relative
        if not path.is_file():
            violations.append(f"{path}: 缺少文档")
            continue
        text = markdown_text(path.read_text(encoding="utf-8"))
        targets = [(match.group("target"), text.count("\n", 0, match.start()) + 1) for match in LINK_RE.finditer(text)]
        targets += [
            (match.group("target"), text.count("\n", 0, match.start()) + 1)
            for match in LINK_DEFINITION_RE.finditer(text)
        ]
        for target, line in targets:
            location = f"{relative}:{line}"
            target = target.strip("<>")
            if SCHEME_RE.match(target):
                continue
            file_part, _, fragment = target.partition("#")
            if not file_part:
                continue  # in-page anchor
            resolved = (path.parent / unquote(file_part)).resolve()
            checked += 1
            if not resolved.exists():
                violations.append(f"{location}: 链接目标不存在: {target}")
                continue
            anchor = LINE_ANCHOR_RE.match(fragment)
            if anchor and resolved.is_file():
                first, last = int(anchor.group(1)), int(anchor.group(2) or anchor.group(1))
                # splitlines(): a trailing newline does not open an extra line.
                total = len(resolved.read_text(encoding="utf-8").splitlines())
                if not 1 <= first <= last <= total:
                    violations.append(f"{location}: 行锚 {fragment} 超出 {file_part} 的范围（共 {total} 行）")
    return checked, violations


def load_release_gate():
    """Import scripts/verify_release_gate.py so the JUnit XML rules are defined in exactly one place."""
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    try:
        import verify_release_gate as gate
    except ImportError as exc:
        raise GuardError(f"无法导入 verify_release_gate.py: {exc}") from exc
    return gate


def suite_tally(suite):
    """[tests, skipped, failures, errors] counted leniently from the testcases: the strict judge
    (``inspect_suite``) rejects an inconsistent suite before returning its counts, but the summary line and
    the zero-skipped rule still need to know what the file claimed."""
    tally = [0, 0, 0, 0]
    for case in suite.findall("testcase"):
        tally[0] += 1
        status = [child.tag for child in case if child.tag in ("skipped", "failure", "error")]
        if status:
            tally[("skipped", "failure", "error").index(status[0]) + 1] += 1
    return tally


def verify_reports(root, allow_missing=False):
    """Re-use the release gate's JUnit rules (legal structure, attribute counts, suite identity), then
    additionally reject every skipped test case."""
    gate = load_release_gate()
    violations, summary = [], []
    for name, (relative, required) in gate.REPORTS.items():
        directory = root / relative
        if not directory.is_dir():
            if allow_missing:
                summary.append(f"{name}=缺失（已允许）")
            else:
                violations.append(f"{directory}: 缺少测试报告目录")
                summary.append(f"{name}=缺失")
            continue
        reports = sorted(directory.glob("*.xml"))
        if not reports:
            violations.append(f"{directory}: 缺少测试报告 XML")
            summary.append(f"{name}=无 XML")
            continue
        passed, seen = set(), set()
        totals = [0, 0, 0, 0]
        for path in reports:
            file_counts = [0, 0, 0, 0]
            try:
                top = gate.xml_root(path)
                for suite in gate.junit_suites(top, path):
                    suite_name = suite.get("name")
                    if not (suite_name or "").strip() or suite_name in seen:
                        raise ValueError(f"{path}: testsuite 缺少 name 或重复: {suite_name}")
                    seen.add(suite_name)
                    totals = gate.sum_counts(totals, suite_tally(suite))  # lenient, for the summary line
                    context = f"{path} ({suite_name})"
                    # The strict judge: legal children, counts that match the elements, no failure/error.
                    try:
                        counts, classes = gate.inspect_suite(suite, context)
                    except ValueError as exc:
                        if str(exc).endswith(": 没有 testcase"):
                            raise ValueError(f"{path}: 套件 {suite_name} 没有用例") from exc
                        raise
                    if suite_name in classes:
                        passed.add(suite_name)
                    file_counts = gate.sum_counts(file_counts, counts)
                if top.tag == "testsuites":
                    gate.check_counts(top, file_counts, path)
            except ValueError as exc:
                violations.append(str(exc))
        for class_name in sorted(set(required) - passed):
            violations.append(f"{directory}: 缺少实际执行的套件: {class_name}")
        failed = totals[2] + totals[3]
        if failed:
            violations.append(f"{directory}: 存在 {failed} 个失败/错误的用例")
        if totals[1]:
            violations.append(f"{directory}: 存在 {totals[1]} 个跳过的用例")
        summary.append(f"{name}={len(passed)} 套通过/{failed} 失败/{totals[1]} 跳过")
    return summary, violations


def emit(violations, notices, show_notices):
    """Print notices (stdout) and violations (stderr); return the exit status."""
    if show_notices or violations:
        for notice in notices:
            print(f"提示: {notice}")
    for violation in violations:
        for line in violation.splitlines():
            print(f"架构守卫失败: {line}", file=sys.stderr)
    return 1 if violations else 0


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1], help="仓库根目录")
    parser.add_argument("--strict-no-cycles", action="store_true", help="任何包依赖环都视为违规")
    parser.add_argument("--check-baseline-tightness", action="store_true", help="报告可以收紧的基线条目")
    parser.add_argument("--strict-baseline", action="store_true", help="把可收紧条目视为违规（隐含 --check-baseline-tightness）")
    parser.add_argument("--verify-links", action="store_true", help="核验关键文档中的相对文件链接")
    parser.add_argument("--verify-reports-dir", type=Path, metavar="ROOT", help="核验发版门禁必跑套件的 JUnit XML 报告")
    parser.add_argument("--allow-missing-reports", action="store_true", help="允许缺少测试报告目录（与 --verify-reports-dir 搭配）")
    parser.add_argument("--print-baseline", action="store_true", help="把当前源码树对应的基线 JSON 打印到标准输出")
    parser.add_argument("--write-baseline", action="store_true", help="在通过门禁的源码树上重新生成基线（只允许收紧）")
    args = parser.parse_args(argv)

    baseline_path = args.root / BASELINE_NAME
    if args.print_baseline:
        # Pure dump of the observed tree: never reads the baseline file (so it can bootstrap one via redirection).
        order, comment = list(DEFAULT_LAYER_ORDER), BASELINE_COMMENT
    else:
        baseline = load_baseline(baseline_path)
        order = baseline["layer_order"]
        comment = baseline.get("_comment", BASELINE_COMMENT)
    files = scan_sources(args.root)
    graph = build_graph(files)
    if args.print_baseline:
        print(json.dumps(observed_baseline(graph, files, order, comment), ensure_ascii=False, indent=2))
        return 0

    violations, notices = [], []
    violations += check_module_boundaries(files)
    graph_violations, graph_notices = check_graph(graph, baseline, args.strict_no_cycles)
    violations += graph_violations
    notices += graph_notices
    counts, ratchet_violations, ratchet_notices = check_ratchets(files, baseline)
    violations += ratchet_violations
    notices += ratchet_notices
    show_notices = args.check_baseline_tightness or args.strict_baseline
    if args.write_baseline:
        if violations:
            return emit(violations, notices, show_notices)
        write_baseline(baseline_path, observed_baseline(graph, files, order, comment))
        print(f"已更新 {baseline_path.relative_to(args.root).as_posix()}（只记录当前源码树中仍需豁免的条目）")
        return 0

    cycle_count = sum(1 for component in tarjan_scc(graph) if len(component) > 1)
    legacy = len(baseline["edges"])
    evidence_total = sum(len(items) for items in graph.edges.values())
    print(
        f"包节点 {len(graph.nodes)}，跨包边 {len(graph.edges)}（遗留 {legacy}，证据 {evidence_total} 处），"
        f"环 {cycle_count}（基线 {len(baseline['cycles'])}）"
    )
    app_graph_total = sum(counts["app_graph"]["files"].values())
    print(
        f"AppGraph 引用 {app_graph_total} 处 / {len(counts['app_graph']['files'])} 文件；"
        f"catch (_: Exception) core {sum(counts['ignored_catch']['core'].values())} 处 / "
        f"app {sum(counts['ignored_catch']['app'].values())} 处；"
        f"runCatching core {sum(counts['run_catching']['core'].values())} 处 / "
        f"app {sum(counts['run_catching']['app'].values())} 处"
        f"（其中 app 重抛 CancellationException {counts['run_catching_cancellation_guarded']['app']} 处）"
    )
    if args.verify_links:
        checked, link_violations = verify_links(args.root)
        violations += link_violations
        print(f"文档链接核验 {checked} 个相对链接")
    if args.verify_reports_dir is not None:
        summary, report_violations = verify_reports(args.verify_reports_dir, args.allow_missing_reports)
        violations += report_violations
        print("测试报告核验: " + ("，".join(summary) or "无"))
    if args.strict_baseline:
        violations += [f"基线可收紧: {notice}" for notice in notices]
        notices = []
    status = emit(violations, notices, show_notices)
    if status == 0:
        print("架构守卫通过")
    return status


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (GuardError, OSError) as exc:
        print(f"架构守卫失败: {exc}", file=sys.stderr)
        sys.exit(1)
