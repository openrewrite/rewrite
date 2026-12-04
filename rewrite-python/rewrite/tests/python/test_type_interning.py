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
"""How many distinct JavaType objects a whole-project parse materializes."""
import dataclasses
import shutil
from enum import Enum

import pytest

from rewrite.java import JavaType
from rewrite.python.visitor import PythonVisitor
from rewrite.rpc import server

requires_ty_types_cli = pytest.mark.skipif(
    shutil.which('ty-types') is None,
    reason="ty-types CLI is not installed (ensure ty-types binary is on PATH)",
)

# Every concrete JavaType shape except Primitive, whose members are enum
# singletons and so are shared no matter how the caches are scoped.
_JAVA_TYPES = (
    JavaType.FullyQualified,
    JavaType.Method,
    JavaType.Variable,
    JavaType.GenericTypeVariable,
    JavaType.Union,
    JavaType.Intersection,
)

_LEAVES = (str, bytes, int, float, bool, complex, Enum, type)

# A first-party module every generated file imports, so the corpus has a type
# whose definition and references are spread across files.
_COMMON = '''\
from typing import List


class Shared:
    name: str
    values: List[int]

    def total(self) -> int:
        return sum(self.values)
'''

_SOURCE = '''\
import json
import os.path
from typing import Dict, List

from common import Shared


class Record{i}:
    name: str
    values: List[int]

    def to_json(self) -> str:
        return json.dumps({{"name": self.name, "values": self.values}})


def load{i}(path: str) -> Dict[str, object]:
    with open(os.path.join(path, "data.json")) as fh:
        return json.load(fh)


def totals{i}(shared: List[Shared]) -> List[int]:
    return [s.total() for s in shared]
'''


def _fields_of(obj):
    """The referenced values of an arbitrary object, whatever it uses to store them."""
    if dataclasses.is_dataclass(obj):
        return [getattr(obj, f.name, None) for f in dataclasses.fields(obj)]
    instance_dict = getattr(obj, '__dict__', None)
    if instance_dict is not None:
        return list(instance_dict.values())
    return [getattr(obj, slot, None)
            for klass in type(obj).__mro__
            for slot in getattr(klass, '__slots__', ()) or ()]


def _java_types(root):
    """Every JavaType object reachable from ``root``, keyed by identity."""
    found = {}
    seen = set()
    stack = [root]
    while stack:
        obj = stack.pop()
        if obj is None or isinstance(obj, _LEAVES):
            continue
        if id(obj) in seen:
            continue
        seen.add(id(obj))
        if isinstance(obj, _JAVA_TYPES):
            found[id(obj)] = obj
        if isinstance(obj, (list, tuple, set, frozenset)):
            stack.extend(obj)
        elif isinstance(obj, dict):
            stack.extend(obj.values())
        else:
            stack.extend(_fields_of(obj))
    return found


def _parse_project(tmp_path, module_count):
    """Parse a generated project, returning each source path's JavaType set."""
    (tmp_path / "common.py").write_text(_COMMON)
    for i in range(module_count):
        (tmp_path / f"mod{i}.py").write_text(_SOURCE.format(i=i))

    results = server.handle_parse_project(
        {'projectPath': str(tmp_path), 'relativeTo': str(tmp_path)})
    assert len(results) == module_count + 1
    return {result['sourcePath']: _java_types(server.resolve_local_object(result['id']))
            for result in results}


@requires_ty_types_cli
def test_java_types_are_shared_across_the_files_of_one_parse_project(tmp_path):
    per_file = _parse_project(tmp_path, 10)

    largest_file = max(len(types) for types in per_file.values())
    assert largest_file > 100, "type attribution did not run; the count is meaningless"

    corpus = {}
    for types in per_file.values():
        corpus.update(types)

    # One object per type puts the corpus within reach of the richest single
    # file; one object per type per file puts it near the sum.
    assert len(corpus) < largest_file * 2


@requires_ty_types_cli
def test_same_named_typed_dicts_in_two_modules_keep_their_own_fields(tmp_path):
    (tmp_path / "a_mod.py").write_text(
        'from typing import TypedDict\n\n\n'
        'class Movie(TypedDict):\n    name: str\n\n\n'
        'def pick() -> Movie:\n    return Movie(name="x")\n')
    (tmp_path / "b_mod.py").write_text(
        'from typing import TypedDict\n\n\n'
        'class Movie(TypedDict):\n    year: int\n    director: str\n\n\n'
        'def pick() -> Movie:\n    return Movie(year=1, director="y")\n')

    results = server.handle_parse_project(
        {'projectPath': str(tmp_path), 'relativeTo': str(tmp_path)})
    fields = {}
    for result in results:
        for java_type in _java_types(server.resolve_local_object(result['id'])).values():
            fqn = getattr(java_type, 'fully_qualified_name', None)
            if fqn in ('a_mod.Movie', 'b_mod.Movie'):
                fields[fqn] = sorted(
                    m.name for m in (getattr(java_type, '_members', None) or []))

    assert fields == {'a_mod.Movie': ['name'], 'b_mod.Movie': ['director', 'year']}


