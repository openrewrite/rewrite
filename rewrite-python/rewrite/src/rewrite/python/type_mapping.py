# Copyright 2025 the original author or authors.
# <p>
# Licensed under the Moderne Source Available License (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
# <p>
# https://docs.moderne.io/licensing/moderne-source-available-license
# <p>
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""
Python to JavaType mapping using ty-types for type inference.

This module provides type attribution for Python code by querying the ty-types
CLI for structured type descriptors. All node types for a file are fetched in
a single batch call, then looked up by byte offset. The type information is
mapped to OpenRewrite's JavaType model to enable Java recipes like FindMethods
to work on Python.
"""

from __future__ import annotations

import ast
import bisect
import dataclasses
import os
import re
import tempfile
from dataclasses import dataclass, field
from importlib.util import resolve_name
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional, Sequence, Set, Tuple, Union

from ..java import JavaType


_BOM = '\ufeff'

# Python ends a line at \r\n, \r or \n only, where str.splitlines also breaks at \f, \v and others.
_LINE = re.compile(r'[^\r\n]*(?:\r\n|\r|\n)|[^\r\n]+')


def compute_source_line_data(
        source: str,
) -> Tuple[List[str], List[int], Optional[Dict[int, List[int]]]]:
    """Split source into lines and compute byte offsets and byte-to-char mappings in one pass.

    A leading byte order mark is no part of the first line, but its bytes count in every offset,
    as they do in ty's.

    Returns:
        source_lines: Lines with line endings stripped.
        line_byte_offsets: line_byte_offsets[i] is the byte offset of line i+1 (1-based).
        byte_to_char: Per-line byte-offset → char-offset mapping for non-ASCII lines only,
                      or None when the source is pure ASCII.
    """
    bom = source.startswith(_BOM)
    if bom:
        source = source[1:]
    is_ascii = source.isascii()
    lines_with_endings = _LINE.findall(source)
    source_lines: List[str] = []
    offsets: List[int] = [len(_BOM.encode('utf-8')) if bom else 0]
    byte_to_char: Dict[int, List[int]] = {}

    for lineno, line in enumerate(lines_with_endings, start=1):
        # Strip line ending
        if line.endswith('\r\n'):
            source_lines.append(line[:-2])
        elif line.endswith(('\r', '\n')):
            source_lines.append(line[:-1])
        else:
            source_lines.append(line)

        if is_ascii:
            offsets.append(offsets[-1] + len(line))
        else:
            line_bytes = line.encode('utf-8')
            offsets.append(offsets[-1] + len(line_bytes))
            if len(line_bytes) != len(line):  # non-ASCII line — build byte→char index
                mapping: List[int] = []
                for char_idx, char in enumerate(line):
                    for _ in range(len(char.encode('utf-8'))):
                        mapping.append(char_idx)
                byte_to_char[lineno] = mapping

    return source_lines, offsets, (byte_to_char if byte_to_char else None)


# Shared Unknown singleton to avoid creating duplicate instances
_UNKNOWN = JavaType.Unknown()

# Mapping of Python builtin types to JavaType.Primitive. Python's ``None`` is a null
# literal, which is what Null names; None_ stands for a value no member names.
_PYTHON_PRIMITIVES: Dict[str, JavaType.Primitive] = {
    'str': JavaType.Primitive.String,
    'int': JavaType.Primitive.Int,
    'float': JavaType.Primitive.Double,
    'bool': JavaType.Primitive.Boolean,
    'None': JavaType.Primitive.Null,
    'NoneType': JavaType.Primitive.Null,
    'LiteralString': JavaType.Primitive.String,
}

# Reverse mapping from JavaType.Primitive to Python type name
PRIMITIVE_TO_PYTHON: Dict[JavaType.Primitive, str] = {
    JavaType.Primitive.String: 'str',
    JavaType.Primitive.Int: 'int',
    JavaType.Primitive.Long: 'int',
    JavaType.Primitive.Double: 'float',
    JavaType.Primitive.Boolean: 'bool',
    JavaType.Primitive.Null: 'None',
}

# ty-types descriptor kinds that map to JavaType.Method
_FUNCTION_KINDS = frozenset(('function', 'boundMethod', 'callable', 'wrapperDescriptor'))

# The kind ty gives a declaration statement's own binding.
# A decorator binds its result instead, which can come from any module.
_DECLARED_KINDS = {'StmtClassDef': 'classLiteral', 'StmtFunctionDef': 'function', 'StmtAsyncFunctionDef': 'function'}


def _is_none(descriptor: Dict[str, Any]) -> bool:
    return descriptor.get('kind') == 'instance' and descriptor.get('className') in ('None', 'NoneType')


def _is_module_function(descriptor: Dict[str, Any]) -> bool:
    """Whether ty describes a function declared outside any class, at module level or nested."""
    return descriptor.get('kind') == 'function' and 'declaringClassId' not in descriptor


# `os.path` binds whichever of these the running platform provides, so a symbol
# defined in one has no portable defining name. `os.path` names the same module
# object on every platform, so it is the one to key them by.
_ALIASED_MODULES: Dict[str, str] = {
    'posixpath': 'os.path',
    'ntpath': 'os.path',
    'genericpath': 'os.path',
}

# The `knownInstanceKind`s keyed by something other than their own class. A
# partial's bound `__call__` is a `types.MethodWrapperType`, but the partial is
# what a caller matches on.
_KNOWN_INSTANCE_FQNS: Dict[str, str] = {
    'FunctoolsPartialCall': 'functools.partial',
}


def _module_scope_statements(body: Sequence[ast.stmt]) -> Iterator[ast.stmt]:
    """``body`` plus the statements an `if` with no `else` nests, since those bind into
    the scope around it.

    `import_utils.unconditional_body` is the same rule over the LST, for `RemoveImport`;
    attribution runs during parse, where only `ast` exists. Keep the two in step.
    """
    for stmt in body:
        yield stmt
        if isinstance(stmt, ast.If) and not stmt.orelse:
            yield from _module_scope_statements(stmt.body)


_Position = Tuple[int, int]
# A source range a name is bound in, less the ranges inside it that cannot see that binding
_Region = Tuple[_Position, _Position, List[Tuple[_Position, _Position]]]

_FUNCTION_SCOPES = (ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda)
_COMPREHENSIONS = (ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp)
_Scope = Union[ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda, ast.ClassDef,
               ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp]


def _start(node: Union[ast.stmt, ast.expr]) -> _Position:
    return node.lineno, node.col_offset


def _end(node: Union[ast.stmt, ast.expr]) -> _Position:
    # `ast.parse` sets the end position typeshed leaves optional for hand-built nodes
    assert node.end_lineno is not None and node.end_col_offset is not None
    return node.end_lineno, node.end_col_offset


def _split_scope(node: _Scope) -> Tuple[List[ast.AST], List[ast.AST]]:
    """The parts of a function, class or comprehension evaluated in the scope around it, and
    the parts evaluated in its own."""
    if isinstance(node, _COMPREHENSIONS):
        first = node.generators[0]
        nested = [c for c in ast.iter_child_nodes(node) if c is not first]
        return [first.iter], nested + [first.target, *first.ifs]
    if isinstance(node, ast.ClassDef):
        return [*node.decorator_list, *node.bases, *node.keywords], list(node.body)
    args = node.args
    outer: List[ast.AST] = [*args.defaults, *(d for d in args.kw_defaults if d)]
    if isinstance(node, ast.Lambda):
        return outer, [node.body]
    annotations = [a.annotation for a in (*args.posonlyargs, *args.args, *args.kwonlyargs,
                                          args.vararg, args.kwarg) if a and a.annotation]
    return [*node.decorator_list, *outer, *annotations, *([node.returns] if node.returns else [])], \
        list(node.body)


def _scope_bindings(tree: ast.Module, module_level_aliases: Set[int]
                    ) -> Tuple[Set[str], Dict[str, List[_Region]]]:
    """The names this file binds other than by its own module-level imports. A module-scope
    or ``global`` binding reaches the whole file, and any other the scope it is bound in.

    Coarse where scoping is subtle, as with a comprehension in a class body, which counts as
    seeing the class's bindings.
    Declining to attribute a reference costs less than attributing it wrong.
    """
    file_wide: Set[str] = set()
    regions: Dict[str, List[_Region]] = {}

    def scan(scope: Union[ast.Module, _Scope], inner: List[ast.AST], walrus_names: Set[str]) -> None:
        names: Set[str] = set()
        declared_global: Set[str] = set()
        hidden: List[Tuple[_Position, _Position]] = []
        if isinstance(scope, _FUNCTION_SCOPES):
            args = scope.args
            names.update(a.arg for a in (*args.posonlyargs, *args.args, *args.kwonlyargs,
                                         args.vararg, args.kwarg) if a)
        comprehension = isinstance(scope, _COMPREHENSIONS)
        todo = list(inner)
        while todo:
            node = todo.pop()
            if isinstance(node, (*_FUNCTION_SCOPES, ast.ClassDef, *_COMPREHENSIONS)):
                if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                    names.add(node.name)
                outer, nested = _split_scope(node)
                todo.extend(outer)
                # Type parameters reach everything inside, a class's methods included
                for param in getattr(node, 'type_params', ()):
                    regions.setdefault(param.name, []).append((_start(node), _end(node), []))
                body = getattr(node, 'body', None)
                if isinstance(body, list):
                    hidden.append((_start(body[0]), _end(node)))
                elif isinstance(body, ast.AST):
                    hidden.append((_start(body), _end(body)))
                # An assignment expression in a comprehension binds in the scope around it
                scan(node, nested, walrus_names if comprehension and isinstance(node, _COMPREHENSIONS)
                     else names)
                continue
            if isinstance(node, ast.NamedExpr) and comprehension:
                walrus_names.add(node.target.id)
                todo.append(node.value)
                continue
            if isinstance(node, ast.Name):
                if isinstance(node.ctx, (ast.Store, ast.Del)):
                    names.add(node.id)
            elif isinstance(node, ast.alias):
                if id(node) not in module_level_aliases:
                    names.add(node.asname or node.name.split('.')[0])
            elif isinstance(node, (ast.ExceptHandler, ast.MatchAs, ast.MatchStar)):
                if node.name:
                    names.add(node.name)
            elif isinstance(node, ast.MatchMapping) and node.rest:
                names.add(node.rest)
            elif isinstance(node, ast.Global):
                declared_global.update(node.names)
            todo.extend(ast.iter_child_nodes(node))
        # A `global` declaration alone binds nothing. What the scope binds under it is module-scope.
        file_wide.update(names & declared_global)
        if scope is tree:
            file_wide.update(names)
            return
        # A class body's bindings do not reach the bodies of the functions and classes it nests
        region = (_start(scope), _end(scope), hidden if isinstance(scope, ast.ClassDef) else [])
        for name in names:
            regions.setdefault(name, []).append(region)

    scan(tree, tree.body, set())
    return file_wide, regions


_COMPREHENSION_KINDS = {ast.ListComp: 'list comprehension', ast.SetComp: 'set comprehension',
                        ast.DictComp: 'dict comprehension', ast.GeneratorExp: 'generator expression'}
_UNOWNED_SEGMENTS = {'<locals of lambda>', *(f"<locals of {kind}>" for kind in _COMPREHENSION_KINDS.values())}


def _scope_segment(scope: _Scope) -> str:
    """How ty's ``qualifiedName`` spells ``scope``."""
    if isinstance(scope, ast.ClassDef):
        return scope.name
    if isinstance(scope, ast.Lambda):
        return '<locals of lambda>'
    if isinstance(scope, (ast.FunctionDef, ast.AsyncFunctionDef)):
        return f"<locals of function '{scope.name}'>"
    return f"<locals of {_COMPREHENSION_KINDS[type(scope)]}>"


def _scope_chains(tree: ast.Module) -> Dict[Tuple[_Position, _Position], Tuple[_Scope, ...]]:
    """The scopes each name and parameter of ``tree`` is evaluated in, outermost first, by
    position. A default, annotation or decorator counts in the scope around its function,
    where Python evaluates it."""
    chains: Dict[Tuple[_Position, _Position], Tuple[_Scope, ...]] = {}

    def scan(nodes: List[ast.AST], chain: Tuple[_Scope, ...]) -> None:
        todo = list(nodes)
        while todo:
            node = todo.pop()
            if isinstance(node, (*_FUNCTION_SCOPES, ast.ClassDef, *_COMPREHENSIONS)):
                outer, nested = _split_scope(node)
                todo.extend(outer)
                inner = (*chain, node)
                if isinstance(node, _FUNCTION_SCOPES):
                    args = node.args
                    for arg in (*args.posonlyargs, *args.args, *args.kwonlyargs, args.vararg, args.kwarg):
                        if arg:
                            chains[(_start(arg), _end(arg))] = inner
                scan(nested, inner)
            elif isinstance(node, ast.Name):
                chains[(_start(node), _end(node))] = chain
            else:
                todo.extend(ast.iter_child_nodes(node))

    scan(tree.body, ())
    return chains


