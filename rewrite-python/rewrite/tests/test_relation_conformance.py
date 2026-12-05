"""Records every answer ty gives about each source in the relation conformance corpus.

The goldens the Java side reads are the checker's answers rather than anyone's expectation of
them. `ty` is the checker `rewrite-python` already attributes with, so a difference between a
golden and the model is the mapping onto JavaType and not two checkers disagreeing.

`ty` exposes no predicate, only diagnostics, so each question is asked by writing the code that
would answer it and reading what the checker reports: an annotated assignment for assignability,
an annotated `None` for nullability, an attribute access for resolution. That is the question the
language itself asks, which a predicate would only approximate.

Each probe line declares a fresh variable annotated with a declaration's own annotation text,
rather than assigning to the declaration. Assigning to it would narrow its type for every line
that follows and quietly corrupt the facts after the first.

Set UPDATE_GOLDENS=1 to write the goldens; without it a golden that no longer matches what the
checker says fails here.
"""

from __future__ import annotations

import ast
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Optional

import pytest

ABSENT_MEMBER = "absent_member"

DIAGNOSTIC = re.compile(r"^(?P<path>.+?):(?P<line>\d+):\d+: (?P<severity>error|warning)\[")


def corpus_directory() -> Path:
    """The corpus the Java side also reads, found by walking up rather than assuming a cwd."""
    directory = Path(__file__).resolve()
    for _ in range(8):
        directory = directory.parent
        candidate = directory / "src" / "test" / "resources" / "testdata" / "relation-conformance"
        if candidate.is_dir():
            return candidate
    raise AssertionError(f"no src/test/resources/testdata/relation-conformance above {__file__}")


def ty_executable() -> str:
    found = shutil.which("ty")
    if found:
        return found
    candidate = Path(sys.executable).parent / ("ty.exe" if os.name == "nt" else "ty")
    if candidate.exists():
        return str(candidate)
    pytest.skip("ty is not installed in this environment")


def annotations_of(source: str) -> dict[str, Optional[str]]:
    """Each module-level name, with the text of its annotation, or None where it has none.

    A name without an annotation carries whatever the checker infers, which is where a narrowing
    shows up: `x if isinstance(x, str) else ""` is `str` only because the guard narrowed it. Such a
    name has no annotation text to reuse, so it can stand on the right of a probe's assignment but
    not as its target.
    """
    tree = ast.parse(source)
    found: dict[str, Optional[str]] = {}
    for node in tree.body:
        if isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            found[node.target.id] = ast.get_source_segment(source, node.annotation)
        elif isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name) and not target.id.startswith("_"):
                    found.setdefault(target.id, None)
    return dict(sorted(found.items()))


def members_of(source: str) -> list[str]:
    """Every name the source declares as a member of a class, plus one it never declares."""
    members = {ABSENT_MEMBER}
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, ast.ClassDef):
            for statement in node.body:
                if isinstance(statement, (ast.FunctionDef, ast.AsyncFunctionDef)):
                    members.add(statement.name)
                elif isinstance(statement, ast.AnnAssign) and isinstance(statement.target, ast.Name):
                    members.add(statement.target.id)
    return sorted(members)


def refused(ty: str, source: str, probe: list[str], first_probe_line: int) -> set[int]:
    """The probe lines, indexed from the first, that the checker reports an error on."""
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "probe.py"
        path.write_text(source.rstrip("\n") + "\n" + "\n".join(probe) + "\n", encoding="utf-8")
        completed = subprocess.run(
            [ty, "check", "--output-format", "concise", str(path)],
            capture_output=True, text=True, cwd=directory)
    lines = set()
    for reported in (completed.stdout + completed.stderr).splitlines():
        matched = DIAGNOSTIC.match(reported)
        if matched and matched.group("severity") == "error":
            lines.add(int(matched.group("line")) - first_probe_line)
    return lines