@requires_ty_types_cli
def test_a_class_defined_in_one_file_and_used_in_another_is_one_object(tmp_path):
    per_file = _parse_project(tmp_path, 2)

    def shared_class(source_path):
        return {oid for oid, t in per_file[source_path].items()
                if getattr(t, 'fully_qualified_name', None) == 'common.Shared'}

    in_definition = shared_class('common.py')
    assert in_definition, "common.Shared was not attributed in its own module"
    assert in_definition == shared_class('mod0.py') == shared_class('mod1.py')


def _invocation_types(tmp_path, sources, name):
    """The method type of every call to ``name`` in a parsed project, in source order."""
    for file_name, source in sources.items():
        (tmp_path / file_name).write_text(source)
    results = server.handle_parse_project(
        {'projectPath': str(tmp_path), 'relativeTo': str(tmp_path)})

    found = []

    class Collect(PythonVisitor):
        def visit_method_invocation(self, method, p):
            if method.name.simple_name == name:
                found.append(method.method_type)
            return super().visit_method_invocation(method, p)

    for result in sorted(results, key=lambda r: r['sourcePath']):
        Collect().visit(server.resolve_local_object(result['id']), None)
    return found


@requires_ty_types_cli
def test_calls_to_one_method_share_its_method_type_across_files(tmp_path):
    source = 'a = "x".zfill(4)\nb = "y".zfill(4)\n'
    types = _invocation_types(tmp_path, {'a_mod.py': source, 'b_mod.py': source}, 'zfill')

    assert len(types) == 4
    assert types[0] is not None
    assert all(t is types[0] for t in types)


@requires_ty_types_cli
def test_two_instantiations_of_a_generic_function_keep_their_own_method_types(tmp_path):
    source = ('from typing import TypeVar\n'
              'T = TypeVar("T")\n\n\n'
              'def first(xs: list[T]) -> T:\n    return xs[0]\n\n\n'
              'a = first([1])\nb = first(["a"])\n')
    ints, strs = _invocation_types(tmp_path, {'m.py': source}, 'first')

    assert ints.return_type is not strs.return_type
    assert ints is not strs


def _variable_types(tmp_path, source, name):
    """The variable type of every identifier spelling ``name`` in a parsed file, in source order."""
    (tmp_path / 'm.py').write_text(source)
    results = server.handle_parse_project(
        {'projectPath': str(tmp_path), 'relativeTo': str(tmp_path)})

    found = []

    class Collect(PythonVisitor):
        def visit_identifier(self, ident, p):
            if ident.simple_name == name:
                found.append(ident.field_type)
            return super().visit_identifier(ident, p)

    Collect().visit(server.resolve_local_object(results[0]['id']), None)
    assert found and all(found), f"not every {name} carries a variable type: {found}"
    return found


@requires_ty_types_cli
def test_a_parameter_and_its_uses_share_one_variable_type(tmp_path):
    types = _variable_types(tmp_path, (
        'def f(values: list[str]):\n'
        '    values.append("a")\n'
        '    values.append("b")\n'
        '    return values\n'), 'values')

    assert len(types) == 4
    assert all(t is types[0] for t in types)


@requires_ty_types_cli
def test_a_class_body_assignment_reading_the_module_variable_of_its_name_keeps_both_apart(tmp_path):
    module_x, class_x, read_x = _variable_types(tmp_path, 'x = 1\n\n\nclass C:\n    x = x\n', 'x')

    assert read_x is module_x
    assert class_x is not module_x


@requires_ty_types_cli
def test_an_assignment_expression_in_a_comprehension_shares_the_variable_bound_around_it(tmp_path):
    types = _variable_types(tmp_path, (
        'def partial(values: list[int]):\n'
        '    total = 0\n'
        '    sums = [total := total + v for v in values]\n'
        '    return total, sums\n'), 'total')

    assert len(types) == 4
    assert all(t is types[0] for t in types)