def _module_all_names(tree: ast.Module) -> Optional[Set[str]]:
    """The names ``__all__`` declares via top-level literal list/tuple assignments
    (plain, annotated, or augmented), or None when the module has no such ``__all__``.

    `import_utils.module_exported_names` answers the same question over the LST, for
    `RemoveImport`, but conservatively: an `__all__` it cannot fully read gives None."""
    names: Optional[Set[str]] = None
    for stmt in tree.body:
        if isinstance(stmt, ast.Assign):
            targets, value = stmt.targets, stmt.value
        elif isinstance(stmt, (ast.AnnAssign, ast.AugAssign)):
            targets, value = [stmt.target], stmt.value
        else:
            continue
        if not isinstance(value, (ast.List, ast.Tuple)):
            continue
        if any(isinstance(t, ast.Name) and t.id == '__all__' for t in targets):
            if names is None:
                names = set()
            names.update(elt.value for elt in value.elts
                         if isinstance(elt, ast.Constant) and isinstance(elt.value, str))
    return names


def _is_public(name: str, all_names: Optional[Set[str]]) -> bool:
    """Whether ``name`` is part of the module's public surface: membership in
    ``__all__`` when declared, else the non-underscore convention."""
    return name in all_names if all_names is not None else not name.startswith('_')


@dataclass
class SessionTypeCache:
    """The JavaType instances every file of one ty session shares.

    ty type ids are stable for a session's lifetime and its descriptor table is
    cumulative across files (see ``TyTypesClient.session_types``), so an id denotes
    the same type in every file of the parse and needs only one JavaType.
    """

    by_type_id: Dict[int, JavaType] = field(default_factory=dict)
    declaring_by_type_id: Dict[int, JavaType.FullyQualified] = field(default_factory=dict)
    by_fqn: Dict[str, JavaType] = field(default_factory=dict)
    methods: Dict[tuple, JavaType.Method] = field(default_factory=dict)
    variables: Dict[tuple, JavaType.Variable] = field(default_factory=dict)

    def clear(self) -> None:
        self.by_type_id.clear()
        self.declaring_by_type_id.clear()
        self.by_fqn.clear()
        self.methods.clear()
        self.variables.clear()


class _WithFallback(dict):
    """A file's own entries, falling back on lookup to a table the ty session keeps.

    The session's tables grow with every file, so copying them into each file's
    made a parse or an exported-types enumeration quadratic in its file count.
    Only ``get`` falls back; iteration and ``in`` see the file's own entries.
    """

    __slots__ = ('_fallback',)

    def __init__(self, fallback: Dict[Any, Any]):
        super().__init__()
        self._fallback = fallback

    def get(self, key, default=None):
        value = dict.get(self, key)
        return value if value is not None else self._fallback.get(key, default)