def shape_of(annotation: Optional[str]) -> str:
    """A declaration's kind and arity read from its annotation's syntax, so that a type the model
    recorded as something else is separable from a rule the model applied wrongly to a type it
    recorded correctly. Read from the annotation rather than from the checker because ty reports
    types as text, and comparing notation would report agreement as difference.
    """
    if annotation is None:
        return ""
    try:
        node = ast.parse(annotation, mode="eval").body
    except SyntaxError:
        return "other"
    return _shape(node)


# Python has no primitives. int, float, bool, str, bytes and complex are classes with methods —
# (5).bit_length() is legal — so naming any of them a primitive here would write Java's split into
# the oracle and hide the difference being measured.


def _shape(node: ast.expr) -> str:
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.BitOr):
        return "union/%d" % _union_arity(node)
    if isinstance(node, ast.Subscript):
        head = node.value.id if isinstance(node.value, ast.Name) else (
            node.value.attr if isinstance(node.value, ast.Attribute) else "")
        arity = len(node.slice.elts) if isinstance(node.slice, ast.Tuple) else 1
        if head == "Optional":
            return "union/2"
        if head == "Union":
            return "union/%d" % arity
        if head == "Callable":
            return "func"
        if head == "Literal":
            return "literal"
        return "parameterized/%d" % arity
    if isinstance(node, ast.Name):
        return "class"
    if isinstance(node, ast.Attribute):
        return "class"
    if isinstance(node, ast.Constant):
        return "null" if node.value is None else "literal"
    return "other"


def _union_arity(node: ast.expr) -> int:
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.BitOr):
        return _union_arity(node.left) + _union_arity(node.right)
    return 1


def name_of(annotation: Optional[str]) -> str:
    """The name a reader of the source would write for a declaration's type, read from its
    annotation. A union has no single name, and neither does a literal, so those are omitted.
    """
    if annotation is None:
        return ""
    try:
        node = ast.parse(annotation, mode="eval").body
    except SyntaxError:
        return ""
    # A subscript's head is the type only for a real generic container. A typing wrapper —
    # Annotated, Optional, Callable, Literal, ClassVar, Final — names something about the type
    # rather than the type, so its head is not a name a pattern should be asked about.
    _CONTAINERS = {"list", "dict", "set", "frozenset", "tuple", "type", "Sequence", "Mapping",
                   "Iterable", "Iterator", "Collection", "AbstractSet"}
    if isinstance(node, ast.Subscript):
        head = node.value
        name = head.id if isinstance(head, ast.Name) else (
            head.attr if isinstance(head, ast.Attribute) else "")
        if name not in _CONTAINERS:
            return ""
        node = head
    if isinstance(node, ast.Name):
        # Any is not a type a pattern targets; it is the absence of one.
        return "" if node.id == "Any" else node.id
    if isinstance(node, ast.Attribute):
        parts = []
        current: ast.expr = node
        while isinstance(current, ast.Attribute):
            parts.append(current.attr)
            current = current.value
        if isinstance(current, ast.Name):
            parts.append(current.id)
        return ".".join(reversed(parts))
    return ""


def components_of(annotation: Optional[str], annotated: dict) -> Optional[list[str]]:
    """What a declaration's type holds, each named by a declaration annotated the same way.

    Read from the annotation's syntax, and matched on the annotation text rather than on a checker's
    type: ty reports types as text, so there is nothing to compare structurally. Textual equality is
    sound here only because both spellings come from the same file, where one spelling means one
    type; it would not be sound across files.
    """
    if annotation is None:
        return None
    try:
        node = ast.parse(annotation, mode="eval").body
    except SyntaxError:
        return None
    if not isinstance(node, ast.Subscript):
        return None
    # Only a real generic container's subscript holds type components. A typing wrapper's does not:
    # Annotated's second element is metadata, Callable's first is a parameter list, and Literal's
    # are values — counting those as components would report the count of my own reading.
    head = node.value
    container = head.id if isinstance(head, ast.Name) else (
        head.attr if isinstance(head, ast.Attribute) else "")
    if container not in {"list", "dict", "set", "frozenset", "tuple", "type", "Sequence",
                         "Mapping", "Iterable", "Iterator", "Collection", "AbstractSet"}:
        return None
    parts = node.slice.elts if isinstance(node.slice, ast.Tuple) else [node.slice]
    # tuple[X, ...] holds one type and an ellipsis, which is not one.
    parts = [part for part in parts if not (isinstance(part, ast.Constant) and part.value is Ellipsis)]
    spellings = [ast.unparse(part) for part in parts]
    named = []
    for spelling in spellings:
        match = ""
        for candidate, text in annotated.items():
            if text is not None and text.strip() == spelling.strip():
                match = candidate
                break
        named.append(match)
    return named