@requires_ty_types_cli
def test_attribute_uses_on_one_receiver_type_share_one_variable_type(tmp_path):
    types = _variable_types(tmp_path, (
        'class C:\n'
        '    def __init__(self):\n'
        '        self.n = 1\n'
        '        print(self.n)\n'
        '        print(self.n)\n'), 'n')

    assert len(types) == 3
    assert all(t is types[0] for t in types)


@requires_ty_types_cli
def test_attributes_of_receivers_of_unknown_type_keep_their_own_variable_types(tmp_path):
    a_count, b_count = _variable_types(tmp_path, 'def f(a, b):\n    print(a.count)\n    print(b.count)\n', 'count')

    assert a_count is not b_count


class _Declarations(PythonVisitor):
    """The variable types of identifiers, and the types of method and class declarations, by name."""

    def __init__(self):
        super().__init__()
        self.variables = {}
        self.methods = {}
        self.classes = {}

    def visit_identifier(self, ident, p):
        if isinstance(ident.field_type, JavaType.Variable):
            self.variables.setdefault(ident.simple_name, []).append(ident.field_type)
        return super().visit_identifier(ident, p)

    def visit_method_declaration(self, method, p):
        self.methods.setdefault(method.name.simple_name, []).append(method.method_type)
        return super().visit_method_declaration(method, p)

    def visit_class_declaration(self, class_decl, p):
        self.classes.setdefault(class_decl.name.simple_name, []).append(class_decl.type)
        return super().visit_class_declaration(class_decl, p)


def _declarations(tmp_path, sources):
    """A :class:`_Declarations` over every file of a parsed project."""
    for file_name, source in sources.items():
        (tmp_path / file_name).write_text(source)
    results = server.handle_parse_project(
        {'projectPath': str(tmp_path), 'relativeTo': str(tmp_path)})
    collected = _Declarations()
    for result in sorted(results, key=lambda r: r['sourcePath']):
        collected.visit(server.resolve_local_object(result['id']), None)
    return collected


@requires_ty_types_cli
def test_the_variables_a_function_binds_are_owned_by_its_method_type(tmp_path):
    found = _declarations(tmp_path, {'m.py': (
        'def outer(p):\n'
        '    a = p\n'
        '    def inner():\n'
        '        nonlocal a\n'
        '        a = 2\n'
        '        return a\n'
        '    f = lambda q: q + a\n'
        '    return [y for y in (p,)], f, inner\n')})

    outer, = found.methods['outer']
    assert outer is not None
    for name, count in (('p', 3), ('a', 4), ('q', 2), ('y', 2)):
        assert len(found.variables.get(name, ())) == count, name
        assert all(v.owner is outer for v in found.variables[name]), name


@requires_ty_types_cli
def test_module_and_class_body_variables_are_owned_by_the_module_and_the_class(tmp_path):
    found = _declarations(tmp_path, {
        'm.py': 'g = 1\n\n\ndef h():\n    return g\n\n\nclass C:\n    x = 1\n    y = x\n',
        'n.py': 'from m import g\n\nk = g\n',
    })

    module = found.methods['h'][0].declaring_type
    assert module.fully_qualified_name == 'm'
    assert len(found.variables['g']) == 3
    assert all(v.owner is module for v in found.variables['g'])
    c, = found.classes['C']
    assert all(v.owner is c for v in found.variables['x'] + found.variables['y'])


@requires_ty_types_cli
def test_an_assignment_expression_in_a_comprehension_and_a_later_read_share_one_variable(tmp_path):
    found = _declarations(tmp_path, {'m.py': (
        'def h(xs: list[int]):\n'
        '    w = [y := x for x in xs]\n'
        '    return y, w\n')})

    target, read = found.variables['y']
    assert target is read
    assert target.owner is found.methods['h'][0]


@requires_ty_types_cli
def test_same_named_locals_of_a_property_getter_and_setter_keep_their_own_variables_and_owners(tmp_path):
    found = _declarations(tmp_path, {'m.py': (
        'class C:\n'
        '    @property\n'
        '    def value(self) -> int:\n'
        '        r = 1\n'
        '        return r\n\n'
        '    @value.setter\n'
        '    def value(self, v):\n'
        '        r = 1\n'
        '        print(r)\n')})

    getter, setter = found.methods['value']
    assert getter is not None and setter is not None
    getter_store, getter_read, setter_store, setter_read = found.variables['r']
    assert getter_store is getter_read
    assert setter_store is setter_read
    assert getter_store is not setter_store

    assert getter_store.owner is getter and getter_read.owner is getter
    assert setter_store.owner is setter and setter_read.owner is setter