class PythonTypeMapping:
    """Maps Python types to JavaType for recipe matching.

    This class uses the ty-types CLI to infer types for Python code and
    converts them to JavaType objects that can be used by Java recipes
    like FindMethods, ChangeMethodName, etc.

    All types for a file are fetched in a single batch call during __init__,
    then individual nodes are looked up by byte offset.

    Usage:
        mapping = PythonTypeMapping(source, file_path="/path/to/file.py")
        method_type = mapping.method_invocation_type(call_node)
    """

    def __init__(self, source: str, file_path: Optional[str] = None, ty_client=None,
                 source_lines: Optional[List[str]] = None,
                 line_byte_offsets: Optional[List[int]] = None):
        """Initialize type mapping for a source file.

        Args:
            source: The Python source code.
            file_path: Optional file path for the source. If provided,
                      it will be used for ty-types queries.
            ty_client: Optional TyTypesClient instance. If provided and
                      already initialized, fetches types from ty-types.
            source_lines: Pre-computed list of lines (no endings). When provided
                         together with line_byte_offsets, avoids re-splitting source.
            line_byte_offsets: Pre-computed cumulative byte offsets per line.
        """
        self._source = source.removeprefix(_BOM)
        self._file_path = file_path
        self._temp_file: Optional[Path] = None

        # Use pre-computed values when available (e.g. supplied by ParserVisitor),
        # otherwise compute them here.
        if source_lines is not None and line_byte_offsets is not None:
            self._source_lines = source_lines
            self._line_byte_offsets = line_byte_offsets
        else:
            self._source_lines, self._line_byte_offsets, _ = compute_source_line_data(source)

        # Cache for type ID lookups
        self._lookup_cache: Dict[tuple, Optional[int]] = {}

        # Lazily populated by _module_ast / _import_bindings / _source_module_name
        self._module_ast_parsed = False
        self._source_module_searched = False
        self._source_module: Optional[str] = None
        self._module_ast_tree: Optional[ast.Module] = None
        self._import_binding_index: Optional[Dict[str, str]] = None
        self._from_import_member_index: Optional[Dict[str, Tuple[str, str]]] = None
        self._shadowed_names: Set[str] = set()
        self._shadow_regions: Dict[str, List[_Region]] = {}
        self._scope_chain_index: Optional[Dict[Tuple[_Position, _Position], Tuple[_Scope, ...]]] = None
        # One Method per function, so its variables' owner is the Method its declaration carries
        self._method_declaration_types: Dict[Tuple[_Position, _Position], Optional[JavaType.Method]] = {}
        self._class_owners: Dict[Tuple[_Position, _Position], Optional[JavaType.Class]] = {}

        # ty-types data: populated by _build_index
        self._node_index: Dict[Tuple[int, int], Tuple[int, str]] = {}  # (start, end) -> (type_id, node_kind)
        self._node_index_by_start: Dict[int, List[Tuple[int, int, str]]] = {}  # start -> [(end, type_id, node_kind)]
        self._node_starts_by_end: Optional[Dict[int, List[int]]] = None  # end -> [start], built on first use
        self._type_registry: Dict[int, Dict[str, Any]] = {}  # type_id -> TypeDescriptor
        self._call_signature_index: Dict[Tuple[int, int], Dict[str, Any]] = {}  # (start, end) -> callSignature
        self._binding_index: Dict[Tuple[int, int], Dict[str, Any]] = {}  # (start, end) -> BindingInfo
        session_java_types = getattr(ty_client, 'java_types', None) or SessionTypeCache()
        self._type_cache: Dict[str, JavaType] = session_java_types.by_fqn
        self._type_id_cache: Dict[int, JavaType] = session_java_types.by_type_id
        self._declaring_type_id_cache: Dict[int, JavaType.FullyQualified] = \
            session_java_types.declaring_by_type_id
        self._method_cache: Dict[tuple, JavaType.Method] = session_java_types.methods
        self._variable_cache: Dict[tuple, JavaType.Variable] = session_java_types.variables
        # Cycle detection tracks one file's in-progress resolutions, so unlike the
        # resolved types above it belongs to this instance rather than the session.
        self._resolving_type_ids: set = set()  # type_ids currently being resolved (cycle detection)
        self._resolving_declaring_type_ids: set = set()
        self._cycle_placeholders: Dict[int, JavaType.Class] = {}  # placeholders created on cycle detection
        self._declaring_cycle_placeholders: Dict[int, JavaType.Class] = {}
        self._class_literal_index: Dict[str, int] = {}  # className -> classLiteral type_id

        # Cumulative, session-wide type table shared by every file parsed through
        # the same ty ``--serve`` session. ty deduplicates descriptors across a
        # session, so a type first seen in an earlier file is omitted from later
        # files' responses; this table restores those descriptors as a fallback
        # (see TyTypesClient.session_types).
        self._session_types: Dict[int, Dict[str, Any]] = (
            ty_client.session_types if ty_client is not None
            and hasattr(ty_client, 'session_types') else {}
        )
        session_class_literals = getattr(ty_client, 'session_class_literals', None)
        session_symbols = getattr(ty_client, 'session_symbols', None)
        self._session_symbols: Dict[int, Dict[str, Any]] = \
            session_symbols if session_symbols is not None else {}
        self._type_registry = _WithFallback(self._session_types)
        self._class_literal_index = _WithFallback(
            session_class_literals if session_class_literals is not None else {})

        # Fetch all types in one batch call
        if ty_client is not None:
            try:
                self._fetch_types(source, file_path, ty_client)
            except RuntimeError:
                pass

    @classmethod
    def from_type_registry(cls, descriptors: Dict[str, Dict[str, Any]]) -> PythonTypeMapping:
        mapping = cls('')
        mapping._type_registry.update((int(tid), descriptor) for tid, descriptor in descriptors.items())
        return mapping

    def _fetch_types(self, source: str, file_path: Optional[str], client) -> None:
        """Fetch all types for this file from ty-types.

        The client must already be initialized with a project root.
        """
        if not client.is_available:
            return

        # Determine the actual file path on disk
        actual_file = self._ensure_file_on_disk(source, file_path)
        if actual_file is None:
            return

        # Fetch all types in one call
        result = client.get_types(actual_file, include_bindings=True, include_symbols=True)
        if result:
            self._build_index(result)

    def _ensure_file_on_disk(self, source: str, file_path: Optional[str]) -> Optional[str]:
        """Ensure the source is available as a file on disk for ty-types.

        Returns the absolute file path, or None if unavailable.
        When file_path is given but doesn't exist, writes source there.
        Callers are responsible for providing safe paths (e.g. within a temp directory).
        """
        if file_path:
            path = Path(file_path)
            if not path.is_absolute():
                path = path.resolve()
            if path.exists():
                return str(path)
            # File path given but doesn't exist — write source there.
            # The parent directory must already exist (caller should ensure this).
            try:
                path.write_text(source, encoding='utf-8')
                self._temp_file = path
                return str(path)
            except OSError:
                return None
        else:
            # No file path — create temp file
            try:
                fd, tmp_path = tempfile.mkstemp(suffix='.py')
                os.close(fd)
                Path(tmp_path).write_text(source, encoding='utf-8')
                self._temp_file = Path(tmp_path)
                return tmp_path
            except OSError:
                return None

    def _pos_to_byte_offset(self, lineno: int, col_offset: int) -> int:
        """Convert AST (lineno, col_offset) to the absolute byte offset ty-types uses.

        Python's ast counts lines from 1, and columns in UTF-8 bytes from 0.
        """
        return self._line_byte_offsets[lineno - 1] + col_offset

    def _build_index(self, result: Dict[str, Any]) -> None:
        """Build the byte-offset lookup index from a getTypes response."""
        for node in result.get('nodes', []):
            type_id = node.get('typeId')
            if type_id is not None:
                start = node['start']
                end = node['end']
                kind = node['nodeKind']
                self._node_index[(start, end)] = (type_id, kind)
                if start not in self._node_index_by_start:
                    self._node_index_by_start[start] = []
                self._node_index_by_start[start].append((end, type_id, kind))

            # Index call signature data for ExprCall nodes
            call_sig = node.get('callSignature')
            if call_sig is not None:
                self._call_signature_index[(node['start'], node['end'])] = call_sig

            binding = node.get('binding')
            if binding is not None and 'symbolId' in binding:
                binding = self._session_symbols.get(binding['symbolId'])
            if binding is not None:
                self._binding_index[(node['start'], node['end'])] = binding

        # Merge types into registry (keys are strings in JSON). Descriptors this
        # file's response omitted because ty's shared --serve session already
        # emitted them for an earlier file resolve through the registry's fallback
        # to the session table; this file's own take precedence.
        for type_id_str, descriptor in result.get('types', {}).items():
            tid = int(type_id_str)
            self._type_registry[tid] = descriptor
            # Index classLiterals by className for kind inference
            if descriptor.get('kind') == 'classLiteral':
                cn = descriptor.get('className', '')
                if cn:
                    self._class_literal_index[cn] = tid

    def _lookup_type_id(self, node: ast.AST) -> Optional[int]:
        """Look up a node's type ID by converting AST position to byte offset.

        Results are cached by node position to avoid redundant byte-offset
        conversions when the same node is queried from multiple call sites.
        """
        if not hasattr(node, 'lineno') or node.lineno is None:
            return None

        end_lineno = getattr(node, 'end_lineno', None)
        end_col_offset = getattr(node, 'end_col_offset', None)
        cache_key = (node.lineno, node.col_offset, end_lineno, end_col_offset)  # ty: ignore[unresolved-attribute]  # AST nodes with lineno always have col_offset
        if cache_key in self._lookup_cache:
            return self._lookup_cache[cache_key]

        start = self._decorated_start(node)
        end = self._pos_to_byte_offset(end_lineno, end_col_offset) if end_lineno is not None else None

        result = None
        if end is not None:
            match = self._node_index.get((start, end))
            if match:
                result = match[0]  # type_id

        if result is None:
            # Fuzzy match by start offset — prefer the entry whose end is closest
            entries = self._node_index_by_start.get(start, [])
            if entries:
                if end is not None:
                    best = min(entries, key=lambda e: abs(e[0] - end))
                    result = best[1]  # type_id
                else:
                    result = entries[0][1]  # type_id of first match

        self._lookup_cache[cache_key] = result
        return result

    def _decorated_start(self, node: ast.AST) -> int:
        """Return the byte offset ty uses as this node's start.

        CPython's ``ast`` places a decorated class/function's ``lineno``/
        ``col_offset`` at the ``class``/``def`` keyword, but ruff (which ty is
        built on) starts the statement's range at the first decorator's ``@``.
        Realign to that ``@`` so the ``(start, end)`` lookup hits; otherwise
        every decorated class or function (e.g. ``@dataclass``) resolves to no
        type.
        """
        decorators = getattr(node, 'decorator_list', None)
        if decorators:
            first = decorators[0]
            line = self._source_lines[first.lineno - 1] if first.lineno <= len(self._source_lines) else ""
            at_col = line.rfind('@', 0, first.col_offset)
            if at_col != -1:
                return self._pos_to_byte_offset(first.lineno, at_col)
        return self._pos_to_byte_offset(node.lineno, node.col_offset)  # ty: ignore[unresolved-attribute]  # AST nodes with lineno always have col_offset

    def _resolve_type(self, type_id: int) -> Optional[JavaType]:
        """Resolve a type ID to a JavaType, caching it so the same type_id returns the
        same object. A cycle's back-references get a placeholder (see
        :meth:`_cycle_placeholder`)."""
        if type_id in self._type_id_cache:
            return self._type_id_cache[type_id]

        if type_id in self._resolving_type_ids:
            return self._cycle_placeholder(type_id, self._cycle_placeholders)

        descriptor = self._type_registry.get(type_id)
        if not descriptor:
            return None

        self._resolving_type_ids.add(type_id)
        try:
            result = self._descriptor_to_java_type(descriptor)
        finally:
            self._resolving_type_ids.discard(type_id)

        if result is None:
            return None

        return self._settle_cycle(type_id, result, self._cycle_placeholders,
                                  self._type_id_cache, copy_members=True)

    def _cycle_placeholder(self, type_id: int,
                           placeholders: Dict[int, JavaType.Class]) -> JavaType:
        """The back-reference handed out for a cycle through ``type_id``, completed by
        :meth:`_settle_cycle`. A union cannot be completed into a Class, so a
        back-reference to one is Unknown."""
        if self._aliased_kind(type_id) == 'union':
            return _UNKNOWN
        if type_id not in placeholders:
            placeholder = JavaType.Class()
            placeholder._flags_bit_map = 0
            placeholder._kind = JavaType.FullyQualified.Kind.Class
            placeholder._fully_qualified_name = ''
            placeholders[type_id] = placeholder
        return placeholders[type_id]

    def _aliased_kind(self, type_id: int) -> Optional[str]:
        """The descriptor kind ``type_id`` denotes, seen through type aliases."""
        seen = set()
        descriptor = self._type_registry.get(type_id)
        while descriptor and descriptor.get('kind') == 'typeAlias':
            value_id = descriptor.get('valueType')
            if value_id is None or value_id in seen:
                break
            seen.add(value_id)
            descriptor = self._type_registry.get(value_id)
        return descriptor.get('kind') if descriptor else None

    @staticmethod
    def _settle_cycle(type_id: int, result: JavaType, placeholders: Dict[int, JavaType.Class],
                      cache: Dict[int, Any], copy_members: bool) -> JavaType:
        """Cache what ``type_id`` resolved to. A cycle's Class placeholder takes on a Class
        result in place; other results cannot, so the back-reference keeps the raw class
        (if any) and the id resolves to the result. A result still pending as an outer
        frame's placeholder stays uncached, so the next lookup gets the finished type."""
        placeholder = placeholders.pop(type_id, None)
        if placeholder is not None:
            if isinstance(result, JavaType.Class):
                placeholder._fully_qualified_name = result.fully_qualified_name
                placeholder._kind = result._kind
                for attr in (('_supertype', '_methods', '_type_parameters', '_interfaces',
                              '_members', '_owning_class', '_annotations') if copy_members else ()):
                    val = getattr(result, attr, None)
                    if val is not None:
                        setattr(placeholder, attr, val)
                cache[type_id] = placeholder
                return placeholder
            if isinstance(result, JavaType.Parameterized) and \
                    hasattr(result._type, 'fully_qualified_name'):
                placeholder._fully_qualified_name = result._type.fully_qualified_name
        if any(result is p for p in placeholders.values()):
            return result
        cache[type_id] = result
        return result

    def _class_fqn(self, descriptor: Dict[str, Any], name_key: str = 'className') -> str:
        """The fully-qualified name a class-bearing descriptor is keyed by.

        ty's ``qualifiedName`` is the dotted path of the enclosing modules *and*
        classes, so it is authoritative where present; ``moduleName`` alone leaves
        a nested class named as if it were top-level. ``builtins`` is stripped
        either way, keeping ``int`` and ``list`` unqualified.
        """
        qualified = descriptor.get('qualifiedName')
        member = descriptor.get('memberName') or (
            descriptor.get('name') if descriptor.get('kind') in _FUNCTION_KINDS else None)
        if qualified and member:
            # The descriptor names a member — an enum member, a method — but the type
            # wanted is its owning class, one segment up. Only trust the reduction when
            # that segment really is `className`, so an enum member sharing its class's
            # name (`class Color(Enum): Color = 1`) doesn't strip the class away.
            owner, _, last = qualified.rpartition('.')
            class_name = descriptor.get('className')
            if last == member:
                qualified = (owner if class_name and owner.rsplit('.', 1)[-1] == class_name
                             else None)
        if qualified:
            return (qualified[len('builtins.'):]
                    if qualified.startswith('builtins.') else qualified)
        # Not every descriptor kind carries `qualifiedName`: `function`, `boundMethod`
        # and `knownInstance` never do, and a few instances and TypedDicts lack it too.
        name = descriptor.get(name_key) or ''
        if not name:
            return ''
        module_name = descriptor.get('moduleName')
        if module_name and module_name != 'builtins':
            return f"{module_name}.{name}"
        return name

    def _resolved_class(self, descriptor: Dict[str, Any],
                        fqn: str) -> Optional[JavaType.Class]:
        """The enriched classLiteral naming this descriptor's class, if there is one.

        A ``classId`` on the descriptor names that class outright, so it is
        authoritative for the FQN even when the descriptor's own name is less
        qualified. The by-simple-name index is a guess — two modules may declare
        the same class name — so a match found that way is used only when its FQN
        agrees with ``fqn`` — or when ``fqn`` is the bare class name, which the
        index hit can only improve on.
        """
        class_name = descriptor.get('className', '')
        class_id = descriptor.get('classId')
        authoritative = class_id is not None
        if class_id is None:
            class_id = self._class_literal_index.get(class_name)
        if class_id is None:
            return None
        resolved = self._resolve_type(class_id)
        # An empty name is a placeholder mid-cycle, which cannot name the class yet.
        if not isinstance(resolved, JavaType.Class) or not resolved.fully_qualified_name:
            return None
        if authoritative or resolved.fully_qualified_name == fqn or fqn == class_name:
            return resolved
        return None

    def _descriptor_to_java_type(self, descriptor: Dict[str, Any]) -> Optional[JavaType]:
        """Convert a ty-types TypeDescriptor to a JavaType."""
        kind = descriptor.get('kind')

        if kind == 'instance':
            class_name = descriptor.get('className', '')
            if class_name in _PYTHON_PRIMITIVES:
                return _PYTHON_PRIMITIVES[class_name]

            module_name = descriptor.get('moduleName')

            # Prefer the classLiteral, which carries kind/supertypes/methods. Shared
            # with the declaring-type path so an expression and its declaring type
            # cannot drift apart.
            base_class = self._class_reference(descriptor)

            # `tuple` has a single generic parameter, so typeArgs conflates
            # `tuple[int, str]` with `tuple[int | str, ...]`. Subclasses inherit
            # elements from `tuple` without being generic, so only `tuple` takes them.
            # A homogeneous (`T, ...`) element is an array of `T`, as a Java varargs
            # parameter is, which keeps `tuple[int, ...]` apart from `tuple[int]`.
            tuple_elements = (descriptor.get('tupleElements')
                              if class_name == 'tuple' and module_name == 'builtins'
                              else None)
            if isinstance(tuple_elements, list):
                args = [(element.get('typeId'), element.get('kind') == 'homogeneous')
                        for element in tuple_elements if isinstance(element, dict)]
            else:
                args = [(arg_id, False) for arg_id in descriptor.get('typeArgs') or []]

            resolved_args: List[JavaType] = []
            for arg_id, homogeneous in args:
                arg_type = self._resolve_type(arg_id) if arg_id is not None else None
                if arg_type is not None:
                    resolved_args.append(JavaType.Array(_elem_type=arg_type)
                                         if homogeneous else arg_type)
            if resolved_args:
                param = JavaType.Parameterized()
                param._type = base_class
                param._type_parameters = resolved_args
                return param

            return base_class

        elif kind == 'intLiteral':
            return JavaType.Primitive.Int

        elif kind == 'boolLiteral':
            return JavaType.Primitive.Boolean

        elif kind in ('stringLiteral', 'literalString'):
            return JavaType.Primitive.String

        elif kind == 'bytesLiteral':
            return self._class_reference({'className': 'bytes', 'moduleName': 'builtins'})

        elif kind == 'union':
            # `None` is a member like any other, so a recipe can tell `X | None` from `X`.
            resolved_bounds = []
            for member_id in descriptor.get('members', []):
                resolved = self._resolve_type(member_id)
                if resolved is not None:
                    resolved_bounds.append(resolved)
            if all(b is JavaType.Primitive.Null for b in resolved_bounds):
                return _UNKNOWN
            if len(resolved_bounds) == 1:
                return resolved_bounds[0]
            return JavaType.Union(_bounds=resolved_bounds)

        elif kind == 'module':
            return self._module_class(descriptor.get('moduleName', ''))

        elif kind in _FUNCTION_KINDS:
            # Use structured return type if available
            return_type_id = descriptor.get('returnType')
            if return_type_id is not None:
                result = self._resolve_type(return_type_id)
                if result is not None:
                    return result
            return _UNKNOWN

        elif kind == 'classRef':
            return self._create_class_type(self._class_fqn(descriptor))

        elif kind == 'classLiteral':
            fqn = self._class_fqn(descriptor)

            # Create a fresh JavaType.Class per type_id rather than deduplicating
            # by FQN. ty-types can emit multiple classLiterals with the same FQN
            # (e.g., class Pair(namedtuple('Pair', ...))) and collapsing them
            # would cause self-referential supertypes.
            class_type = JavaType.Class()
            class_type._flags_bit_map = 0
            class_type._fully_qualified_name = fqn
            class_type._kind = JavaType.FullyQualified.Kind.Class

            # Infer Kind from supertypes before resolving them
            supertypes = descriptor.get('supertypes', [])
            for st_id in supertypes:
                st_desc = self._type_registry.get(st_id)
                if st_desc:
                    st_kind = st_desc.get('kind')
                    st_name = st_desc.get('className', '')
                    if st_kind in ('classLiteral', 'classRef') and st_name == 'Enum':
                        class_type._kind = JavaType.FullyQualified.Kind.Enum
                        break
                    elif st_kind == 'specialForm' and st_desc.get('name', '') == 'typing.Protocol':
                        class_type._kind = JavaType.FullyQualified.Kind.Interface
                        break

            # Populate supertypes: first → _supertype, rest → _interfaces
            namesakes: List[JavaType.FullyQualified] = []
            if supertypes:
                resolved = [self._resolve_type(st_id) for st_id in supertypes]
                bases, namesakes = _without_namesakes(fqn, [st for st in resolved if isinstance(st, JavaType.FullyQualified)])
                if bases and isinstance(resolved[0], JavaType.FullyQualified):
                    class_type._supertype = bases[0]
                    bases = bases[1:]
                if bases:
                    class_type._interfaces = bases

            # Populate type parameters from typeVar descriptors
            type_params = descriptor.get('typeParameters', [])
            if type_params and getattr(class_type, '_type_parameters', None) is None:
                resolved_type_params = []
                for tp_id in type_params:
                    tp_type = self._resolve_type(tp_id)
                    if tp_type is not None:
                        resolved_type_params.append(tp_type)
                if resolved_type_params:
                    class_type._type_parameters = resolved_type_params

            # ty lists each class-body name for both its declaration and its
            # binding. The first entry that maps to a method or a member claims
            # the name, so the declaration wins and a name lands in one list.
            # A method takes the attribute's name because an alias such as
            # `__rmul__ = __mul__` shares its function's descriptor.
            # An attribute assigned through `self` is a member even when its value
            # is callable, because Python binds no instance attribute as a method.
            methods = []
            variables = []
            seen_names = set()
            for member in descriptor.get('members', []):
                member_name = member.get('name')
                member_type_id = member.get('typeId')
                if not member_name or member_type_id is None or member_name in seen_names:
                    continue
                member_desc = self._type_registry.get(member_type_id)
                if member_desc is None:
                    continue
                kind = member_desc.get('kind')
                instance_attribute = member.get('instanceAttribute', False)
                if kind in _FUNCTION_KINDS and not instance_attribute:
                    method = self._create_method_from_descriptor(
                        member_desc, class_type, name=member_name)
                    if method is None:
                        continue
                    methods.append(method)
                else:
                    if kind == 'property':
                        # A property is a field typed by what its getter returns.
                        field_type_id = member_desc.get('getter')
                    elif instance_attribute or self._is_variable_descriptor(member_desc):
                        field_type_id = member_type_id
                    else:
                        continue
                    # A member typed as the owning class resolves through
                    # `_resolve_type`'s cycle guard.
                    member_type = self._resolve_type(field_type_id) if field_type_id is not None else None
                    if member_type is None:
                        continue
                    variables.append(JavaType.Variable(
                        _name=member_name, _type=member_type, _owner=class_type))
                seen_names.add(member_name)
            class_type._methods = methods or None
            class_type._members = variables or None
            _fold_namesakes(class_type, namesakes)

            return class_type

        elif kind == 'typedDict':
            # Map a TypedDict to a nominal class type by name and populate its
            # members from the descriptor's `fields`. Each field carries its own
            # `name` and `typeId` (the same shape as a classLiteral member), so
            # we reuse the variable-building path. Two TypedDicts sharing a name
            # within a file collapse (see _typed_dict_key).
            #
            # We still drop the PEP 728 `closed` / `extraItems` openness fields
            # and the per-field `required` / `readOnly` flags; and linking a
            # subscript use `m["name"]` back to its field declaration (a
            # J.ArrayAccess LST change) remains deferred — that value type is
            # already attributed on the access node.
            name = descriptor.get('name', '')
            if not name:
                return _UNKNOWN
            class_type = self._create_class_type(
                self._class_fqn(descriptor, 'name'), shallow=False,
                cache_key=self._typed_dict_key(descriptor, name))
            fields = descriptor.get('fields', [])
            if fields and getattr(class_type, '_members', None) is None:
                variables = []
                seen_names = set()
                for field in fields:
                    if not isinstance(field, dict):
                        continue
                    field_name = field.get('name')
                    field_type_id = field.get('typeId')
                    if not field_name or field_type_id is None or field_name in seen_names:
                        continue
                    field_type = self._resolve_type(field_type_id)
                    if field_type is None:
                        continue
                    seen_names.add(field_name)
                    variables.append(JavaType.Variable(
                        _name=field_name, _type=field_type, _owner=class_type))
                if variables:
                    class_type._members = variables
            return class_type

        elif kind == 'subclassOf':
            # `subclassOf X` is ty's representation of `type[X]`: a *class
            # object*, not an instance of X. Model it as `type[X]` so it stays
            # distinct from an instance of X (see _make_class_object_type).
            base_id = descriptor.get('base')
            if base_id is not None:
                result = self._resolve_type(base_id)
                if result is not None:
                    return self._make_class_object_type(result)
            return _UNKNOWN

        elif kind == 'typeForm':
            # PEP 747 TypeForm[T] (ty-types >= 0.0.44): a type expression used as
            # a runtime value. Like `subclassOf` (`type[X]`), the value is the
            # type T, not an instance of T, so wrap it as a class object.
            type_arg_id = descriptor.get('typeArgument')
            if type_arg_id is not None:
                result = self._resolve_type(type_arg_id)
                if result is not None:
                    return self._make_class_object_type(result)
            return _UNKNOWN

        elif kind == 'newType':
            if descriptor.get('name'):
                return self._create_class_type(self._class_fqn(descriptor, 'name'))
            return _UNKNOWN

        elif kind == 'intersection':
            for member_id in descriptor.get('positive', []):
                result = self._resolve_type(member_id)
                if result is not None:
                    return result
            return _UNKNOWN

        elif kind in ('dynamic', 'never'):
            return _UNKNOWN

        elif kind in ('enumLiteral', 'enumComplement'):
            # An enum member is keyed by its enum *class*, so that a member reference
            # and the class itself resolve to the same FQN.
            class_type = self._class_reference(descriptor)
            class_type._kind = JavaType.FullyQualified.Kind.Enum
            return class_type

        elif kind == 'property':
            return _UNKNOWN

        elif kind == 'specialForm':
            name = descriptor.get('name', '')
            if name:
                return self._create_class_type(name)
            return _UNKNOWN

        elif kind == 'knownInstance':
            fqn = _KNOWN_INSTANCE_FQNS.get(descriptor.get('knownInstanceKind', ''))
            if fqn is None:
                # `ty_extensions` is ty's own vocabulary, which no importable module exports.
                module = descriptor.get('moduleName')
                fqn = self._class_fqn(descriptor) if module and module != 'ty_extensions' else ''
                if not fqn:
                    return _UNKNOWN
            return self._create_class_type(fqn)

        elif kind == 'typeAlias':
            # Resolve through to the underlying value type when available
            value_type_id = descriptor.get('valueType')
            if value_type_id is not None:
                result = self._resolve_type(value_type_id)
                if result is not None:
                    return result
            # Fall back to creating a class from the alias name
            if descriptor.get('name'):
                return self._create_class_type(self._class_fqn(descriptor, 'name'))
            return _UNKNOWN

        elif kind == 'typeVar':
            name = descriptor.get('name', '')
            if not name:
                return _UNKNOWN
            variance_str = descriptor.get('variance', 'invariant')
            variance_map = {
                'covariant': JavaType.GenericTypeVariable.Variance.Covariant,
                'contravariant': JavaType.GenericTypeVariable.Variance.Contravariant,
            }
            variance = variance_map.get(variance_str, JavaType.GenericTypeVariable.Variance.Invariant)
            bounds = None
            upper_bound_id = descriptor.get('upperBound')
            if upper_bound_id is not None:
                bound_type = self._resolve_type(upper_bound_id)
                if bound_type is not None:
                    bounds = [bound_type]
            # Use constraints as bounds if no upper bound
            if bounds is None:
                constraint_ids = descriptor.get('constraints', [])
                if constraint_ids:
                    resolved_constraints = []
                    for c_id in constraint_ids:
                        c_type = self._resolve_type(c_id)
                        if c_type is not None:
                            resolved_constraints.append(c_type)
                    if resolved_constraints:
                        bounds = resolved_constraints
            return JavaType.GenericTypeVariable(_name=name, _variance=variance, _bounds=bounds)

        else:
            return _UNKNOWN

    def close(self) -> None:
        """Clean up temporary files."""
        if self._temp_file and self._temp_file.exists():
            try:
                self._temp_file.unlink()
            except OSError:
                pass

    def type(self, node: ast.AST) -> Optional[JavaType]:
        """Get the expression type for an AST node.

        For call expressions this returns the return type of the call,
        NOT a JavaType.Method. Use method_invocation_type() when you
        need the full method signature.

        Args:
            node: The AST node to get the type for.

        Returns:
            The JavaType for the node, or None if the type cannot be determined.
        """
        if isinstance(node, ast.Constant):
            return self._constant_type(node)

        # Try to look up in ty-types index
        type_id = self._lookup_type_id(node)
        if type_id is not None:
            return self._resolve_type(type_id)

        return None

    def declared_class_type(self, node: ast.ClassDef, decorators: Sequence[ast.expr],
                            enclosing_scopes: Sequence[ast.ClassDef | ast.FunctionDef |
                                                       ast.AsyncFunctionDef]) -> Optional[JavaType.Class]:
        """The class constructed by ``node``, distinct from the value its decorators bind."""
        type_id = self._lookup_type_id(node)
        if type_id is None:
            return None

        module_name = self._source_module_name()
        class_path = '.'.join(
            scope.name if isinstance(scope, ast.ClassDef) else f"<locals of function '{scope.name}'>"
            for scope in enclosing_scopes
        )
        fqn = f"{module_name}.{class_path}" if module_name else class_path
        reported = self._resolve_type(type_id)
        candidates = reported.bounds if isinstance(reported, JavaType.Union) else [reported]
        declared = next((
            candidate for candidate in candidates
            if isinstance(candidate, JavaType.Class) and candidate.fully_qualified_name == fqn
        ), None)
        if declared is None:
            declared = self._class_of_methods(node)
        if declared is None:
            cache_key = fqn if module_name else f"{self._file_path}#{class_path}"
            declared = self._create_class_type(fqn, shallow=False, cache_key=cache_key)
            if declared.supertype is None:
                bases = [base_type for base_type in map(self.type, node.bases)
                         if isinstance(base_type, JavaType.FullyQualified)
                         and not isinstance(base_type, JavaType.Unknown)]
                bases, namesakes = _without_namesakes(fqn, bases)
                if bases:
                    declared._supertype = bases[0]
                    declared._interfaces = bases[1:] or None
                _fold_namesakes(declared, namesakes)

        annotations = []
        for decorator in decorators:
            decorator_type = self.decorator_type(decorator)
            if isinstance(decorator_type, JavaType.FullyQualified):
                annotations.append(JavaType.Annotation(_type=decorator_type))
        declared._annotations = annotations or None
        return declared

    def _class_of_methods(self, node: ast.ClassDef) -> Optional[JavaType.Class]:
        """The class ty declares the methods of ``node``'s body on.
        ty sends a class's own type only where something else refers to it, as a method does."""
        for statement in node.body:
            if not isinstance(statement, (ast.FunctionDef, ast.AsyncFunctionDef)):
                continue
            type_id = self._lookup_type_id(statement)
            descriptor = self._type_registry.get(type_id) if type_id is not None else None
            declaring_id = descriptor.get('declaringClassId') if descriptor else None
            if declaring_id is not None:
                declaring = self._resolve_type(declaring_id)
                if isinstance(declaring, JavaType.Class):
                    return declaring
        return None

    def _source_module_name(self) -> Optional[str]:
        """The module that owns declarations in this source, when ty exposes one."""
        if self._source_module_searched:
            return self._source_module
        self._source_module_searched = True
        for type_id, node_kind in self._node_index.values():
            declared_kind = _DECLARED_KINDS.get(node_kind)
            if declared_kind is None:
                continue
            descriptor = self._type_registry.get(type_id)
            if descriptor is None or descriptor.get('kind') != declared_kind:
                continue
            module_name = descriptor.get('moduleName')
            if module_name and module_name != 'builtins':
                self._source_module = _ALIASED_MODULES.get(module_name, module_name)
                break
        return self._source_module

    def is_field_specifier_call(self, node: ast.expr) -> bool:
        """Whether ty typed ``node`` as a dataclass field-specifier call, which it
        models as its ``dataclasses.Field`` marker rather than the call's value."""
        descriptor = self._descriptor_of(node)
        return (descriptor.get('kind') == 'knownInstance'
                and descriptor.get('knownInstanceKind') == 'Field')

    def string_annotation_type(self, node: ast.Constant) -> Optional[JavaType]:
        """The type a string in a type slot denotes, rather than ``str``.

        ty resolves the annotation and reports the result on the string literal's own
        range, which :meth:`type` never reaches because a constant short-circuits to
        the type of its own value.
        """
        type_id = self._lookup_type_id(node)
        return self._resolve_type(type_id) if type_id is not None else None

    def _constant_type(self, node: ast.Constant) -> Optional[JavaType]:
        """Get the type for a constant/literal node."""
        if isinstance(node.value, str):
            return JavaType.Primitive.String
        elif isinstance(node.value, bool):
            return JavaType.Primitive.Boolean
        elif isinstance(node.value, int):
            # A Python int is arbitrary precision, so magnitude alone decides the box a
            # consumer receives the value in, and a cast on the type only holds if the
            # type names that box.
            if -2 ** 31 <= node.value < 2 ** 31:
                return JavaType.Primitive.Int
            return JavaType.Primitive.Long if -2 ** 63 <= node.value < 2 ** 63 else JavaType.Primitive.None_
        elif isinstance(node.value, float):
            return JavaType.Primitive.Double
        elif isinstance(node.value, (bytes, complex)):
            # A literal's type slot holds a JavaType.Primitive, and J.Literal#withType
            # drops a class type put there.
            return JavaType.Primitive.None_
        elif node.value is None:
            return JavaType.Primitive.Null
        return None

    def _is_variable_descriptor(self, descriptor: Dict[str, Any]) -> bool:
        """Check if a type descriptor represents a variable (not a function, class, or module)."""
        kind = descriptor.get('kind')
        return kind not in _FUNCTION_KINDS and kind not in ('module', 'classLiteral', 'classRef')

    def name_type_info(self, node: ast.Name) -> Tuple[Optional[JavaType], Optional[JavaType.Variable]]:
        """Get expression type and variable type for a name reference.

        Returns (expression_type, variable_field_type).
        """
        type_id = self._lookup_type_id(node)
        if type_id is None:
            return None, None

        expr_type = self._resolve_type(type_id)
        descriptor = self._type_registry.get(type_id)
        if descriptor and self._is_variable_descriptor(descriptor):
            binding = self._lookup_binding(node)
            return expr_type, self._shared_variable(binding, node.id, expr_type,
                                                    self._variable_owner(node, binding))
        return expr_type, None

    def param_type_info(self, node: ast.arg, stars: int = 0
                        ) -> Tuple[Optional[JavaType], Optional[JavaType.Variable]]:
        """Get expression type and variable type for a function parameter.

        ``stars`` is 1 for a ``*args`` and 2 for a ``**kwargs`` parameter.

        Returns (expression_type, variable_field_type).
        """
        if stars:
            star_range = self._star_param_range(node, stars)
            match = self._node_index.get(star_range) if star_range else None
            expr_type = self._resolve_type(match[0]) if match else None
            binding = self._binding_index.get(star_range) if star_range else None
        else:
            expr_type = self.type(node)
            binding = self._lookup_binding(node)
        if expr_type is None:
            return None, None
        return expr_type, self._shared_variable(binding, node.arg, expr_type,
                                                self._variable_owner(node, binding))

    def _variable_owner(self, node: Union[ast.Name, ast.arg],
                        binding: Optional[Dict[str, Any]]) -> Optional[JavaType]:
        """The function, class or module whose scope binds ``binding``'s variable, as a Java
        method owns its locals. A lambda or comprehension has no JavaType, so the scope around it
        owns its variables, as the enclosing method owns a Java lambda's parameters.

        ty's ``qualifiedName`` cannot tell two functions of one name apart, so its path picks
        among the scopes around ``node``, one of which binds the name."""
        if binding is None:
            return None
        module, qualified = binding.get('definedIn'), binding.get('qualifiedName')
        if not module or not qualified or not qualified.startswith(f"{module}."):
            return None
        segments = qualified[len(module) + 1:].split('.')[:-1]
        while segments and segments[-1] in _UNOWNED_SEGMENTS:
            segments.pop()
        if not segments:
            return self._module_class(module)
        if self._scope_chain_index is None:
            tree = self._module_ast()
            self._scope_chain_index = _scope_chains(tree) if tree is not None else {}
        chain = self._scope_chain_index.get((_start(node), _end(node)), ())
        scopes = chain[:len(segments)]
        if [_scope_segment(scope) for scope in scopes] != segments:
            return None
        scope = scopes[-1]
        if isinstance(scope, ast.ClassDef):
            key = (_start(scope), _end(scope))
            if key not in self._class_owners:
                self._class_owners[key] = self.declared_class_type(scope, scope.decorator_list, [
                    s for s in scopes if isinstance(s, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef))])
            return self._class_owners[key]
        if isinstance(scope, (ast.FunctionDef, ast.AsyncFunctionDef)):
            return self.method_declaration_type(scope)
        return None

    def _star_param_range(self, node: ast.arg, stars: int) -> Optional[Tuple[int, int]]:
        """``ast`` starts a ``*args`` or ``**kwargs`` parameter at its name and ty at its
        stars, which a line break or a comment may part from the name. ty's parameter is the
        node that ends where ``node`` does and starts at the stars nearest before its name."""
        if node.end_lineno is None or node.end_col_offset is None:
            return None
        if self._node_starts_by_end is None:
            self._node_starts_by_end = {}
            for start, end in self._node_index:
                self._node_starts_by_end.setdefault(end, []).append(start)
        name_start = self._pos_to_byte_offset(node.lineno, node.col_offset)
        end = self._pos_to_byte_offset(node.end_lineno, node.end_col_offset)
        start = max((s for s in self._node_starts_by_end.get(end, ()) if s < name_start), default=None)
        if start is None:
            return None
        line = bisect.bisect_right(self._line_byte_offsets, start) - 1
        col = start - self._line_byte_offsets[line]
        stars_text = self._source_lines[line].encode('utf-8')[col:col + stars]
        return (start, end) if stars_text == b'*' * stars else None

    def attribute_type_info(self, node: ast.Attribute,
                            receiver_type: Optional[JavaType] = None
                            ) -> Tuple[Optional[JavaType], Optional[JavaType.Variable]]:
        """Get expression type and variable type for an attribute access.

        Returns (expression_type, variable_field_type).
        """
        type_id = self._lookup_type_id(node)
        if type_id is None:
            return None, None

        expr_type = self._resolve_type(type_id)
        descriptor = self._type_registry.get(type_id)
        if descriptor and self._is_variable_descriptor(descriptor):
            return expr_type, self._shared_variable(self._lookup_binding(node), node.attr, expr_type,
                                                    receiver_type)
        return expr_type, None

    def _shared_variable(self, binding: Optional[Dict[str, Any]], name: str, var_type: Optional[JavaType],
                         owner: Optional[JavaType] = None) -> JavaType.Variable:
        """The one Variable for the variable ``binding`` names, typed ``var_type`` as narrowed
        where it is referenced.

        ty's symbol id identifies a name's variable, and an owner identifies an attribute as a
        class does a field. An owner of unknown type identifies nothing. Types are keyed by
        identity, as in ``_shared_method``."""
        symbol_id = binding.get('symbolId') if binding is not None else None
        if symbol_id is None and (owner is None or isinstance(owner, JavaType.Unknown)):
            return JavaType.Variable(_name=name, _type=var_type, _owner=owner)
        key = (symbol_id, id(owner), name, id(var_type))
        variable = self._variable_cache.get(key)
        if variable is None:
            variable = JavaType.Variable(_name=name, _type=var_type, _owner=owner)
            self._variable_cache[key] = variable
        return variable

    def decorator_type(self, node: ast.expr) -> Optional[JavaType]:
        """The type naming the decorator ``node`` applies, the way Java names an
        annotation: the decorating function or class itself, under the module defining
        it — not the type applying it returns.

        A decorator no descriptor names is named by where it is bound.
        """
        type_id = self._lookup_type_id(node)
        descriptor = self._type_registry.get(type_id) if type_id is not None else None
        if descriptor is not None:
            if descriptor.get('kind') == 'classLiteral':
                # A classLiteral carries the class body; an FQN alone mints a shell
                return self._resolve_type(type_id)
            name = descriptor.get('name')
            module = descriptor.get('moduleName')
            if descriptor.get('kind') in _FUNCTION_KINDS and module and name \
                    and not descriptor.get('className'):
                return self._create_class_type(
                    f"{_ALIASED_MODULES.get(module, module)}.{name}")
        bound = self._binding_owner(node)
        fqn = (f"{_ALIASED_MODULES.get(bound[0], bound[0])}.{bound[1]}" if bound
               else self._import_binding_fqn(node))
        if fqn:
            return self._create_class_type(fqn)
        return self.type(node)

    def _binding_owner(self, node: ast.expr) -> Optional[Tuple[str, str]]:
        """The ``(module, symbol)`` ty binds a reference to, following re-export chains to
        where the symbol is declared.
        """
        binding = self._lookup_binding(node)
        if binding is None:
            return None
        module, qualified = binding.get('definedIn'), binding.get('qualifiedName')
        if not module or not qualified or not qualified.startswith(f"{module}."):
            return None
        symbol = qualified[len(module) + 1:]
        # Only what the module itself declares. A deeper path is a class member, owned by
        # that class rather than the module — `"".join` binds `builtins.str.join` — or is
        # under a scope `qualifiedName` spells as ty does (`<locals of function 'f'>`).
        return (module, symbol) if '.' not in symbol else None

    def _lookup_binding(self, node: ast.AST) -> Optional[Dict[str, Any]]:
        """The BindingInfo ty attached to ``node``, by byte range."""
        end_lineno = getattr(node, 'end_lineno', None)
        end_col_offset = getattr(node, 'end_col_offset', None)
        if getattr(node, 'lineno', None) is None or end_lineno is None or end_col_offset is None:
            return None
        return self._binding_index.get(
            (self._decorated_start(node), self._pos_to_byte_offset(end_lineno, end_col_offset)))

    def _import_binding_fqn(self, node: ast.expr) -> Optional[str]:
        """The FQN an unshadowed module-level import gives ``node``'s written name."""
        suffix: List[str] = []
        while isinstance(node, ast.Attribute):
            suffix.append(node.attr)
            node = node.value
        if not isinstance(node, ast.Name):
            return None
        bound = self._import_bindings().get(node.id)
        if bound and self._shadowed(node):
            return None
        return '.'.join([bound, *reversed(suffix)]) if bound else None

    def _import_bindings(self, package: Optional[str] = None) -> Dict[str, str]:
        """The FQN each resolvable module-level import names, keyed by the
        name it binds, minus every name another binding reaches the whole file with. A
        binding that reaches only some references is :meth:`_shadowed`'s to report. The same
        scan yields the ``from M import f`` bindings that :meth:`_bound_from_import_member` reads.

        Python binds a name once per scope, so an import nothing else rebinds says what a
        reference to that name means whether or not ty could type it.
        """
        if self._import_binding_index is None:
            tree = self._module_ast()
            bindings: Dict[str, str] = {}
            members: Dict[str, Tuple[str, str]] = {}
            module_scope = list(_module_scope_statements(tree.body if tree else ()))
            module_level_aliases = {id(alias) for stmt in module_scope
                                    if isinstance(stmt, (ast.Import, ast.ImportFrom))
                                    for alias in stmt.names}
            if tree is not None:
                self._shadowed_names, self._shadow_regions = \
                    _scope_bindings(tree, module_level_aliases)
            shadowed = set(self._shadowed_names)

            def bind(name: str, fqn: Optional[str]) -> None:
                # `import a.b` after `import a` re-binds the root to the same FQN
                if fqn is None or bindings.get(name, fqn) != fqn:
                    shadowed.add(name)
                else:
                    bindings[name] = fqn

            for stmt in module_scope:
                if isinstance(stmt, (ast.Import, ast.ImportFrom)):
                    module = stmt.module if isinstance(stmt, ast.ImportFrom) else None
                    if isinstance(stmt, ast.ImportFrom) and stmt.level:
                        try:
                            module = resolve_name('.' * stmt.level + (module or ''), package) if package else None
                        except ImportError:
                            module = None
                    for alias in stmt.names:
                        if isinstance(stmt, ast.Import):
                            # A non-aliased `import a.b` binds the root package `a`
                            root = alias.name.split('.')[0]
                            bind(alias.asname or root, alias.name if alias.asname else root)
                        elif alias.name == '*':
                            # A star import can bind any name, so nothing here is decidable
                            self._import_binding_index = {}
                            self._from_import_member_index = {}
                            return self._import_binding_index
                        elif module is None:
                            bind(alias.asname or alias.name, None)
                        else:
                            bind(alias.asname or alias.name, f"{module}.{alias.name}")
                            members[alias.asname or alias.name] = (module, alias.name)

            self._import_binding_index = {name: fqn for name, fqn in bindings.items()
                                          if name not in shadowed}
            self._from_import_member_index = {name: member for name, member in members.items()
                                              if name not in shadowed}
        return self._import_binding_index

    def _shadowed(self, node: ast.Name) -> bool:
        """Whether a binding other than this file's module-level imports reaches ``node``."""
        self._import_bindings()
        if node.id in self._shadowed_names:
            return True
        position = _start(node)
        return any(start <= position <= end
                   and not any(h_start <= position <= h_end for h_start, h_end in hidden)
                   for start, end, hidden in self._shadow_regions.get(node.id, ()))

    def _bound_from_import_member(self, node: ast.expr) -> Optional[Tuple[str, str]]:
        """The ``(module, member)`` an unshadowed module-level ``from M import f`` binds
        ``node``'s name to. A receiver-less call spells the binding's name, which an alias
        makes different from the member's, so both halves come from the import.
        """
        if not isinstance(node, ast.Name):
            return None
        self._import_bindings()
        member = (self._from_import_member_index or {}).get(node.id)
        return None if member is None or self._shadowed(node) else member

    def import_alias_type(self, node: ast.alias) -> Optional[JavaType]:
        """The type of the symbol an import name binds, named under the module defining
        it — the module a call to it names too, whichever module the source imported
        through. Functions become a whole :class:`JavaType.Method`, not the return type
        expression positions use, so that callers can derive an FQN from declaring type
        plus name.
        """
        type_id = self._lookup_type_id(node)
        if type_id is None:
            return None
        descriptor = self._type_registry.get(type_id)
        if descriptor is None:
            return None
        kind = descriptor.get('kind')
        if kind == 'module':
            module_name = descriptor.get('moduleName', '')
            # ty types a non-aliased dotted `import a.b.c` as the bound root
            # package `a`, while the qualid names the full dotted path.
            if not node.asname and '.' in node.name and node.name != module_name:
                module_name = node.name
            return self._module_class(module_name) if module_name else None
        if kind in _FUNCTION_KINDS:
            return self._create_method_from_descriptor(
                descriptor, self._get_declaration_declaring_type(descriptor))
        return self._resolve_type(type_id)

    def method_declaration_type(self, node: ast.FunctionDef) -> Optional[JavaType.Method]:
        """Get the method type for a function/method declaration.

        Builds a JavaType.Method from the function's type descriptor when
        available (parameters + returnType fields), falling back to resolving
        parameter annotations and return annotation individually via ty-types.

        Args:
            node: The ast.FunctionDef or ast.AsyncFunctionDef node.

        Returns:
            A JavaType.Method, or None if types cannot be determined.
        """
        key = (_start(node), _end(node))
        if key not in self._method_declaration_types:
            self._method_declaration_types[key] = self._new_method_declaration_type(node)
        return self._method_declaration_types[key]

    def _new_method_declaration_type(self, node: ast.FunctionDef) -> Optional[JavaType.Method]:
        # First try: use structured data from the function descriptor
        type_id = self._lookup_type_id(node)
        if type_id is not None:
            descriptor = self._type_registry.get(type_id)
            if descriptor and descriptor.get('kind') in _FUNCTION_KINDS:
                # If the descriptor has parameters/returnType, use them directly
                params = descriptor.get('parameters')
                ret_id = descriptor.get('returnType')
                if params is not None or ret_id is not None:
                    return self._method_from_function_descriptor(
                        descriptor, node.name, self._is_static_declaration(node, descriptor))

        # Fallback: build from individual parameter/return annotation types
        param_names: List[str] = []
        param_types: List[JavaType] = []
        for arg in node.args.args:
            if arg.arg in ('self', 'cls'):
                continue
            param_names.append(arg.arg)
            if arg.annotation is not None:
                t = self.type(arg.annotation)
                param_types.append(t if t is not None else _UNKNOWN)
            else:
                param_types.append(_UNKNOWN)

        return_type = None
        if node.returns is not None:
            return_type = self.type(node.returns)

        # Extract type parameter names from Python 3.12+ type_params
        type_param_names: List[str] = []
        for tp in getattr(node, 'type_params', []) or []:
            if hasattr(tp, 'name'):
                type_param_names.append(tp.name)

        if not param_names and return_type is None and not type_param_names:
            return None

        return JavaType.Method(
            _flags_bit_map=JavaType.Flag.Static if self._is_static_declaration(node, None) else 0,
            _declaring_type=None,
            _name=node.name,
            _return_type=return_type,
            _parameter_names=param_names if param_names else None,
            _parameter_types=param_types if param_types else None,
            _declared_formal_type_names=type_param_names if type_param_names else None,
        )

    @staticmethod
    def _is_static_declaration(node: ast.FunctionDef, descriptor: Optional[Dict[str, Any]]) -> bool:
        """A function declared outside a class is static, as is a static method or a classmethod."""
        if descriptor is not None and _is_module_function(descriptor):
            return True
        return any(isinstance(d, ast.Name) and d.id in ('staticmethod', 'classmethod')
                   for d in node.decorator_list)

    def _method_from_function_descriptor(
            self, descriptor: Dict[str, Any], name: str, static: bool
    ) -> JavaType.Method:
        """Build a JavaType.Method from a function descriptor with parameters/returnType."""
        param_names, param_types = self._process_method_params(
            descriptor.get('parameters', []))

        return_type = None
        ret_id = descriptor.get('returnType')
        if ret_id is not None:
            return_type = self._resolve_type(ret_id)

        type_param_names = self._extract_type_param_names(descriptor)

        return JavaType.Method(
            _flags_bit_map=JavaType.Flag.Static if static else 0,
            _declaring_type=self._get_declaration_declaring_type(descriptor),
            _name=name,
            _return_type=return_type,
            _parameter_names=param_names if param_names else None,
            _parameter_types=param_types if param_types else None,
            _declared_formal_type_names=type_param_names if type_param_names else None,
        )

    def _module_ast(self) -> Optional[ast.Module]:
        """This file's AST, parsed once, or None when the source doesn't parse."""
        if not self._module_ast_parsed:
            self._module_ast_parsed = True
            try:
                self._module_ast_tree = ast.parse(self._source)
            except SyntaxError:
                self._module_ast_tree = None
        return self._module_ast_tree

    def module_type(self, module_fqn: str) -> Optional[JavaType.Class]:
        """A JavaType.Class for the module itself: FQN = the module name, public
        top-level functions as methods, public top-level constants as members.

        This is the definition half of how the type model represents module-level
        API — attribution declares a reference like ``click.echo`` or ``os.sep``
        under a class named after the module (see
        ``_declaring_type_from_descriptor``), so an enumeration of the module's
        public types must define that class for such references to resolve.
        A re-exported callable (``from .utils import echo`` in ``__init__.py``) is a
        method of the module defining it, which is where attribution names it; a
        re-exported value is a member here, since a reference to it resolves through
        the module that binds it. The public surface is ``__all__`` when declared,
        else the non-underscore names. Returns None when the module has no public
        module-level symbols.
        """
        tree = self._module_ast()
        if tree is None:
            return None

        all_names = _module_all_names(tree)
        # Shallow until a body is found: promotion would advertise a defined
        # (rather than merely referenced) class even for an empty module.
        module_class = self._create_class_type(module_fqn)
        methods: Dict[str, JavaType.Method] = {}
        members: Dict[str, JavaType.Variable] = {}

        def add_binding(name: str, node: ast.AST, defines: bool = True) -> None:
            if not _is_public(name, all_names) or name in methods or name in members:
                return
            type_id = self._lookup_type_id(node)
            descriptor = self._type_registry.get(type_id)
            if descriptor is None:
                return
            if descriptor.get('kind') in _FUNCTION_KINDS:
                if not defines:
                    return
                method = self._create_method_from_descriptor(descriptor, module_class, name=name)
                if method is not None:
                    methods[name] = method
            elif self._is_variable_descriptor(descriptor):
                member_type = self._resolve_type(type_id)
                if member_type is not None:
                    members[name] = JavaType.Variable(
                        _name=name, _type=member_type, _owner=module_class)
            # classLiteral / module bindings keep their own FQN — not module members.

        for stmt in tree.body:
            if isinstance(stmt, (ast.FunctionDef, ast.AsyncFunctionDef)):
                add_binding(stmt.name, stmt)
            elif isinstance(stmt, ast.Assign):
                for target in stmt.targets:
                    if isinstance(target, ast.Name):
                        add_binding(target.id, target)
            elif isinstance(stmt, ast.AnnAssign) and isinstance(stmt.target, ast.Name):
                add_binding(stmt.target.id, stmt.target)
            elif isinstance(stmt, ast.ImportFrom):
                for alias in stmt.names:
                    if alias.name != '*':
                        add_binding(alias.asname or alias.name, alias, defines=False)
            # plain `import x` binds a module object, never module-level API

        if not methods and not members:
            return None
        # Promote in place, so references minted earlier from this file share the instance.
        module_class = self._create_class_type(module_fqn, shallow=False)
        module_class._methods = list(methods.values()) or None
        module_class._members = list(members.values()) or None
        return module_class

    def library_module_types(self, modules: List[Dict[str, Any]],
                             sources: Dict[str, Path]) -> Iterator[JavaType.Class]:
        symbols_by_module: Dict[str, Dict[str, int]] = {module['name']: {} for module in modules}
        imports: Dict[str, Dict[str, Tuple[str, str]]] = {}
        for module in modules:
            module_fqn = module['name']
            for symbol in module['symbols']:
                name, type_id = symbol['name'], symbol['typeId']
                descriptor = self._type_registry[type_id]
                if _is_module_function(descriptor):
                    # Calls to a re-export resolve to the function's defining module and name.
                    owner = descriptor.get('moduleName') or module_fqn
                    name = descriptor.get('name') or name
                elif descriptor.get('kind') == 'callable':
                    # Anonymous signatures carry no owner. Explicit imports supply it.
                    origin = self._library_callable_origin(module_fqn, name, sources, imports)
                    if origin is None:
                        continue
                    owner, name = origin
                else:
                    symbols_by_module[module_fqn][name] = type_id
                    continue
                if owner in symbols_by_module:
                    symbols_by_module[owner].setdefault(name, type_id)

        for module_fqn, symbols in symbols_by_module.items():
            module_type = self._module_type_from_symbols(module_fqn, symbols)
            if module_type is not None:
                yield module_type

    @staticmethod
    def _library_callable_origin(module_fqn: str, name: str, sources: Dict[str, Path],
                                 imports: Dict[str, Dict[str, Tuple[str, str]]]) -> Optional[Tuple[str, str]]:
        seen = set()
        while module_fqn in sources:
            binding = (module_fqn, name)
            if binding in seen:
                return None
            seen.add(binding)
            if module_fqn not in imports:
                source_file = sources[module_fqn]
                try:
                    source = source_file.read_text(encoding='utf-8')
                except (OSError, UnicodeDecodeError):
                    return None
                package = module_fqn if source_file.stem == '__init__' else module_fqn.rpartition('.')[0]
                mapping = PythonTypeMapping(source)
                mapping._import_bindings(package)
                imports[module_fqn] = mapping._from_import_member_index or {}
            target = imports[module_fqn].get(name)
            if target is None:
                break
            module_fqn, name = target
        return module_fqn, name

    def _module_type_from_symbols(self, module_fqn: str,
                                  symbols: Dict[str, int]) -> Optional[JavaType.Class]:
        module_class = self._create_class_type(module_fqn)
        methods: List[JavaType.Method] = []
        members: List[JavaType.Variable] = []
        for name, type_id in symbols.items():
            descriptor = self._type_registry[type_id]
            if descriptor.get('kind') in _FUNCTION_KINDS:
                if descriptor.get('moduleName', module_fqn) == module_fqn:
                    method = self._create_method_from_descriptor(descriptor, module_class, name=name)
                    if method is not None:
                        methods.append(method)
            elif self._is_variable_descriptor(descriptor):
                member_type = self._resolve_type(type_id)
                if member_type is not None:
                    members.append(JavaType.Variable(
                        _name=name, _type=member_type, _owner=module_class))

        if not methods and not members:
            return None
        module_class = self._create_class_type(module_fqn, shallow=False)
        module_class._methods = methods or None
        module_class._members = members or None
        return module_class

    def method_invocation_type(self, node: ast.Call) -> Optional[JavaType.Method]:
        """Get the method type for a function/method call.

        This returns a complete JavaType.Method with:
        - name: The method name
        - declaringType: The class/module containing the method
        - parameterNames: The names of the method parameters
        - parameterTypes: The types of the method parameters

        Args:
            node: The ast.Call node representing the method invocation.

        Returns:
            A JavaType.Method with full type information, or None if
            the type cannot be determined.
        """
        method_name = self._extract_method_name(node)
        if not method_name:
            return None
        if self._constructed_class(node) is not None:
            method_name = '<constructor>'
        else:
            method_name = self._callee_declared_name(node) or method_name

        # Get declaring type
        declaring_type = self._get_declaring_type(node)
        if isinstance(declaring_type, JavaType.Unknown):
            # Nothing resolved the callee, so the import binding it is what names it.
            bound = self._bound_from_import_member(node.func)
            if bound:
                declaring_type, method_name = self._module_class(bound[0]), bound[1]

        # Get parameter names and types from method signature
        param_names, param_types = self._get_method_signature(node)

        # Get return type
        return_type = self._get_return_type(node)

        # Extract type parameter names from function descriptor
        type_param_names: List[str] = []
        func_type_id = self._lookup_func_type_id(node)
        if func_type_id is not None:
            func_desc = self._type_registry.get(func_type_id)
            if func_desc:
                type_param_names = self._extract_type_param_names(func_desc)

        return self._shared_method(
            JavaType.Flag.Static if self._is_static_call(node) else 0,
            declaring_type, method_name, return_type, param_names, param_types, type_param_names)

    def _shared_method(self, flags: int, declaring_type: JavaType.FullyQualified, name: str,
                       return_type: Optional[JavaType], param_names: List[str],
                       param_types: List[JavaType], type_param_names: List[str]) -> JavaType.Method:
        """The one Method with these fields, so a parse holds a Method per distinct method
        called, as Java's type cache does. Types are keyed by identity, which the session
        caches make one object per type. Two distinct types never share a key. The cached
        Method keeps each keyed object alive, so no id is reused."""
        key = (flags, id(declaring_type), name, id(return_type), tuple(param_names),
               tuple(map(id, param_types)), tuple(type_param_names))
        method = self._method_cache.get(key)
        if method is None:
            method = JavaType.Method(
                _flags_bit_map=flags,
                _declaring_type=declaring_type,
                _name=name,
                _return_type=return_type,
                _parameter_names=param_names if param_names else None,
                _parameter_types=param_types if param_types else None,
                _declared_formal_type_names=type_param_names if type_param_names else None,
            )
            self._method_cache[key] = method
        return method

    def _is_static_call(self, node: ast.Call) -> bool:
        """Whether the call's receiver, if spelled, is a module or a class. ty types a module
        function, a static method and a method looked up on its class as a plain ``function``.
        A classmethod counts too, so a pattern on a class also matches calls on its subclasses.
        Without a callee type, an import naming the receiver names a module.
        """
        callee = self._descriptor_of(node.func)
        kind = callee.get('kind')
        if kind == 'function':
            return True
        if kind == 'boundMethod':
            params = callee.get('parameters') or [{}]
            bound_id = params[0].get('typeId')
            bound = self._type_registry.get(bound_id) if bound_id is not None else None
            return bound is not None and bound.get('kind') == 'subclassOf'
        if kind in (None, 'dynamic'):
            if isinstance(node.func, ast.Attribute):
                return self._import_binding_fqn(node.func.value) is not None
            return self._bound_from_import_member(node.func) is not None
        return False

    def _callee_declared_name(self, node: ast.Call) -> Optional[str]:
        """The name the callee carries where it is defined. Its owner is read off the
        callee, so its name is too: a binding that renames a symbol renames neither
        half — ``from platform import system as s`` calls ``platform system(..)``.
        """
        callee_id = self._lookup_func_type_id(node)
        callee = self._type_registry.get(callee_id) if callee_id is not None else None
        if callee is not None and callee.get('kind') in _FUNCTION_KINDS:
            return callee.get('name') or None
        bound = self._binding_owner(node.func)
        return bound[1] if bound else None

    def _extract_method_name(self, node: ast.Call) -> Optional[str]:
        """The name a Call node spells."""
        if isinstance(node.func, ast.Name):
            return node.func.id
        elif isinstance(node.func, ast.Attribute):
            return node.func.attr
        return None

    def _lookup_call_signature(self, node: ast.Call) -> Optional[Dict[str, Any]]:
        """Look up structured call signature data for a Call node."""
        if not hasattr(node, 'lineno') or node.lineno is None:
            return None

        start = self._pos_to_byte_offset(node.lineno, node.col_offset)
        if hasattr(node, 'end_lineno') and node.end_lineno is not None:
            end = self._pos_to_byte_offset(node.end_lineno, node.end_col_offset)
            return self._call_signature_index.get((start, end))
        return None

    def _resolve_param_type(self, param: Dict[str, Any]) -> JavaType:
        """Resolve a ParameterInfo's typeId to a JavaType."""
        type_id = param.get('typeId')
        if type_id is not None:
            result = self._resolve_type(type_id)
            if result is not None:
                return result
        return _UNKNOWN

    def _process_method_params(
            self, params: List[Dict[str, Any]]
    ) -> Tuple[List[str], List[JavaType]]:
        """Normalize a ParameterInfo list into (names, types) for JavaType.Method.

        Applies:
        - Skip `self` / `cls`.
        - Collapse the synthetic `*args` / `**kwargs` pair emitted for a
          `ParamSpec` tail (both carry the same ``paramSpecName``) into a
          single entry whose name is the ParamSpec's name and whose type
          is `_UNKNOWN`. This avoids exposing `P.args` / `P.kwargs` as two
          distinct variadic parameters on the produced method.
        - Treat `concatenatePrefix` params as ordinary positional params.
        """
        names: List[str] = []
        types: List[JavaType] = []
        last_spec_emitted: Optional[str] = None
        for p in params:
            p_name = p.get('name', '')
            if p_name in ('self', 'cls'):
                continue
            spec_name = p.get('paramSpecName')
            if spec_name is not None:
                if spec_name == last_spec_emitted:
                    continue
                names.append(spec_name)
                types.append(_UNKNOWN)
                last_spec_emitted = spec_name
                continue
            last_spec_emitted = None
            names.append(p_name)
            types.append(self._resolve_param_type(p))
        return names, types

    def _get_method_signature(self, node: ast.Call) -> Tuple[List[str], List[JavaType]]:
        """Get parameter names and types from the method signature.

        Uses structured call signature from ty-types when available,
        then falls back to function/method descriptor parameters,
        then to placeholder names.
        """
        # Try structured call signature from ty-types (most specific)
        sig = self._lookup_call_signature(node)
        if sig:
            params = sig.get('parameters', [])
            if params:
                return self._process_method_params(params)

        # Try function/method descriptor parameters
        func_type_id = self._lookup_func_type_id(node)
        if func_type_id is not None:
            descriptor = self._type_registry.get(func_type_id)
            if descriptor:
                params = descriptor.get('parameters', [])
                if params:
                    return self._process_method_params(params)

        # Fall back to placeholder names
        return self._generate_placeholder_names(node)

    def _constructed_class(self, node: ast.Call) -> Optional[Dict[str, Any]]:
        """The descriptor of the class ``node`` constructs, or None when it calls
        something else. Python has no constructor node — a construction is a call to
        the class name — so this is what tells the two apart."""
        callee_id = self._lookup_func_type_id(node)
        callee = self._type_registry.get(callee_id) if callee_id is not None else None
        return callee if callee is not None and callee.get('kind') == 'classLiteral' else None

    def _lookup_func_type_id(self, node: ast.Call) -> Optional[int]:
        """Look up the type ID of the function/method being called."""
        if isinstance(node.func, ast.Attribute):
            return self._lookup_type_id(node.func)
        elif isinstance(node.func, ast.Name):
            return self._lookup_type_id(node.func)
        return None

    def _generate_placeholder_names(self, node: ast.Call) -> Tuple[List[str], List[JavaType]]:
        """Generate placeholder parameter names when signature parsing fails."""
        param_types = self._get_parameter_types(node) or []
        names = [f"arg{i}" for i in range(len(param_types))]
        return names, param_types

    def _get_declaring_type(self, node: ast.Call) -> JavaType.FullyQualified:
        """Get the declaring type (class/module) for a method call.

        Always returns a non-null FullyQualified — falls back to
        :data:`_UNKNOWN` (a shared ``JavaType.Unknown`` singleton) when
        Ty can't resolve the receiver and AST inference doesn't yield a
        recognizable type. This keeps ``JavaType.Method.declaring_type``
        non-null for every method invocation, which is what
        ``org.openrewrite.java.search.HasMethod`` / ``UsesMethod`` /
        ``MethodMatcher`` expect: those gates accept ``JavaType.Unknown``
        receivers under wildcard patterns (``*..*``) but reject method
        types whose declaring type is null.

        Without this, a precondition like
        ``Preconditions.check(uses_method("*..* tostring(..)"), V())``
        was failing on unattributed Python sources (e.g. test fixtures
        that don't import the receiver type), because the host's
        wire-side HasMethod gate could not find a matching method use
        in ``TypesInUse``.
        """
        constructed = self._constructed_class(node)
        if constructed is not None:
            # A construction is owned by the class, so one pattern covers constructing
            # a type and calling its members. The module declares only its functions —
            # `module_type` leaves a class to its own FQN.
            return self._class_reference(constructed)

        # A method is owned by the class that declares it, so `match_overrides` walks
        # up from an override. Mirrors Java, where this is `MethodSymbol.owner`.
        declared_by = self._declaring_class_of_callee(node)
        if declared_by is not None:
            return declared_by

        # The callee names what is called; a receiver names only the module a call was
        # reached through, which differs for a re-exported function. A value receiver
        # owns its calls, so it is read below instead: `"x".upper()` is `str`'s.
        callee_id = (self._lookup_func_type_id(node)
                     if not isinstance(node.func, ast.Attribute)
                     or self._names_a_module(node.func.value) else None)
        callee = self._type_registry.get(callee_id) if callee_id is not None else None
        if callee is not None:
            kind = callee.get('kind')
            if kind == 'module':
                return self._module_class(callee.get('moduleName', ''))
            if kind in _FUNCTION_KINDS:
                # boundMethod has className — use it for declaring type
                if callee.get('className'):
                    return self._class_reference(callee)
                # A function is owned by its module, `builtins` included —
                # only a *type* drops that qualification (`_class_reference`).
                module_name = callee.get('moduleName')
                if module_name:
                    return self._module_class(module_name)

        bound = self._binding_owner(node.func)
        if bound:
            return self._module_class(bound[0])

        if isinstance(node.func, ast.Attribute):
            receiver = node.func.value

            # For chained calls like "hello".upper().split(), the receiver is a Call
            if isinstance(receiver, ast.Call):
                resolved = self._get_call_return_type(receiver)
                if resolved is not None:
                    return resolved
                # ty types a call it matches to no overload `Unknown`, so a
                # construction is known by the class it names. That is the receiver's
                # own class, as for a `self` receiver, so an inherited member needs
                # `match_overrides`.
                constructed = self._constructed_class(receiver)
                if constructed is not None:
                    reference = self._class_reference(constructed)
                    # `super()` builds a proxy, never the class declaring what is
                    # called on it; `_declaring_class_of_callee` names that class.
                    if reference.fully_qualified_name != 'super':
                        return reference

            # Try to look up receiver type in ty-types index
            type_id = self._lookup_type_id(receiver)
            if type_id is not None and not self._missing_from_known_members(node.func, type_id):
                resolved = self._resolve_declaring_type(type_id)
                if resolved is not None:
                    return resolved

        if isinstance(node.func, ast.Attribute):
            # A receiver whose root an unshadowed import binds is that module, spelled as
            # the import names it. A written chain alone cannot tell a module from a value.
            module = self._import_binding_fqn(node.func.value)
            if module:
                return self._module_class(module)

        inferred = self._infer_declaring_type_from_ast(node)
        return inferred if inferred is not None else _UNKNOWN

    def _declaring_class_of_callee(self, node: ast.Call) -> Optional[JavaType.FullyQualified]:
        """The class ty resolved the callee to through the MRO.

        None for a module-level function or a builtin bound method; the
        receiver's own type names those.
        """
        if not isinstance(node.func, ast.Attribute):
            return None
        callee = self._descriptor_of(node.func)
        # A receiver ty only partly knows, `Unknown | dict`, types the callee as
        # `Unknown | <bound method dict.setdefault>`; the members it knows decide.
        candidates = ([self._type_registry.get(m) or {} for m in callee.get('members', [])]
                      if callee.get('kind') == 'union' else [callee])
        declaring_ids = set()
        for candidate in candidates:
            kind = candidate.get('kind')
            if kind == 'dynamic':
                continue
            if kind != 'boundMethod' or candidate.get('declaringClassId') is None:
                return None
            declaring_ids.add(candidate['declaringClassId'])
        if len(declaring_ids) != 1:
            return None
        return self._resolve_declaring_type(declaring_ids.pop())

    def _missing_from_known_members(self, func: ast.Attribute, receiver_id: int) -> bool:
        """Whether ty found the member on none of a union receiver's types, as for
        `(payload or "x").decode()`, so naming one of them would make up a method.

        `None` declares no method a call could mean, so an optional receiver, `Client | None`,
        is owned as `Client` is.
        """
        receiver = self._type_registry.get(receiver_id) or {}
        if receiver.get('kind') != 'union' or self._descriptor_of(func).get('kind') not in (None, 'dynamic'):
            return False
        members = [self._type_registry.get(m) or {} for m in receiver.get('members', [])]
        return sum(not _is_none(member) for member in members) > 1

    def _descriptor_of(self, node: ast.expr) -> Dict[str, Any]:
        """The TypeDescriptor ty gave a node, empty when it typed the node as nothing."""
        type_id = self._lookup_type_id(node)
        return (self._type_registry.get(type_id) or {}) if type_id is not None else {}

    def _names_a_module(self, node: ast.expr) -> bool:
        type_id = self._lookup_type_id(node)
        descriptor = self._type_registry.get(type_id) if type_id is not None else None
        return descriptor is not None and descriptor.get('kind') == 'module'

    def _resolve_declaring_type(self, type_id: int) -> Optional[JavaType.FullyQualified]:
        """Resolve a type ID to a declaring type, maximizing object reuse.

        Separate caches and placeholders from :meth:`_resolve_type`, because a declaring
        type often resolves to a simpler Class than the expression type; its cycle
        placeholders take only the name and kind.
        """
        if type_id in self._declaring_type_id_cache:
            return self._declaring_type_id_cache[type_id]

        if type_id in self._resolving_declaring_type_ids:
            return self._cycle_placeholder(type_id, self._declaring_cycle_placeholders)

        descriptor = self._type_registry.get(type_id)
        if not descriptor:
            return None

        self._resolving_declaring_type_ids.add(type_id)
        try:
            result = self._declaring_type_from_descriptor(descriptor)
        finally:
            self._resolving_declaring_type_ids.discard(type_id)

        if result is None:
            return None

        return self._settle_cycle(type_id, result, self._declaring_cycle_placeholders,
                                  self._declaring_type_id_cache, copy_members=False)

    def _class_reference(self, descriptor: Dict[str, Any]) -> JavaType.Class:
        """Resolve a descriptor's class through its classLiteral so annotation,
        expression, and declaring-type positions all share one enriched object."""
        fqn = self._class_fqn(descriptor)
        return self._resolved_class(descriptor, fqn) or self._create_class_type(fqn)

    def _declaring_type_from_descriptor(self, descriptor: Dict[str, Any]) -> Optional[JavaType.FullyQualified]:
        """Extract a declaring type (class/module) from a TypeDescriptor."""
        kind = descriptor.get('kind')

        if kind == 'module':
            return self._module_class(descriptor.get('moduleName', ''))

        elif kind == 'instance':
            return self._class_reference(descriptor)

        elif kind == 'typedDict':
            name = descriptor.get('name', '')
            if name:
                return self._create_class_type(
                    self._class_fqn(descriptor, 'name'),
                    cache_key=self._typed_dict_key(descriptor, name))
            return None

        elif kind == 'subclassOf':
            base_id = descriptor.get('base')
            if base_id is not None:
                return self._resolve_declaring_type(base_id)
            return None

        elif kind == 'typeForm':
            type_arg_id = descriptor.get('typeArgument')
            if type_arg_id is not None:
                return self._resolve_declaring_type(type_arg_id)
            return None

        elif kind == 'newType':
            if descriptor.get('name'):
                return self._create_class_type(self._class_fqn(descriptor, 'name'))
            return None

        elif kind == 'intersection':
            for member_id in descriptor.get('positive', []):
                result = self._resolve_declaring_type(member_id)
                if result is not None:
                    return result
            return None

        elif kind in ('stringLiteral', 'literalString'):
            return self._create_class_type('str')

        elif kind == 'intLiteral':
            return self._create_class_type('int')

        elif kind == 'boolLiteral':
            return self._create_class_type('bool')

        elif kind == 'bytesLiteral':
            return self._create_class_type('bytes')

        elif kind == 'union':
            # The first member that names a type, so `Unknown | dict` is owned by `dict`.
            for member_id in descriptor.get('members', []):
                member = self._type_registry.get(member_id)
                if member:
                    if _is_none(member):
                        continue
                    result = self._resolve_declaring_type(member_id)
                    if result is not None:
                        return result

        elif kind == 'classLiteral':
            return self._class_reference(descriptor)

        elif kind == 'boundMethod':
            if descriptor.get('className'):
                return self._class_reference(descriptor)

        elif kind == 'typeVar':
            # `self` is a `Self` typevar bound to its class, `cls` a `type[Self]`
            # arriving through `subclassOf`, so the bound is what owns the call.
            upper_bound_id = descriptor.get('upperBound')
            if upper_bound_id is not None:
                return self._resolve_declaring_type(upper_bound_id)

        return None

    def _get_call_return_type(self, call_node: ast.Call) -> Optional[JavaType.FullyQualified]:
        """Get the return type of a function/method call as a class type.

        For chained calls like "hello".upper().split(), this returns the type
        that .upper() returns (str), which is then the declaring type for .split().
        """
        # The type of an ExprCall IS the return type
        type_id = self._lookup_type_id(call_node)
        if type_id is not None:
            java_type = self._resolve_type(type_id)
            if isinstance(java_type, JavaType.Class):
                return java_type
            if isinstance(java_type, JavaType.Parameterized):
                # For declaring type, unwrap to base class
                return java_type._type if isinstance(java_type._type, JavaType.FullyQualified) else java_type
            if isinstance(java_type, JavaType.Primitive):
                return self._create_class_type(
                    PRIMITIVE_TO_PYTHON.get(java_type, java_type.name.lower())
                )
        return None

    def _infer_declaring_type_from_ast(self, node: ast.Call) -> Optional[JavaType.FullyQualified]:
        """Infer declaring type from AST when ty-types data is unavailable."""
        if isinstance(node.func, ast.Attribute):
            receiver = node.func.value

            # Handle Python builtin types from literals
            if isinstance(receiver, ast.Constant):
                if isinstance(receiver.value, str):
                    return self._create_class_type('str')
                elif isinstance(receiver.value, bytes):
                    return self._create_class_type('bytes')
                elif isinstance(receiver.value, (int, float, bool)):
                    type_name = type(receiver.value).__name__
                    return self._create_class_type(type_name)
            elif isinstance(receiver, ast.List):
                return self._create_class_type('list')
            elif isinstance(receiver, ast.Dict):
                return self._create_class_type('dict')
            elif isinstance(receiver, ast.Set):
                return self._create_class_type('set')
            elif isinstance(receiver, ast.Tuple):
                return self._create_class_type('tuple')

        return None

    def _get_parameter_types(self, node: ast.Call) -> Optional[List[JavaType]]:
        """Get the types of actual arguments in the call."""
        if not node.args and not node.keywords:
            return []

        param_types: List[JavaType] = []

        for arg in node.args:
            arg_type = self.type(arg)
            if arg_type:
                param_types.append(arg_type)
            else:
                param_types.append(_UNKNOWN)

        # Handle keyword arguments as well
        for kw in node.keywords:
            kw_type = self.type(kw.value)
            if kw_type:
                param_types.append(kw_type)
            else:
                param_types.append(_UNKNOWN)

        return param_types if param_types else None

    def _get_return_type(self, node: ast.Call) -> Optional[JavaType]:
        """Get the return type of a method call.

        Prefers the call-site-specific returnTypeId from the call signature
        (which gives resolved types like int instead of generic T),
        then tries the ExprCall node type, then falls back to the function
        descriptor's returnType field.
        """
        # Prefer call-site-specific return type from call signature
        sig = self._lookup_call_signature(node)
        if sig:
            ret_id = sig.get('returnTypeId')
            if ret_id is not None:
                result = self._resolve_type(ret_id)
                if result is not None:
                    return result

        # The type of an ExprCall node in ty-types IS the return type
        type_id = self._lookup_type_id(node)
        if type_id is not None:
            return self._resolve_type(type_id)

        # Fall back to function descriptor's structured returnType
        func_type_id = self._lookup_func_type_id(node)
        if func_type_id is not None:
            func_desc = self._type_registry.get(func_type_id)
            if func_desc:
                ret_id = func_desc.get('returnType')
                if ret_id is not None:
                    return self._resolve_type(ret_id)
        return None

    def _create_method_from_descriptor(self, descriptor: Dict[str, Any],
                                        declaring_type: JavaType.FullyQualified,
                                        name: Optional[str] = None) -> Optional[JavaType.Method]:
        """Create a JavaType.Method from a ty-types function/boundMethod descriptor.
        ``name`` overrides the descriptor's own name (e.g. for aliased re-exports)."""
        name = name or descriptor.get('name', '')
        if not name:
            return None

        # Resolve return type
        return_type = None
        return_type_id = descriptor.get('returnType')
        if return_type_id is not None:
            return_type = self._resolve_type(return_type_id)

        # Resolve parameters (skip self/cls, collapse ParamSpec *args/**kwargs pairs)
        param_names, param_types = self._process_method_params(
            descriptor.get('parameters', []))

        type_param_names = self._extract_type_param_names(descriptor)

        return JavaType.Method(
            _flags_bit_map=JavaType.Flag.Static if _is_module_function(descriptor) else 0,
            _declaring_type=declaring_type,
            _name=name,
            _return_type=return_type,
            _parameter_names=param_names if param_names else None,
            _parameter_types=param_types if param_types else None,
            _declared_formal_type_names=type_param_names if type_param_names else None,
        )

    def _extract_type_param_names(self, descriptor: Dict[str, Any]) -> List[str]:
        """Extract type parameter names from a descriptor's typeParameters list."""
        names: List[str] = []
        for tp_id in descriptor.get('typeParameters', []):
            tp_desc = self._type_registry.get(tp_id)
            if tp_desc and tp_desc.get('kind') == 'typeVar':
                name = tp_desc.get('name', '')
                if name:
                    names.append(name)
        return names

    def _make_class_object_type(self, base: JavaType) -> JavaType:
        """Wrap a resolved type ``X`` as the class-object type ``type[X]``.

        A value of type ``type[X]`` (ty's ``subclassOf X``, and PEP 747
        ``TypeForm[X]``) is the *class* ``X`` itself, not an instance of ``X``.
        It is modelled as a :class:`JavaType.Parameterized` over ``type`` with
        ``X`` as its sole type parameter — mirroring how ``list[X]`` is modelled
        — so that ``is_assignable_to(X, type[X])`` is ``False`` (the raw name is
        ``type``, not ``X``) while the wrapped ``X`` remains recoverable via
        ``type_parameters[0]`` for attribute/classmethod resolution.
        """
        param = JavaType.Parameterized()
        param._type = self._create_class_type('type')
        param._type_parameters = [base]
        return param

    def _typed_dict_key(self, descriptor: Dict[str, Any], name: str) -> Optional[str]:
        """The session cache key for a TypedDict named ``name``, or None to key it
        by its FQN. An unqualified name is scoped to this file so the same name in
        two modules stays apart; a ``qualifiedName`` is already unique, and scoping
        it would keep two files from sharing one interned type."""
        return None if descriptor.get('qualifiedName') else f"{self._file_path}#{name}"

    def _create_class_type(self, fqn: str, shallow: bool = True,
                           cache_key: Optional[str] = None) -> JavaType.Class:
        """Create a class type from a fully qualified name. Stubs minted here are
        body-less references (ShallowClass); pass shallow=False when filling a body."""
        key = fqn if cache_key is None else cache_key
        if key in self._type_cache:
            cached = self._type_cache[key]
            if isinstance(cached, JavaType.Class):
                if not shallow and type(cached) is JavaType.ShallowClass:
                    # Promote in place so earlier references see the full class.
                    cached.__class__ = JavaType.Class
                return cached

        class_type = JavaType.ShallowClass() if shallow else JavaType.Class()
        class_type._flags_bit_map = 0
        class_type._fully_qualified_name = fqn
        class_type._kind = JavaType.FullyQualified.Kind.Class

        self._type_cache[key] = class_type
        return class_type

    def _module_class(self, module_name: str) -> JavaType.Class:
        """The class standing for a module, under its portable name."""
        return self._create_class_type(_ALIASED_MODULES.get(module_name, module_name))

    def _get_node_text(self, node: ast.expr) -> str:
        """Get the source text for an AST node."""
        if node.end_lineno is not None and node.end_col_offset is not None:
            if node.lineno == node.end_lineno:
                line = self._source_lines[node.lineno - 1] if node.lineno <= len(self._source_lines) else ""
                return line[node.col_offset:node.end_col_offset]

        # Fallback: just return from col_offset to end of line
        if node.lineno <= len(self._source_lines):
            return self._source_lines[node.lineno - 1][node.col_offset:]
        return ""

    @staticmethod
    def module_to_fqn(module_path: str) -> str:
        """Convert a Python module path to a fully qualified name."""
        return module_path

    def _get_declaration_declaring_type(self, descriptor: Dict[str, Any]) -> Optional[JavaType.FullyQualified]:
        """Get the declaring type for a function declaration.

        Mirrors the invocation-side logic from _get_declaring_type() to ensure
        declarations and invocations produce matching FQNs.
        """
        declaring_id = descriptor.get('declaringClassId')
        if declaring_id is not None:
            declaring = self._resolve_declaring_type(declaring_id)
            if declaring is not None:
                return declaring
        if descriptor.get('className'):
            return self._class_reference(descriptor)
        module_name = descriptor.get('moduleName')
        if module_name:
            return self._module_class(module_name)
        return None