def facts_of(ty: str, source: str, feature: str) -> dict:
    annotated = annotations_of(source)
    names = list(annotated)
    members = members_of(source)
    first_probe_line = source.rstrip("\n").count("\n") + 2

    questions: list[tuple[str, str]] = []
    probe: list[str] = []

    def ask(kind: str, key: str, line: str) -> None:
        questions.append((kind, key))
        probe.append(line)

    for index, name in enumerate(names):
        if annotated[name] is not None:
            ask("null", name, f"__null{index}: {annotated[name]} = None")
    for left in names:
        for right in names:
            if left != right and annotated[right] is not None:
                ask("assignable", f"{left}->{right}",
                    f"__a{len(probe)}: {annotated[right]} = {left}")
    for name in names:
        for member in members:
            ask("resolves", f"{name}.{member}", f"__r{len(probe)} = {name}.{member}")

    rejected = refused(ty, source, probe, first_probe_line)

    facts: dict = {
        "feature": feature,
        "declarations": names,
        "shapes": {name: shape_of(annotated[name]) for name in names
                   if shape_of(annotated[name])},
        "names": {name: name_of(annotated[name]) for name in names
                  if name_of(annotated[name])},
        "components": {name: components_of(annotated[name], annotated) for name in names
                       if components_of(annotated[name], annotated)},
        "members": members,
        "identical": {},
        "nullAssignable": {},
        "assignable": {},
        "resolves": {},
    }
    for index, (kind, key) in enumerate(questions):
        accepted = index not in rejected
        if kind == "null":
            facts["nullAssignable"][key] = accepted
        elif kind == "assignable":
            facts["assignable"][key] = accepted
        else:
            facts["resolves"][key] = "resolved" if accepted else ""

    # Python's checkers answer no identity question of their own, and the language is structural
    # wherever a protocol is involved, so two types are the same type exactly when each is
    # assignable to the other.
    for index, left in enumerate(names):
        for right in names[index + 1:]:
            facts["identical"][f"{left}|{right}"] = (
                facts["assignable"].get(f"{left}->{right}", False)
                and facts["assignable"].get(f"{right}->{left}", False))

    return facts


CORPUS = corpus_directory()
CASES = sorted(path.stem for path in CORPUS.glob("*.py"))


@pytest.mark.parametrize("case", CASES)
def test_the_checkers_answers_are_recorded(case: str) -> None:
    ty = ty_executable()
    source = (CORPUS / f"{case}.py").read_text(encoding="utf-8")
    golden_path = CORPUS / f"{case}.json"

    feature = case
    if golden_path.exists():
        feature = json.loads(golden_path.read_text(encoding="utf-8")).get("feature") or case

    actual = facts_of(ty, source, feature)
    assert len(actual["declarations"]) > 1, (
        f"{case} declares at least two things for the relation to be asked about")

    if os.environ.get("UPDATE_GOLDENS"):
        # newline="\n" so a golden written on Windows matches one written anywhere else; the Java
        # side reads the same file.
        golden_path.write_text(json.dumps(actual, indent=2) + "\n",
                               encoding="utf-8", newline="\n")
        return

    assert golden_path.exists(), f"{case}.json is missing; run with UPDATE_GOLDENS=1 to write it"
    assert actual == json.loads(golden_path.read_text(encoding="utf-8"))