def _without_namesakes(fqn: str, bases: List[JavaType.FullyQualified]
                       ) -> Tuple[List[JavaType.FullyQualified], List[JavaType.FullyQualified]]:
    """Replace a base named like the class, as in ``class Url(namedtuple('Url', ...))``, by its own bases.

    Types are keyed by fully qualified name once they leave the parser, which would
    otherwise make the class its own supertype. Returns the remaining bases and the
    namesakes replaced, nearest first, whose members ``_fold_namesakes`` keeps.
    """
    result: List[JavaType.FullyQualified] = []
    namesakes: List[JavaType.FullyQualified] = []
    pending = list(bases)
    seen: Set[int] = set()
    while pending:
        base = pending.pop(0)
        if id(base) in seen:
            continue
        seen.add(id(base))
        if getattr(base, "fully_qualified_name", None) != fqn:
            result.append(base)
            continue
        namesakes.append(base)
        inherited = [t for t in [getattr(base, '_supertype', None), *(getattr(base, '_interfaces', None) or [])]
                     if isinstance(t, JavaType.FullyQualified)]
        pending[:0] = inherited
    return result, namesakes


def _fold_namesakes(cls: JavaType.FullyQualified, namesakes: List[JavaType.FullyQualified]) -> None:
    """Give the class the methods and members of the namesakes it no longer extends.

    The class's own declarations win, as they override the namesake's. Each folded
    method or member is a copy owned by the class, so the namesake, which other
    classes may still reference, is left as it was.
    """
    for attr, owner in (('_methods', '_declaring_type'), ('_members', '_owner')):
        own = list(getattr(cls, attr, None) or [])
        names = {x._name for x in own}
        for namesake in namesakes:
            for x in getattr(namesake, attr, None) or []:
                if x._name not in names:
                    own.append(dataclasses.replace(x, **{owner: cls}))
                    names.add(x._name)
        if own:
            setattr(cls, attr, own)
