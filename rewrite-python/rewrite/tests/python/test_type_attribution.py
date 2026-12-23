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

"""Tests for Python type attribution using ty-types.

These tests verify that the PythonTypeMapping class correctly:
1. Starts and communicates with the ty-types CLI
2. Maps Python types to JavaType objects
3. Returns proper JavaType.Method with declaring_type and parameter_types

These tests require ty-types to be installed and on PATH.
"""

import ast
import pytest
import tempfile
import os
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, Optional, Tuple

from rewrite.java import JavaType

# Import type mapping modules
from rewrite.python.type_mapping import PythonTypeMapping, _WithFallback, compute_source_line_data
from rewrite.python.ty_client import TyTypesClient
from rewrite.python._parser_visitor import ParserVisitor
from rewrite.python.visitor import PythonVisitor
from rewrite.java.tree import MethodInvocation, ClassDeclaration
from rewrite.test import dedent


def _ty_types_cli_available() -> bool:
    """Check if the ty-types CLI is available on PATH."""
    import shutil
    return shutil.which('ty-types') is not None


_TY_TYPES_CLI_INSTALLED = _ty_types_cli_available()


# Mark for tests that require ty-types CLI to be installed
requires_ty_types_cli = pytest.mark.skipif(
    not _TY_TYPES_CLI_INSTALLED,
    reason="ty-types CLI is not installed (ensure ty-types binary is on PATH)"
)


@requires_ty_types_cli
class TestTyTypesClient:
    """Tests for the TyTypesClient.

    These tests require the ty-types CLI to be installed.
    """

    def test_client_initializes(self):
        """Test that TyTypesClient starts the ty-types process."""
        with TyTypesClient() as client:
            assert client is not None

            with tempfile.TemporaryDirectory() as tmpdir:
                assert client.initialize(tmpdir)
                assert client.is_available

    def test_client_context_manager(self):
        """Test that TyTypesClient shuts down on context exit."""
        with TyTypesClient() as client, tempfile.TemporaryDirectory() as tmpdir:
            assert client.initialize(tmpdir)
            assert client._process is not None
        assert client._process is None

    def test_get_types_on_simple_file(self):
        """Test that get_types returns node types for a file."""
        with TyTypesClient() as client:
            with tempfile.TemporaryDirectory() as tmpdir:
                file_path = os.path.join(tmpdir, 'test.py')
                with open(file_path, 'w') as f:
                    f.write('x: int = 42\n')

                client.initialize(tmpdir)
                result = client.get_types(file_path)

                assert result is not None
                assert 'nodes' in result
                assert 'types' in result
                assert len(result['nodes']) > 0
                assert len(result['types']) > 0


class TestPythonTypeMappingPrimitives:
    """Tests for mapping Python primitive types to JavaType."""


    def test_string_constant(self):
        """Test that string constants map to JavaType.Primitive.String."""
        source = '"hello"'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        # The tree has an Expr with a Constant value
        const = tree.body[0].value
        result = mapping.type(const)

        mapping.close()
        assert result == JavaType.Primitive.String

    def test_int_constant(self):
        """Test that int constants map to JavaType.Primitive.Int."""
        source = '42'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        const = tree.body[0].value
        result = mapping.type(const)

        mapping.close()
        assert result == JavaType.Primitive.Int

    def test_float_constant(self):
        """Test that float constants map to JavaType.Primitive.Double."""
        source = '3.14'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        const = tree.body[0].value
        result = mapping.type(const)

        mapping.close()
        assert result == JavaType.Primitive.Double

    def test_bool_constant(self):
        """Test that bool constants map to JavaType.Primitive.Boolean."""
        source = 'True'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        const = tree.body[0].value
        result = mapping.type(const)

        mapping.close()
        assert result == JavaType.Primitive.Boolean

    def test_none_constant(self):
        """Test that None maps to JavaType.Primitive.Null."""
        source = 'None'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        const = tree.body[0].value
        result = mapping.type(const)

        mapping.close()
        assert result == JavaType.Primitive.Null


class TestMethodInvocationType:
    """Tests for method_invocation_type returning proper JavaType.Method."""


    def test_method_invocation_returns_method_type(self):
        """Test that a method call returns a JavaType.Method."""
        source = '"hello".upper()'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value  # The Call node
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert isinstance(result, JavaType.Method)
        assert result._name == 'upper'

    def test_method_invocation_has_declaring_type(self):
        """Test that method_invocation_type includes declaring type."""
        source = '"hello".split(",")'

        with tempfile.NamedTemporaryFile(suffix='.py', delete=False, mode='w') as f:
            f.write(source)
            file_path = f.name

        try:
            tree = ast.parse(source)
            with TyTypesClient() as client:
                mapping = PythonTypeMapping(source, file_path, client)

                call = tree.body[0].value
                result = mapping.method_invocation_type(call)

                mapping.close()

            assert result is not None
            assert isinstance(result, JavaType.Method)
            assert result._name == 'split'

            # The declaring type should be str or similar
            declaring = result._declaring_type
            if declaring is not None:
                assert isinstance(declaring, JavaType.FullyQualified)
        finally:
            os.unlink(file_path)

    def test_method_invocation_has_parameter_types(self):
        """Test that method_invocation_type includes parameter types."""
        source = '"hello".split(",")'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._parameter_types is not None
        # ty-types returns all signature params (sep, maxsplit), not just the called args
        assert len(result._parameter_types) >= 1

    def test_builtin_function_call(self):
        """Test that builtin function calls work."""
        source = 'len("hello")'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert isinstance(result, JavaType.Method)
        assert result._name == 'len'
        assert result._parameter_types is not None
        assert len(result._parameter_types) >= 1

    def test_chained_method_call(self):
        """Test chained method calls like 'hello'.upper().split()."""
        source = '"hello".upper().split()'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value  # The outer Call (split)
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert isinstance(result, JavaType.Method)
        assert result._name == 'split'

    def test_method_with_multiple_args(self):
        """Test method with multiple arguments."""
        source = '"hello world".replace("hello", "goodbye")'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._name == 'replace'
        assert result._parameter_types is not None
        # ty-types returns all signature params (old, new, count), not just the called args
        assert len(result._parameter_types) >= 2

    def test_method_with_mixed_arg_types(self):
        """Test method with different argument types."""
        source = '"hello".center(10, "-")'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._name == 'center'
        assert result._parameter_types is not None
        assert len(result._parameter_types) >= 2


class TestTypeAttributionWithImports:
    """Tests for type attribution on imported modules."""


    def test_stdlib_function_call(self):
        """Test type attribution for stdlib function calls."""
        source = dedent('''
            import os
            os.getcwd()
        ''')
        with tempfile.NamedTemporaryFile(suffix='.py', delete=False, mode='w') as f:
            f.write(source)
            file_path = f.name

        try:
            tree = ast.parse(source)
            with TyTypesClient() as client:
                mapping = PythonTypeMapping(source, file_path, client)

                call = tree.body[1].value
                result = mapping.method_invocation_type(call)

                mapping.close()

            assert result is not None
            assert isinstance(result, JavaType.Method)
            assert result._name == 'getcwd'
        finally:
            os.unlink(file_path)

    def test_stdlib_method_on_result(self):
        """Test calling methods on stdlib function results."""
        source = dedent('''
            import os
            os.getcwd().split("/")
        ''')
        with tempfile.NamedTemporaryFile(suffix='.py', delete=False, mode='w') as f:
            f.write(source)
            file_path = f.name

        try:
            tree = ast.parse(source)
            with TyTypesClient() as client:
                mapping = PythonTypeMapping(source, file_path, client)

                call = tree.body[1].value
                result = mapping.method_invocation_type(call)

                mapping.close()

            assert result is not None
            assert result._name == 'split'
            assert result._parameter_types is not None
        finally:
            os.unlink(file_path)


@requires_ty_types_cli
class TestModuleFunctionDeclaringType:
    """Tests that calls to module-level callables produce the correct declaring type."""

    def test_os_getcwd_declaring_type_is_os(self):
        """import os; os.getcwd() → declaring type FQN should be 'os'."""
        source = '''
            import os
            os.getcwd()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'getcwd'
            assert result._declaring_type is not None
            assert isinstance(result._declaring_type, JavaType.FullyQualified)
            assert result._declaring_type.fully_qualified_name == 'os'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_os_path_join_declaring_type(self):
        """import os; os.path.join() → declaring type FQN should contain 'os.path' or 'posixpath'."""
        source = '''
            import os
            os.path.join("/tmp", "file.txt")
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'join'
            assert result._declaring_type is not None
            assert isinstance(result._declaring_type, JavaType.FullyQualified)
            # os.path is an alias for posixpath/ntpath depending on platform
            fqn = result._declaring_type.fully_qualified_name
            assert 'path' in fqn.lower() or fqn == 'os.path'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_json_dumps_declaring_type(self):
        """import json; json.dumps() → declaring type FQN should be 'json'."""
        source = '''
            import json
            json.dumps({"key": "value"})
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'dumps'
            assert result._declaring_type is not None
            assert isinstance(result._declaring_type, JavaType.FullyQualified)
            assert result._declaring_type.fully_qualified_name == 'json'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_rebound_import_name_is_owned_by_this_module(self):
        source = '''
            from json import dumps

            def dumps(obj):
                return ""

            x = dumps({})
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[2].value)
            assert result._declaring_type.fully_qualified_name == _SOURCE_MODULE
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_a_rebound_name_is_owned_by_the_binding_that_reaches_the_call(self):
        # An untyped local `f` leaves only ty's binding to name the second call
        source = '''
            from nowhere import untyped
            from lib import f

            f()

            @untyped
            def f():
                pass

            f()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source, {'lib.py': 'def f():\n    return 1\n'})
        try:
            assert [getattr(mapping.method_invocation_type(tree.body[i].value)._declaring_type,
                            'fully_qualified_name', None)
                    for i in (2, 4)] == ['lib', _SOURCE_MODULE]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_a_function_is_owned_by_its_module_and_a_construction_by_its_class(self):
        source = '''
            import collections
            from collections import OrderedDict
            from json import dumps

            class Foo:
                pass

            a = dumps({})
            b = OrderedDict()
            c = collections.OrderedDict()
            d = Foo()
            e = str(1)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            owners = [mapping.method_invocation_type(tree.body[i].value)._declaring_type
                      .fully_qualified_name for i in (4, 5, 6, 7, 8)]
            # `str` stays unqualified, the name it owns `"x".upper()` under
            assert owners == ['json', 'collections.OrderedDict', 'collections.OrderedDict',
                              f'{_SOURCE_MODULE}.Foo', 'str']
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestTypeAttributionEdgeCases:
    """Tests for edge cases in type attribution."""


    def test_no_args(self):
        """Test method with no arguments."""
        source = '"hello".upper()'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._name == 'upper'
        # No parameters in the signature
        assert result._parameter_types is None or result._parameter_types == []

    def test_keyword_args(self):
        """Test method with keyword arguments."""
        source = 'print("hello", end="")'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._name == 'print'
        assert result._parameter_types is not None
        # ty-types returns all signature params for print (values, sep, end, file, flush)
        assert len(result._parameter_types) >= 2

    def test_lambda_call(self):
        """Test calling a lambda expression."""
        source = '(lambda x: x)(42)'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        # Lambda calls don't have a simple method name
        assert result is None or result._name is None

    def test_dict_method(self):
        """Test dict method calls."""
        source = '{"a": 1}.get("a")'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._name == 'get'
        assert result._parameter_types is not None
        assert result._parameter_types[0] == JavaType.Primitive.String

    def test_list_method(self):
        """Test list method calls."""
        source = '[1, 2, 3].append(4)'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        call = tree.body[0].value
        result = mapping.method_invocation_type(call)

        mapping.close()

        assert result is not None
        assert result._name == 'append'
        assert result._parameter_types is not None
        assert result._parameter_types[0] == JavaType.Primitive.Int


class TestByteOffsetConversion:
    """Tests for byte offset conversion utilities."""

    def test_simple_ascii(self):
        """Test byte offset conversion for simple ASCII source."""
        source = 'x = 42\ny = 10\n'
        mapping = PythonTypeMapping(source)

        # Line 1, col 0 -> byte 0
        assert mapping._pos_to_byte_offset(1, 0) == 0
        # Line 1, col 4 -> byte 4
        assert mapping._pos_to_byte_offset(1, 4) == 4
        # Line 2, col 0 -> byte 7 (after 'x = 42\n')
        assert mapping._pos_to_byte_offset(2, 0) == 7

        mapping.close()

    def test_multibyte_chars_count_as_their_utf8_bytes(self):
        source = 'x = "héllo"; y = 1\nz = 2\n'
        mapping = PythonTypeMapping(source)

        for name in ast.walk(ast.parse(source)):
            if isinstance(name, ast.Name):
                assert mapping._pos_to_byte_offset(name.lineno, name.col_offset) == \
                       source.encode('utf-8').index(name.id.encode())

        mapping.close()

    def test_line_byte_offsets(self):
        """Test line start byte offset computation."""
        source = 'abc\ndef\n'
        source_lines, offsets, _ = compute_source_line_data(source)
        # Line 1 starts at byte 0, line 2 at byte 4 (after 'abc\n')
        assert offsets[0] == 0
        assert offsets[1] == 4
        assert source_lines == ['abc', 'def']

        mapping = PythonTypeMapping(source)
        mapping.close()


@requires_ty_types_cli
class TestStructuredCallSignatures:
    """Tests for structured call signature data from ty-types."""

    def test_split_has_structured_signature(self):
        """Test that str.split() returns structured parameter data."""
        source = '"hello".split(",")'
        tree = ast.parse(source)
        with tempfile.TemporaryDirectory() as tmpdir:
            file_path = os.path.join(tmpdir, 'test.py')
            with open(file_path, 'w') as f:
                f.write(source)

            with TyTypesClient() as client:
                client.initialize(tmpdir)
                mapping = PythonTypeMapping(source, file_path, ty_client=client)

                call = tree.body[0].value
                result = mapping.method_invocation_type(call)

                mapping.close()

        assert result is not None
        assert result._parameter_names is not None
        assert 'sep' in result._parameter_names
        assert result._parameter_types is not None
        assert len(result._parameter_types) == len(result._parameter_names)

    def test_structured_signature_has_correct_types(self):
        """Test that structured signature resolves parameter types."""
        source = '"hello".split(",")'
        tree = ast.parse(source)
        with tempfile.TemporaryDirectory() as tmpdir:
            file_path = os.path.join(tmpdir, 'test.py')
            with open(file_path, 'w') as f:
                f.write(source)

            with TyTypesClient() as client:
                client.initialize(tmpdir)
                mapping = PythonTypeMapping(source, file_path, ty_client=client)

                call = tree.body[0].value
                sig = mapping._lookup_call_signature(call)

                mapping.close()

        assert sig is not None, "Expected structured callSignature data"
        params = sig['parameters']
        assert len(params) >= 1
        assert params[0]['name'] == 'sep'
        assert params[0]['typeId'] is not None
        assert params[0]['hasDefault'] is True

    def test_builtin_len_structured_signature(self):
        """Test structured signature for builtin len()."""
        source = 'len("hello")'
        tree = ast.parse(source)
        with tempfile.TemporaryDirectory() as tmpdir:
            file_path = os.path.join(tmpdir, 'test.py')
            with open(file_path, 'w') as f:
                f.write(source)

            with TyTypesClient() as client:
                client.initialize(tmpdir)
                mapping = PythonTypeMapping(source, file_path, ty_client=client)

                call = tree.body[0].value
                sig = mapping._lookup_call_signature(call)

                mapping.close()

        assert sig is not None, "Expected structured callSignature for len()"
        params = sig['parameters']
        assert len(params) >= 1

    def test_no_signature_for_non_call(self):
        """Test that non-call nodes don't have call signature data."""
        source = 'x = 42'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        assert len(mapping._call_signature_index) == 0

        mapping.close()


def _make_mapping(source: str, modules: Optional[Dict[str, str]] = None) -> tuple:
    """Helper: create a temp file, TyTypesClient, and PythonTypeMapping.

    Returns ``(mapping, tree, tmpdir, client)``; pass the last three to
    :func:`_cleanup_mapping`.

    ``source`` becomes ``test.py``, so types it defines are rooted at the module
    name ``test``. ``modules`` maps additional filenames to sources written into
    the same workspace, so ty can resolve cross-module references.

    Every source is dedented so callers can pass cleanly indented triple-quoted
    strings; byte offsets used for type lookup are relative to the dedented text.
    """
    source = dedent(source)
    tree = ast.parse(source)
    tmpdir = tempfile.mkdtemp()
    file_path = os.path.join(tmpdir, 'test.py')
    with open(file_path, 'w') as f:
        f.write(source)
    for name, src in (modules or {}).items():
        with open(os.path.join(tmpdir, name), 'w') as f:
            f.write(dedent(src))
    client = TyTypesClient()
    client.initialize(tmpdir)
    mapping = PythonTypeMapping(source, file_path, ty_client=client)
    return mapping, tree, tmpdir, client


# The module name a source _make_mapping writes takes, from the `test.py` it creates
_SOURCE_MODULE = 'test'


def _cleanup_mapping(mapping, tmpdir, client):
    """Helper: clean up resources from _make_mapping."""
    mapping.close()
    client.shutdown()
    import shutil
    shutil.rmtree(tmpdir, ignore_errors=True)


class TestDeclaringTypeFromLiterals:
    """Tests for declaring type inference from literal receivers (no CLI needed)."""

    def test_list_literal_declaring_type(self):
        source = '[1, 2, 3].append(4)'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        result = mapping.method_invocation_type(tree.body[0].value)
        mapping.close()

        assert result is not None
        assert result._name == 'append'
        assert result._declaring_type is not None
        assert result._declaring_type._fully_qualified_name == 'list'

    def test_dict_literal_declaring_type(self):
        source = '{"a": 1}.keys()'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        result = mapping.method_invocation_type(tree.body[0].value)
        mapping.close()

        assert result is not None
        assert result._name == 'keys'
        assert result._declaring_type is not None
        assert result._declaring_type._fully_qualified_name == 'dict'

    def test_set_literal_declaring_type(self):
        source = '{1, 2, 3}.add(4)'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        result = mapping.method_invocation_type(tree.body[0].value)
        mapping.close()

        assert result is not None
        assert result._name == 'add'
        assert result._declaring_type is not None
        assert result._declaring_type._fully_qualified_name == 'set'

    def test_tuple_literal_declaring_type(self):
        source = '(1, 2, 3).count(1)'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        result = mapping.method_invocation_type(tree.body[0].value)
        mapping.close()

        assert result is not None
        assert result._name == 'count'
        assert result._declaring_type is not None
        assert result._declaring_type._fully_qualified_name == 'tuple'

    def test_bytes_literal_declaring_type(self):
        source = 'b"hello".decode()'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        result = mapping.method_invocation_type(tree.body[0].value)
        mapping.close()

        assert result is not None
        assert result._name == 'decode'
        assert result._declaring_type is not None
        assert result._declaring_type._fully_qualified_name == 'bytes'

    def test_int_literal_declaring_type(self):
        source = '(42).bit_length()'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)

        result = mapping.method_invocation_type(tree.body[0].value)
        mapping.close()

        assert result is not None
        assert result._name == 'bit_length'
        assert result._declaring_type is not None
        assert result._declaring_type._fully_qualified_name == 'int'


@requires_ty_types_cli
class TestReturnTypes:
    """Tests for return type resolution via ty-types."""

    def test_str_upper_returns_str(self):
        source = '"hello".upper()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            assert result._return_type == JavaType.Primitive.String
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_len_returns_int(self):
        source = 'len("hello")'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            assert result._return_type == JavaType.Primitive.Int
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_str_split_returns_list(self):
        source = '"hello world".split()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            assert result._return_type is not None
            assert isinstance(result._return_type, (JavaType.Class, JavaType.Parameterized))
            assert result._return_type.fully_qualified_name == 'list'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_str_startswith_returns_bool(self):
        source = '"hello".startswith("he")'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            assert result._return_type == JavaType.Primitive.Boolean
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_str_find_returns_int(self):
        source = '"hello".find("l")'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            assert result._return_type == JavaType.Primitive.Int
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestDeclaringTypeWithTyTypes:
    """Tests for declaring type resolution using ty-types inference."""

    def test_variable_method_declaring_type(self):
        """Calling a method on a typed variable resolves the declaring type."""
        source = 'x: str = "hello"\nx.upper()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'upper'
            assert result._declaring_type is not None
            assert result._declaring_type._fully_qualified_name == 'str'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_chained_call_declaring_type(self):
        """Chained calls resolve the intermediate return type as declaring type."""
        source = '"hello world".split().copy()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[0].value  # .copy()
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'copy'
            assert result._declaring_type is not None
            assert result._declaring_type._fully_qualified_name.startswith('list')
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_construction_receiver_declaring_type_when_ty_untypes_the_call(self):
        """A construction ty leaves untyped still yields a declaring type."""
        source = """
            import array

            class Subclass(array.array):
                pass

            Subclass().tobytes()
        """
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[2].value  # Subclass().tobytes()
            result = mapping.method_invocation_type(call)
            assert result is not None
            # `array.array` has no zero-argument overload, so ty resolves no
            # member on the construction.
            declaring = result._declaring_type
            assert declaring._fully_qualified_name == f'{_SOURCE_MODULE}.Subclass'
            assert declaring._supertype._fully_qualified_name == 'array.array'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_user_defined_class_method(self):
        """Method call on a user-defined class instance."""
        source = '''
            class Greeter:
                def greet(self, name: str) -> str:
                    return "Hello, " + name

            g = Greeter()
            g.greet("World")
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[2].value  # g.greet("World")
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'greet'
            assert result._declaring_type is not None
            assert result._declaring_type._fully_qualified_name.endswith('Greeter')
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_user_defined_class_method_return_type(self):
        """Return type from a user-defined class method."""
        source = '''
            class Greeter:
                def greet(self, name: str) -> str:
                    return "Hello, " + name

            g = Greeter()
            g.greet("World")
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[2].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._return_type == JavaType.Primitive.String
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_stdlib_os_path_join(self):
        """os.path.join() resolves correctly."""
        source = '''
            import os
            os.path.join("/tmp", "file.txt")
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'join'
            assert result._return_type == JavaType.Primitive.String
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestUnionTypes:
    """Tests for union / Optional type resolution."""

    def test_optional_str_variable_method(self):
        """Calling a method on an Optional[str] variable that's been narrowed."""
        source = '''
            from typing import Optional
            x: Optional[str] = "hello"
            if x is not None:
                x.upper()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            # x.upper() is inside the if body
            call = tree.body[2].body[0].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'upper'
            assert result._declaring_type is not None
            assert result._declaring_type._fully_qualified_name == 'str'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_optional_keeps_none_as_a_union_member(self):
        source = '''
            from typing import Optional
            def f(x: bool | None, o: Optional[int]) -> Optional[str]:
                x
                o
                return None

            f(None, None)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            body = tree.body[1].body
            for reference, member in ((body[0].value, JavaType.Primitive.Boolean),
                                      (body[1].value, JavaType.Primitive.Int)):
                result = mapping.type(reference)
                assert isinstance(result, JavaType.Union)
                assert set(result.bounds) == {member, JavaType.Primitive.Null}
            returned = mapping.method_invocation_type(tree.body[2].value)._return_type
            assert set(returned.bounds) == {JavaType.Primitive.String, JavaType.Primitive.Null}
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_optional_of_an_unresolved_type_is_unknown_rather_than_none(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'None'}
        mapping._type_registry[2] = {'kind': 'union', 'members': [999, 1]}
        assert isinstance(mapping._resolve_type(2), JavaType.Unknown)

    def test_bytes_is_a_class_distinct_from_str(self):
        source = '''
            def f(b: bytes):
                b
                inferred = b"x"
                inferred
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            body = tree.body[0].body
            for reference in (body[0].value, body[2].value):
                result = mapping.type(reference)
                assert isinstance(result, JavaType.Class)
                assert result.fully_qualified_name == 'bytes'
                assert result.supertype is not None
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestVariableTypes:
    """Tests for type() on variable/expression nodes."""

    def test_typed_variable(self):
        """type() on a variable with explicit annotation."""
        source = 'x: int = 42\nx'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[1].value  # the bare 'x' expression
            result = mapping.type(name_node)
            assert result == JavaType.Primitive.Int
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_inferred_str_variable(self):
        """type() on a variable inferred as str."""
        source = 'x = "hello"\nx'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[1].value
            result = mapping.type(name_node)
            assert result == JavaType.Primitive.String
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_type_on_call_node_returns_return_type(self):
        """type() on a Call node returns the return type, not JavaType.Method."""
        source = 'len("hello")'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[0].value
            result = mapping.type(call)
            assert result is not None
            assert not isinstance(result, JavaType.Method), \
                "type() should return the expression type, not JavaType.Method"
            assert result == JavaType.Primitive.Int
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_assignment_from_call_has_return_type(self):
        """type() on `"a-b-c".split("-", 1)` returns list type, not JavaType.Method."""
        source = 'parts = "a-b-c".split("-", 1)'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[0].value  # the Call node
            result = mapping.type(call)
            assert result is not None
            assert not isinstance(result, JavaType.Method), \
                "type() should return the expression type, not JavaType.Method"
            assert isinstance(result, (JavaType.Class, JavaType.Parameterized))
            assert result.fully_qualified_name == 'list'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_split_method_has_list_return_type(self):
        """method_invocation_type() for str.split() has list type as return type."""
        source = 'parts = "a-b-c".split("-", 1)'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[0].value  # the Call node
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert isinstance(result, JavaType.Method)
            assert result._name == 'split'
            assert result._return_type is not None
            assert not isinstance(result._return_type, JavaType.Unknown), \
                "Return type should not be Unknown"
            assert isinstance(result._return_type, (JavaType.Class, JavaType.Parameterized))
            assert result._return_type.fully_qualified_name == 'list'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestTupleElements:
    """Tests for per-position tuple element types."""

    @staticmethod
    def _tuple_descriptor(elements, class_name='tuple', module_name='builtins',
                          type_args=None):
        return {
            'kind': 'instance',
            'className': class_name,
            'moduleName': module_name,
            'typeArgs': type_args if type_args is not None else [],
            'tupleElements': elements,
        }

    def test_fixed_elements_become_type_parameters(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[2] = {'kind': 'instance', 'className': 'str'}
        # typeArgs holds the collapsed union; the elements must win over it.
        mapping._type_registry[400] = self._tuple_descriptor(
            [{'typeId': 1, 'kind': 'fixed'}, {'typeId': 2, 'kind': 'fixed'}],
            type_args=[3])
        mapping._type_registry[3] = {'kind': 'union', 'members': [1, 2]}

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Parameterized)
        assert result.fully_qualified_name == 'tuple'
        assert result._type_parameters == [JavaType.Primitive.Int,
                                           JavaType.Primitive.String]

    def test_homogeneous_element_becomes_array_type_parameter(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        # tuple[*tuple[int, ...], int]
        mapping._type_registry[400] = self._tuple_descriptor(
            [{'typeId': 1, 'kind': 'homogeneous'}, {'typeId': 1, 'kind': 'fixed'}],
            type_args=[1])

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Parameterized)
        assert result._type_parameters == [JavaType.Array(_elem_type=JavaType.Primitive.Int),
                                           JavaType.Primitive.Int]

    def test_type_var_tuple_element_resolves(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[2] = {'kind': 'typeVar', 'name': 'Ts',
                                     'typevarKind': 'TypeVarTuple'}
        mapping._type_registry[400] = self._tuple_descriptor(
            [{'typeId': 1, 'kind': 'fixed'}, {'typeId': 2, 'kind': 'typeVarTuple'}])

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Parameterized)
        assert result._type_parameters[0] == JavaType.Primitive.Int
        assert isinstance(result._type_parameters[1], JavaType.GenericTypeVariable)

    def test_empty_tuple_is_not_parameterized(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[400] = self._tuple_descriptor([])

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name == 'tuple'

    def test_tuple_subclass_is_not_parameterized_by_its_elements(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[2] = {'kind': 'instance', 'className': 'str'}
        mapping._type_registry[400] = self._tuple_descriptor(
            [{'typeId': 1, 'kind': 'fixed'}, {'typeId': 2, 'kind': 'fixed'}],
            class_name='MyTup', module_name='mymod')

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name == 'mymod.MyTup'

    def test_unrecognised_tuple_elements_shape_falls_back_to_type_args(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[400] = self._tuple_descriptor(
            {'elements': []}, type_args=[1])

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Parameterized)
        assert result._type_parameters == [JavaType.Primitive.Int]

    def test_falls_back_to_type_args_without_tuple_elements(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[400] = {
            'kind': 'instance', 'className': 'tuple', 'moduleName': 'builtins',
            'typeArgs': [1],
        }

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Parameterized)
        assert result._type_parameters == [JavaType.Primitive.Int]


@requires_ty_types_cli
class TestTupleElementsWithTyTypes:
    """End-to-end tuple element attribution using live ty-types."""

    def test_fixed_length_tuple_keeps_element_order(self):
        source = '''
            def pair() -> tuple[int, str]: ...
            pair()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.type(tree.body[1].value)
            assert isinstance(result, JavaType.Parameterized)
            assert result.fully_qualified_name == 'tuple'
            assert result._type_parameters == [JavaType.Primitive.Int,
                                               JavaType.Primitive.String]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_homogeneous_tuple_differs_from_one_tuple(self):
        source = '''
            def homo() -> tuple[int, ...]: ...
            def one() -> tuple[int]: ...
            homo()
            one()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            homo = mapping.type(tree.body[2].value)
            one = mapping.type(tree.body[3].value)
            assert isinstance(homo, JavaType.Parameterized)
            assert homo._type_parameters == [JavaType.Array(_elem_type=JavaType.Primitive.Int)]
            assert isinstance(one, JavaType.Parameterized)
            assert one._type_parameters == [JavaType.Primitive.Int]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestParameterizedTypes:
    """Tests for Parameterized type creation (e.g., list[str])."""

    def test_split_returns_parameterized_list(self):
        """str.split() should return Parameterized(list, [str])."""
        source = '"hello world".split()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            rt = result._return_type
            assert rt is not None
            assert isinstance(rt, JavaType.Parameterized), \
                f"Expected Parameterized, got {type(rt).__name__}"
            assert rt._type._fully_qualified_name == 'list'
            assert rt._type_parameters is not None
            assert len(rt._type_parameters) >= 1
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_parameterized_fqn_delegates(self):
        """Parameterized.fully_qualified_name should delegate to base type."""
        source = '"hello world".split()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            rt = result._return_type
            assert isinstance(rt, JavaType.Parameterized)
            assert rt.fully_qualified_name == 'list'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_list_class_has_supertype(self):
        """The list class should have a supertype populated from classLiteral."""
        source = '"hello world".split()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            rt = result._return_type
            assert isinstance(rt, JavaType.Parameterized)
            base = rt._type
            assert isinstance(base, JavaType.Class)
            assert getattr(base, '_supertype', None) is not None, \
                "list class should have a supertype"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_list_class_has_methods(self):
        """The list class should have methods populated from classLiteral."""
        source = '"hello world".split()'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.method_invocation_type(tree.body[0].value)
            assert result is not None
            rt = result._return_type
            assert isinstance(rt, JavaType.Parameterized)
            base = rt._type
            assert isinstance(base, JavaType.Class)
            methods = getattr(base, '_methods', None)
            assert methods is not None, "list class should have methods"
            assert len(methods) > 0
            method_names = [m._name for m in methods]
            assert 'copy' in method_names
            assert 'append' in method_names
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestMethodSignatureDetails:
    """Tests for parameter name and type resolution in method signatures."""

    def test_user_function_param_names(self):
        """Parameter names are resolved from a user-defined function."""
        source = '''
            def add(a: int, b: int) -> int:
                return a + b

            add(1, 2)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'add'
            assert result._parameter_names is not None
            assert 'a' in result._parameter_names
            assert 'b' in result._parameter_names
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_user_function_param_types(self):
        """Parameter types are resolved from a user-defined function."""
        source = '''
            def add(a: int, b: int) -> int:
                return a + b

            add(1, 2)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._parameter_types is not None
            assert len(result._parameter_types) == 2
            assert result._parameter_types[0] == JavaType.Primitive.Int
            assert result._parameter_types[1] == JavaType.Primitive.Int
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_method_filters_self_param(self):
        """Method signature should not include 'self' in parameter names."""
        source = '''
            class Calculator:
                def add(self, a: int, b: int) -> int:
                    return a + b

            c = Calculator()
            c.add(1, 2)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[2].value  # c.add(1, 2)
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'add'
            if result._parameter_names is not None:
                assert 'self' not in result._parameter_names
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_default_param_still_listed(self):
        """Parameters with defaults are still included."""
        source = '''
            def greet(name: str, greeting: str = "Hello") -> str:
                return f"{greeting}, {name}!"

            greet("World")
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._parameter_names is not None
            assert 'name' in result._parameter_names
            assert 'greeting' in result._parameter_names
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestTypingAliases:
    """Tests for typing module type aliases (e.g. typing.Text → str)."""

    def test_typing_text_resolves_to_str(self):
        """typing.Text (deprecated alias for str) should resolve to Primitive.String.

        ty-types resolves typing.Text to str at the type level, so our type_mapping
        receives className='str' and maps it to JavaType.Primitive.String automatically.
        """
        source = 'from typing import Text\nx: Text = "hello"\nx\n'
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[2].value  # bare 'x' expression
            result = mapping.type(name_node)
            assert result == JavaType.Primitive.String, \
                f"typing.Text should resolve to Primitive.String, got {result}"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestCyclicTypeResolution:
    """Tests that cyclic type references don't cause infinite recursion."""

    def test_cyclic_subclass_of_does_not_recurse(self):
        """Cyclic subclassOf references should return a placeholder Class, not crash."""
        mapping = PythonTypeMapping("", file_path=None)

        # Simulate two subclassOf descriptors that reference each other
        mapping._type_registry[10] = {'kind': 'subclassOf', 'base': 11}
        mapping._type_registry[11] = {'kind': 'subclassOf', 'base': 10}

        # This should NOT raise RecursionError
        result = mapping._resolve_type(10)

        assert result is not None
        assert result.fully_qualified_name == 'type'

    def test_cyclic_union_does_not_recurse(self):
        """Cyclic union members should not cause infinite recursion."""
        mapping = PythonTypeMapping("", file_path=None)

        mapping._type_registry[20] = {'kind': 'union', 'members': [21]}
        mapping._type_registry[21] = {'kind': 'subclassOf', 'base': 20}

        result = mapping._resolve_type(20)
        assert result is not None

    def test_resolved_type_is_cached(self):
        """Resolved types should be cached by type_id."""
        mapping = PythonTypeMapping("", file_path=None)

        mapping._type_registry[30] = {
            'kind': 'instance',
            'className': 'MyClass',
            'moduleName': 'mymod',
        }

        result1 = mapping._resolve_type(30)
        result2 = mapping._resolve_type(30)

        # Should return the same cached object
        assert result1 is result2
        assert isinstance(result1, JavaType.Class)

    def test_class_objects_reuse_fqn_dedup(self):
        """Different type_ids with same FQN should share the same Class object."""
        mapping = PythonTypeMapping("", file_path=None)

        # Two different type_ids that resolve to the same FQN
        mapping._type_registry[40] = {
            'kind': 'instance',
            'className': 'Shared',
            'moduleName': 'pkg',
        }
        mapping._type_registry[41] = {
            'kind': 'instance',
            'className': 'Shared',
            'moduleName': 'pkg',
        }

        result1 = mapping._resolve_type(40)
        result2 = mapping._resolve_type(41)

        # Both should resolve to the same Class object (FQN-based dedup)
        assert result1 is result2
        assert isinstance(result1, JavaType.Class)
        assert result1._fully_qualified_name == 'pkg.Shared'

    def test_primitive_not_wrapped_in_class(self):
        """Primitive types should not create unnecessary Class wrappers."""
        mapping = PythonTypeMapping("", file_path=None)

        mapping._type_registry[50] = {
            'kind': 'instance',
            'className': 'int',
        }

        result = mapping._resolve_type(50)
        assert result is JavaType.Primitive.Int


class TestParamSpecAndConcatenate:
    """Unit tests for the ty-types 0.0.31 `paramSpecName` / `concatenatePrefix` fields.

    Use mock descriptors so the logic is exercised without the ty-types CLI.
    End-to-end tests against real source live in
    TestParamSpecAndConcatenateIntegration below.
    """

    def test_paramspec_pair_collapses_to_single_entry(self):
        """The synthetic `*args` + `**kwargs` pair is folded into one entry
        whose name is the ParamSpec's name and whose type is Unknown."""
        mapping = PythonTypeMapping("", file_path=None)
        params = [
            {'name': 'args', 'kind': 'variadic', 'paramSpecName': 'P'},
            {'name': 'kwargs', 'kind': 'keywordVariadic', 'paramSpecName': 'P'},
        ]
        names, types = mapping._process_method_params(params)
        assert names == ['P']
        assert len(types) == 1
        assert isinstance(types[0], JavaType.Unknown)

    def test_concatenate_prefix_is_treated_as_positional(self):
        """A param flagged `concatenatePrefix: True` is emitted as-is;
        the trailing ParamSpec pair still collapses behind it."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[7] = {'kind': 'instance', 'className': 'int'}
        params = [
            {'name': '', 'kind': 'positionalOnly', 'typeId': 7,
             'concatenatePrefix': True},
            {'name': 'args', 'kind': 'variadic', 'paramSpecName': 'P'},
            {'name': 'kwargs', 'kind': 'keywordVariadic', 'paramSpecName': 'P'},
        ]
        names, types = mapping._process_method_params(params)
        assert names == ['', 'P']
        assert types[0] is JavaType.Primitive.Int
        assert isinstance(types[1], JavaType.Unknown)

    def test_plain_params_unchanged(self):
        """Regression: descriptors without the new fields still produce
        one entry per parameter with the declared type."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[2] = {'kind': 'instance', 'className': 'int'}
        params = [
            {'name': 'a', 'typeId': 1},
            {'name': 'b', 'typeId': 2},
        ]
        names, types = mapping._process_method_params(params)
        assert names == ['a', 'b']
        assert types == [JavaType.Primitive.Int, JavaType.Primitive.Int]

    def test_self_and_cls_still_filtered(self):
        """Filtering of self/cls still works when new fields are present."""
        mapping = PythonTypeMapping("", file_path=None)
        params = [
            {'name': 'self'},
            {'name': 'args', 'kind': 'variadic', 'paramSpecName': 'P'},
            {'name': 'kwargs', 'kind': 'keywordVariadic', 'paramSpecName': 'P'},
        ]
        names, _ = mapping._process_method_params(params)
        assert names == ['P']


@requires_ty_types_cli
class TestParamSpecAndConcatenateIntegration:
    """End-to-end tests exercising ty-types 0.0.31 ParamSpec/Concatenate output."""

    def test_callable_paramspec_collapses_in_invocation(self):
        """`cb()` where `cb: Callable[P, R]` yields a method type with a
        single collapsed `P` parameter rather than two variadic entries."""
        source = '''
            from typing import Callable, ParamSpec, TypeVar
            P = ParamSpec('P')
            R = TypeVar('R')

            def run(cb: Callable[P, R]) -> R:
                return cb()

            run(lambda: 42)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            cb_call = tree.body[3].body[0].value  # cb() inside run
            result = mapping.method_invocation_type(cb_call)
            assert result is not None
            assert result._parameter_names == ['P']
            assert result._parameter_types is not None
            assert len(result._parameter_types) == 1
            assert isinstance(result._parameter_types[0], JavaType.Unknown)
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_concatenate_keeps_prefix_and_collapses_tail(self):
        """`cb(1)` where `cb: Callable[Concatenate[int, P], R]` yields a
        method type with the leading `int` plus a single collapsed `P`."""
        source = '''
            from typing import Callable, Concatenate, ParamSpec, TypeVar
            P = ParamSpec('P')
            R = TypeVar('R')

            def run(cb: Callable[Concatenate[int, P], R]) -> R:
                return cb(1)

            run(lambda x: x)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            cb_call = tree.body[3].body[0].value  # cb(1) inside run
            result = mapping.method_invocation_type(cb_call)
            assert result is not None
            assert result._parameter_names is not None
            assert len(result._parameter_names) == 2
            assert result._parameter_names[-1] == 'P'
            assert result._parameter_types is not None
            assert result._parameter_types[0] == JavaType.Primitive.Int
            assert isinstance(result._parameter_types[1], JavaType.Unknown)
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_plain_function_method_type_unchanged(self):
        """Regression: a function with no ParamSpec/Concatenate produces the
        same (name, type) pairs it did before the 0.0.31 field additions."""
        source = '''
            def add(a: int, b: int) -> int:
                return a + b

            add(1, 2)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._parameter_names == ['a', 'b']
            assert result._parameter_types == [
                JavaType.Primitive.Int, JavaType.Primitive.Int]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestClassKind:
    """Tests for JavaType.Class.Kind inference from ty-types data."""

    def test_enum_class_has_enum_kind(self):
        """A class inheriting from Enum should have Kind.Enum."""
        source = '''
            from enum import Enum

            class Color(Enum):
                RED = 1
                GREEN = 2

            x = Color.RED
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            # x = Color.RED — the type of x should be Color
            name_node = tree.body[2].targets[0]  # x
            result = mapping.type(name_node)
            assert result is not None
            assert isinstance(result, JavaType.Class)
            assert result._fully_qualified_name.endswith('Color')
            assert result._kind == JavaType.FullyQualified.Kind.Enum
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_protocol_class_has_interface_kind(self):
        """A class inheriting from Protocol should have Kind.Interface."""
        source = '''
            from typing import Protocol

            class Greeter(Protocol):
                def greet(self, name: str) -> str: ...

            x: Greeter
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[2].target  # x
            result = mapping.type(name_node)
            assert result is not None
            assert isinstance(result, JavaType.Class)
            assert result._fully_qualified_name.endswith('Greeter')
            assert result._kind == JavaType.FullyQualified.Kind.Interface
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_regular_class_has_class_kind(self):
        """A regular class should have Kind.Class."""
        source = '''
            class MyClass:
                pass

            x = MyClass()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[1].targets[0]  # x
            result = mapping.type(name_node)
            assert result is not None
            assert isinstance(result, JavaType.Class)
            assert result._fully_qualified_name.endswith('MyClass')
            assert result._kind == JavaType.FullyQualified.Kind.Class
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_multiple_supertypes_stored_as_interfaces(self):
        """Python multiple inheritance: first supertype → _supertype, rest → _interfaces."""
        source = '''
            class Mixin:
                def mix(self) -> str:
                    return 'mixed'

            class Base:
                def base_method(self) -> int:
                    return 42

            class Multi(Base, Mixin):
                pass

            x = Multi()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[3].targets[0]  # x
            result = mapping.type(name_node)
            assert result is not None
            assert isinstance(result, JavaType.Class)
            assert result._fully_qualified_name.endswith('Multi')
            # First supertype → _supertype
            assert getattr(result, '_supertype', None) is not None, \
                "Multi should have a supertype"
            assert result._supertype._fully_qualified_name.endswith('Base')
            # Remaining supertypes → _interfaces
            interfaces = getattr(result, '_interfaces', None)
            assert interfaces is not None, \
                "Multi should have interfaces for additional supertypes"
            assert len(interfaces) >= 1
            iface_names = [i._fully_qualified_name for i in interfaces]
            assert any(n.endswith('Mixin') for n in iface_names)
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestDecoratedDeclarationType:
    """Regression tests for type attribution of *decorated* class/function declarations.

    CPython's ``ast`` places a decorated class/function's ``lineno``/``col_offset``
    at the ``class``/``def`` keyword, while ruff (ty's backend) starts the
    statement's range at the first decorator's ``@``. The byte-offset lookup must
    realign to the decorator, otherwise every decorated declaration resolves to no
    type — which is what left ``J.ClassDeclaration.getType()`` null for Python
    ``@dataclass`` classes (openrewrite/rewrite#8293).
    """

    def _class_type(self, source: str, class_name: str):
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            node = next(n for n in ast.walk(tree)
                        if isinstance(n, ast.ClassDef) and n.name == class_name)
            return mapping.type(node)
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_undecorated_class_declaration_has_type(self):
        result = self._class_type('class Foo:\n    pass\n', 'Foo')
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name.endswith('Foo')

    def test_dataclass_declaration_has_type(self):
        source = '''
            from dataclasses import dataclass


            @dataclass
            class Foo:
                x: int
        '''
        result = self._class_type(source, 'Foo')
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name.endswith('Foo')

    def test_custom_decorated_class_declaration_has_type(self):
        source = '''
            def deco(c):
                return c


            @deco
            class Foo:
                pass
        '''
        result = self._class_type(source, 'Foo')
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name.endswith('Foo')

    def test_multiple_decorators_class_declaration_has_type(self):
        source = '''
            def a(c):
                return c


            def b(c):
                return c


            @a
            @b
            class Foo:
                pass
        '''
        result = self._class_type(source, 'Foo')
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name.endswith('Foo')

    def test_decorated_function_declaration_has_method_type(self):
        source = '''
            import functools


            @functools.cache
            def f(x: int) -> int:
                return x
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            node = next(n for n in ast.walk(tree)
                        if isinstance(n, ast.FunctionDef) and n.name == 'f')
            result = mapping.method_declaration_type(node)
            assert result is not None
            assert result._return_type == JavaType.Primitive.Int
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestGenericTypeVariable:
    """Tests for typeVar → GenericTypeVariable conversion."""

    def test_plain_typevar_creates_generic_type_variable(self):
        """A typeVar descriptor with just a name should create a GenericTypeVariable."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T',
            'variance': 'invariant',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.name == 'T'
        assert result.variance == JavaType.GenericTypeVariable.Variance.Invariant
        assert result.bounds == []

    def test_covariant_typevar(self):
        """A typeVar with covariant variance should map correctly."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T_co',
            'variance': 'covariant',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.name == 'T_co'
        assert result.variance == JavaType.GenericTypeVariable.Variance.Covariant

    def test_contravariant_typevar(self):
        """A typeVar with contravariant variance should map correctly."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T_contra',
            'variance': 'contravariant',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.name == 'T_contra'
        assert result.variance == JavaType.GenericTypeVariable.Variance.Contravariant

    def test_typevar_with_upper_bound(self):
        """A typeVar with an upperBound should have a bounds list."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T',
            'variance': 'invariant',
            'upperBound': 101,
        }
        mapping._type_registry[101] = {
            'kind': 'instance',
            'className': 'int',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.name == 'T'
        assert len(result.bounds) == 1
        assert result.bounds[0] is JavaType.Primitive.Int

    def test_typevar_with_class_upper_bound(self):
        """A typeVar bounded by a class should resolve the bound."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T',
            'variance': 'covariant',
            'upperBound': 101,
        }
        mapping._type_registry[101] = {
            'kind': 'instance',
            'className': 'Comparable',
            'moduleName': 'builtins',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.variance == JavaType.GenericTypeVariable.Variance.Covariant
        assert len(result.bounds) == 1
        assert isinstance(result.bounds[0], JavaType.Class)
        assert result.bounds[0].fully_qualified_name == 'Comparable'

    def test_typevar_without_variance_defaults_to_invariant(self):
        """A typeVar without explicit variance should default to Invariant."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.name == 'T'
        assert result.variance == JavaType.GenericTypeVariable.Variance.Invariant

    def test_typevar_without_name_returns_unknown(self):
        """A typeVar without a name should return Unknown."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': '',
        }

        result = mapping._resolve_type(100)
        assert isinstance(result, JavaType.Unknown)

    def test_typevar_cached_by_type_id(self):
        """Resolved GenericTypeVariable should be cached by type_id."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[100] = {
            'kind': 'typeVar',
            'name': 'T',
            'variance': 'invariant',
        }

        result1 = mapping._resolve_type(100)
        result2 = mapping._resolve_type(100)
        assert result1 is result2


@requires_ty_types_cli
class TestImportedNameTypeAttribution:
    """Tests for type attribution of names imported via 'from X import Y'.

    When a name is imported (e.g. `from typing import Callable`) and then
    used in a type annotation, the identifier's field_type should resolve
    to a JavaType.Class with the fully qualified name, not JavaType.Unknown.
    """

    def test_typing_callable_has_fqn(self):
        """typing.Callable in a type annotation should resolve to typing.Callable, not Unknown."""
        source = '''
            from typing import Callable
            handler: Callable[[int], str] = lambda x: str(x)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            # handler: Callable[...] — the annotation target 'handler'
            ann_node = tree.body[1]  # AnnAssign
            # The annotation itself is the Subscript: Callable[[int], str]
            annotation = ann_node.annotation  # ast.Subscript
            # annotation.value is the Name node for 'Callable'
            callable_name = annotation.value
            result = mapping.type(callable_name)
            assert result is not None, "Callable name node should have a type"
            assert not isinstance(result, JavaType.Unknown), \
                f"Expected typing.Callable to resolve to a Class, got Unknown"
            assert isinstance(result, (JavaType.Class, JavaType.FullyQualified)), \
                f"Expected JavaType.Class, got {type(result).__qualname__}"
            assert 'typing' in result._fully_qualified_name, \
                f"Expected FQN containing 'typing', got '{result._fully_qualified_name}'"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_typing_callable_qualified_has_fqn(self):
        """typing.Callable via qualified access should also resolve correctly."""
        source = '''
            import typing
            handler: typing.Callable[[int], str] = lambda x: str(x)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            ann_node = tree.body[1]  # AnnAssign
            annotation = ann_node.annotation  # ast.Subscript
            # annotation.value is the Attribute node: typing.Callable
            attr_node = annotation.value  # ast.Attribute
            result = mapping.type(attr_node)
            assert result is not None, "typing.Callable attribute node should have a type"
            assert not isinstance(result, JavaType.Unknown), \
                f"Expected typing.Callable to resolve to a Class, got Unknown"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestCallableDescriptor:
    """Tests for the callable kind descriptor (Callable[[int], str])."""

    def test_callable_with_return_type(self):
        """A callable descriptor with returnType should resolve to the return type."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[200] = {
            'kind': 'callable',
            'parameters': [
                {'name': '', 'kind': 'positionalOnly', 'typeId': 201, 'hasDefault': False},
            ],
            'returnType': 202,
        }
        mapping._type_registry[201] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[202] = {'kind': 'instance', 'className': 'str'}

        result = mapping._resolve_type(200)
        assert result == JavaType.Primitive.String

    def test_callable_without_return_type(self):
        """A callable descriptor without returnType should return Unknown."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[200] = {
            'kind': 'callable',
            'parameters': [],
        }

        result = mapping._resolve_type(200)
        assert isinstance(result, JavaType.Unknown)

    def test_callable_is_not_variable(self):
        """Callable descriptors should not be treated as variables."""
        mapping = PythonTypeMapping("", file_path=None)
        descriptor = {'kind': 'callable', 'parameters': [], 'returnType': None}
        assert not mapping._is_variable_descriptor(descriptor)


class TestWrapperDescriptor:
    """Tests for the wrapperDescriptor kind."""

    def test_wrapper_descriptor_with_return_type(self):
        """A wrapperDescriptor with returnType should resolve to the return type."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[300] = {
            'kind': 'wrapperDescriptor',
            'descriptorKind': 'Get',
            'parameters': [
                {'name': 'self', 'kind': 'positionalOrKeyword', 'typeId': 301, 'hasDefault': False},
            ],
            'returnType': 302,
        }
        mapping._type_registry[301] = {'kind': 'instance', 'className': 'MyClass'}
        mapping._type_registry[302] = {'kind': 'instance', 'className': 'int'}

        result = mapping._resolve_type(300)
        assert result == JavaType.Primitive.Int

    def test_wrapper_descriptor_is_not_variable(self):
        """wrapperDescriptor should not be treated as a variable."""
        mapping = PythonTypeMapping("", file_path=None)
        descriptor = {'kind': 'wrapperDescriptor', 'descriptorKind': 'Set'}
        assert not mapping._is_variable_descriptor(descriptor)


class TestKnownInstanceDescriptor:
    """Tests for the knownInstance kind."""

    def test_known_instance_is_named_by_its_module(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[400] = {
            'kind': 'knownInstance',
            'className': 'Field',
            'moduleName': 'dataclasses',
            'knownInstanceKind': 'Field',
        }

        result = mapping._resolve_type(400)
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name == 'dataclasses.Field'

    def test_known_instance_no_module_exports_is_unknown(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[400] = {
            'kind': 'knownInstance',
            'className': 'Field',
            'knownInstanceKind': 'Field',
        }
        assert isinstance(mapping._resolve_type(400), JavaType.Unknown)

        mapping._type_registry[401] = {
            'kind': 'knownInstance',
            'className': '',
            'moduleName': 'typing',
        }
        assert isinstance(mapping._resolve_type(401), JavaType.Unknown)

        mapping._type_registry[402] = {
            'kind': 'knownInstance',
            'className': 'ConstraintSet',
            'moduleName': 'ty_extensions',
            'knownInstanceKind': 'ConstraintSet',
        }
        assert isinstance(mapping._resolve_type(402), JavaType.Unknown)

    def test_partial_call_is_named_by_the_partial(self):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[400] = {
            'kind': 'knownInstance',
            'className': 'MethodWrapperType',
            'moduleName': 'types',
            'knownInstanceKind': 'FunctoolsPartialCall',
        }
        assert _fqn(mapping._resolve_type(400)) == 'functools.partial'


class TestTypeAliasDescriptor:
    """Tests for the enriched typeAlias kind."""

    def test_type_alias_with_value_type(self):
        """A typeAlias with valueType should resolve to the underlying type."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[500] = {
            'kind': 'typeAlias',
            'name': 'MyAlias',
            'valueType': 501,
        }
        mapping._type_registry[501] = {'kind': 'instance', 'className': 'int'}

        result = mapping._resolve_type(500)
        assert result == JavaType.Primitive.Int

    @staticmethod
    def _recursive_tuple_alias():
        # R = tuple[int, "R | None"]: the alias's value refers back to the alias.
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[500] = {'kind': 'typeAlias', 'name': 'R', 'valueType': 501}
        mapping._type_registry[501] = {
            'kind': 'instance', 'className': 'tuple', 'moduleName': 'builtins',
            'tupleElements': [{'kind': 'fixed', 'typeId': 1},
                              {'kind': 'fixed', 'typeId': 502}],
        }
        mapping._type_registry[502] = {'kind': 'union', 'members': [500, 1]}
        return mapping

    def test_recursive_alias_entered_at_the_alias_resolves_to_its_value(self):
        mapping = self._recursive_tuple_alias()
        result = mapping._resolve_type(500)
        assert isinstance(result, JavaType.Parameterized)
        assert result.fully_qualified_name == 'tuple'
        assert result.type_parameters[0] == JavaType.Primitive.Int

        # Json = list["Json"] | str
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[2] = {'kind': 'instance', 'className': 'str'}
        mapping._type_registry[600] = {'kind': 'typeAlias', 'name': 'Json', 'valueType': 601}
        mapping._type_registry[601] = {'kind': 'union', 'members': [602, 2]}
        mapping._type_registry[602] = {'kind': 'instance', 'className': 'list',
                                       'moduleName': 'builtins', 'typeArgs': [600]}
        json = mapping._resolve_type(600)
        assert isinstance(json, JavaType.Union)
        json_list = next(t for t in json.bounds if isinstance(t, JavaType.Parameterized))
        assert isinstance(json_list.type_parameters[0], JavaType.Unknown)

    def test_recursive_alias_entered_at_its_value_resolves_to_its_value(self):
        mapping = self._recursive_tuple_alias()
        mapping._resolve_type(501)
        result = mapping._resolve_type(500)
        assert isinstance(result, JavaType.Parameterized)
        assert result.type_parameters[0] == JavaType.Primitive.Int

    def test_type_alias_without_value_type(self):
        """A typeAlias without valueType should fall back to class from name."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[500] = {
            'kind': 'typeAlias',
            'name': 'MyAlias',
        }

        result = mapping._resolve_type(500)
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name == 'MyAlias'

    def test_type_alias_with_class_value_type(self):
        """A typeAlias pointing to a class should resolve to that class."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[500] = {
            'kind': 'typeAlias',
            'name': 'StringList',
            'valueType': 501,
            'typeParameters': [],
        }
        mapping._type_registry[501] = {
            'kind': 'instance',
            'className': 'list',
        }

        result = mapping._resolve_type(500)
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name == 'list'


class TestTypeVarConstraints:
    """Tests for typeVar constraints field."""

    def test_typevar_with_constraints(self):
        """A typeVar with constraints should have them as bounds."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[600] = {
            'kind': 'typeVar',
            'name': 'T',
            'variance': 'invariant',
            'constraints': [601, 602],
        }
        mapping._type_registry[601] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[602] = {'kind': 'instance', 'className': 'str'}

        result = mapping._resolve_type(600)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert result.name == 'T'
        assert len(result.bounds) == 2
        assert result.bounds[0] is JavaType.Primitive.Int
        assert result.bounds[1] is JavaType.Primitive.String

    def test_typevar_upper_bound_takes_precedence_over_constraints(self):
        """upperBound should be used instead of constraints when both present."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[600] = {
            'kind': 'typeVar',
            'name': 'T',
            'variance': 'invariant',
            'upperBound': 601,
            'constraints': [602, 603],
        }
        mapping._type_registry[601] = {'kind': 'instance', 'className': 'float'}
        mapping._type_registry[602] = {'kind': 'instance', 'className': 'int'}
        mapping._type_registry[603] = {'kind': 'instance', 'className': 'str'}

        result = mapping._resolve_type(600)
        assert isinstance(result, JavaType.GenericTypeVariable)
        assert len(result.bounds) == 1
        assert result.bounds[0] is JavaType.Primitive.Double  # float -> Double


class TestBoundMethodClassName:
    """Tests for the boundMethod className field."""

    def test_bound_method_declaring_type_from_classname(self):
        """boundMethod with className should resolve declaring type."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[700] = {
            'kind': 'boundMethod',
            'name': 'method',
            'className': 'MyClass',
            'moduleName': 'mymod',
            'parameters': [],
            'returnType': 701,
        }
        mapping._type_registry[701] = {'kind': 'instance', 'className': 'str'}

        result = mapping._declaring_type_from_descriptor(mapping._type_registry[700])
        assert result is not None
        assert isinstance(result, JavaType.Class)
        assert result._fully_qualified_name == 'mymod.MyClass'

    def test_bound_method_declaring_type_builtins_no_module(self):
        """boundMethod from builtins should use just className."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[700] = {
            'kind': 'boundMethod',
            'name': 'upper',
            'className': 'str',
            'moduleName': 'builtins',
            'parameters': [],
            'returnType': 701,
        }
        mapping._type_registry[701] = {'kind': 'instance', 'className': 'str'}

        result = mapping._declaring_type_from_descriptor(mapping._type_registry[700])
        assert result is not None
        assert result._fully_qualified_name == 'str'


@requires_ty_types_cli
class TestNewDescriptorsWithTyTypes:
    """Integration tests for new ty-types 0.0.20 descriptor kinds using live ty-types."""

    def test_callable_annotation_resolves(self):
        """A Callable[[int], str] annotation should resolve."""
        source = '''
            from typing import Callable
            my_func: Callable[[int], str] = str
            my_func
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[2].value  # bare 'my_func' expression
            result = mapping.type(name_node)
            # The type of my_func should be a callable — resolve to its return type (str)
            # or to a class type. Either way, not Unknown.
            assert result is not None
            assert not isinstance(result, JavaType.Unknown), \
                "Callable annotation should not resolve to Unknown"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_bound_method_has_classname_declaring_type(self):
        """Bound method on user class should produce declaring type from className."""
        source = '''
            class Calculator:
                def add(self, a: int, b: int) -> int:
                    return a + b

            c = Calculator()
            c.add(1, 2)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[2].value  # c.add(1, 2)
            result = mapping.method_invocation_type(call)
            assert result is not None
            assert result._name == 'add'
            assert result._declaring_type is not None
            assert result._declaring_type._fully_qualified_name.endswith('Calculator')
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_range_call_resolves_to_builtin_range(self):
        source = '''
            r = range(3)
            r
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.type(tree.body[1].value)
            assert isinstance(result, JavaType.FullyQualified)
            assert result._fully_qualified_name == 'range'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_functools_partial_resolves_to_partial(self):
        source = '''
            import functools

            def f(a: int, b: str) -> bool:
                return True

            p = functools.partial(f, 1)
            p
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            result = mapping.type(tree.body[3].value)
            assert isinstance(result, JavaType.FullyQualified)
            assert result._fully_qualified_name == 'functools.partial'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_classmethod_over_a_callable_instance_keeps_its_call_site_method(self):
        # A classmethod binding a callable instance has no definition to take a
        # name, module or declaring class from, so ty sends a boundMethod
        # carrying none of them; the call site rebuilds the method regardless.
        source = '''
            class Caller:
                def __call__(self, x: int) -> str:
                    return ""

            class Holder:
                cm = classmethod(Caller())

            Holder.cm(1)
            Holder.cm
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            method = mapping.method_invocation_type(tree.body[-2].value)
            assert method is not None
            assert method._name == 'cm'
            assert _fqn(method._declaring_type) == 'test.Holder'

            attribute_type, _ = mapping.attribute_type_info(tree.body[-1].value)
            assert isinstance(attribute_type, JavaType.Unknown)
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_typevar_with_constraints_from_ty_types(self):
        """TypeVar with constraints should produce GenericTypeVariable with bounds."""
        source = '''
            from typing import TypeVar
            T = TypeVar('T', int, str)
            x: T
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            # Look up the type of 'x' which should be T
            name_node = tree.body[2].target  # x in 'x: T'
            result = mapping.type(name_node)
            # T should be a GenericTypeVariable
            if isinstance(result, JavaType.GenericTypeVariable):
                assert result.name == 'T'
                # With constraints, bounds should have int and str
                assert len(result.bounds) >= 1
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_type_alias_resolves_through_value(self):
        """A type alias should resolve through to its value type."""
        source = '''
            type MyInt = int
            x: MyInt = 42
            x
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[2].value  # bare 'x'
            result = mapping.type(name_node)
            # x: MyInt should resolve to int
            assert result is not None
            # Could be Primitive.Int or a Class('int') or Class('MyInt')
            # The key is it shouldn't be Unknown
            assert not isinstance(result, JavaType.Unknown), \
                "type alias should not resolve to Unknown"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_known_instance_typevar_resolves_to_class(self):
        """The TypeVar constructor name should resolve to a class, not Unknown."""
        source = '''
            from typing import TypeVar
            TypeVar
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            name_node = tree.body[1].value  # bare 'TypeVar'
            result = mapping.type(name_node)
            assert result is not None
            assert not isinstance(result, JavaType.Unknown), \
                "TypeVar name should resolve to a Class via knownInstance"
            assert isinstance(result, JavaType.Class)
            assert 'typing' in result._fully_qualified_name
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestDeclarationDeclaringType:
    """Tests for declaring type on function declarations."""

    def test_declaration_declaring_type_no_ty_types(self):
        """Without ty-types, declaring type remains None."""
        source = 'def greet(name: str) -> str:\n    return name\n'
        tree = ast.parse(source)
        mapping = PythonTypeMapping(source)
        func_node = tree.body[0]
        result = mapping.method_declaration_type(func_node)
        assert result is not None
        assert result._declaring_type is None

    @requires_ty_types_cli
    def test_declaring_type_is_the_enclosing_class_else_the_module(self):
        source = '''
            class Mine:
                def warn(self, msg): ...
                @staticmethod
                def s(x): ...
                @classmethod
                def c(cls, x): ...
                class Inner:
                    def i(self): ...

            def top(x): ...

            def outer():
                class Local:
                    def m(self): ...

            Mine().warn("x")
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            declaring = {
                node.name: mapping.method_declaration_type(node)._declaring_type.fully_qualified_name
                for node in ast.walk(tree) if isinstance(node, ast.FunctionDef)
            }
            assert declaring == {
                'warn': 'test.Mine',
                's': 'test.Mine',
                'c': 'test.Mine',
                'i': 'test.Mine.Inner',
                'top': 'test',
                'outer': 'test',
                'm': "test.<locals of function 'outer'>.Local",
            }
            call = mapping.method_invocation_type(tree.body[-1].value)
            assert call._declaring_type.fully_qualified_name == declaring['warn']
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    @requires_ty_types_cli
    def test_every_declaration_but_an_instance_method_is_static(self):
        source = '''
            class Mine:
                def warn(self, msg): ...
                @staticmethod
                def s(other: "Mine"): ...
                @classmethod
                def c(cls, x): ...

            def top(x):
                def nested(): ...
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            static = {
                node.name for node in ast.walk(tree) if isinstance(node, ast.FunctionDef)
                and mapping.method_declaration_type(node).flags_bit_map & JavaType.Flag.Static
            }
            assert static == {'s', 'c', 'top', 'nested'}
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    @requires_ty_types_cli
    def test_module_function_types_are_static(self):
        source = '''
            from helpers import util
        '''
        mapping, tree, tmpdir, client = _make_mapping(source, {'helpers.py': 'def util(x): ...\n'})
        try:
            alias = mapping.import_alias_type(tree.body[0].names[0])
            assert alias.flags_bit_map & JavaType.Flag.Static
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestDeclaringTypeUnification:
    """A class referenced in an annotation and reached again as a call
    receiver's declaring type must be one JavaType.Class object — not the
    enriched class plus a stray body-less stub at the same FQN."""

    def test_annotation_and_receiver_share_one_class(self):
        source = '''
            import os

            def f(p: os.PathLike) -> None:
                p.__fspath__()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            ann = tree.body[1].args.args[0].annotation  # os.PathLike
            ann_type = mapping.type(ann)
            base = ann_type._type if isinstance(ann_type, JavaType.Parameterized) else ann_type
            call = tree.body[1].body[0].value  # p.__fspath__()
            mt = mapping.method_invocation_type(call)
            assert mt is not None
            assert mt._declaring_type is base, \
                "declaring type must reuse the annotation's class, not mint a stub"
            assert getattr(mt._declaring_type, '_methods', None), \
                "declaring type should carry the enriched class body"
            assert not isinstance(mt._declaring_type, JavaType.ShallowClass), \
                "a class with a body must never be typed ShallowClass"
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_class_object_receiver_declaring_type_is_qualified(self):
        """A classLiteral receiver's declaring type keeps its module qualifier."""
        source = '''
            import os

            os.PathLike.register(bytes)
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            call = tree.body[1].value
            mt = mapping.method_invocation_type(call)
            assert mt is not None
            assert mt._declaring_type is not None
            # `register` is declared on the metaclass.
            assert mt._declaring_type.fully_qualified_name == 'abc.ABCMeta'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_module_reference_is_shallow_class(self):
        """A module used as a declaring type never gets a body, so it stays a
        ShallowClass reference stub."""
        source = '''
            import os

            os.getcwd()
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            mt = mapping.method_invocation_type(tree.body[1].value)
            assert mt is not None
            assert isinstance(mt._declaring_type, JavaType.ShallowClass)
            assert mt._declaring_type.fully_qualified_name == 'os'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_unresolved_reference_is_shallow_class(self):
        """An instance reference that resolves to no class body falls back to an
        FQN-only stub, minted as ShallowClass."""
        mapping = PythonTypeMapping('x = 1')
        mapping._type_registry[1] = {
            'kind': 'instance',
            'className': 'Widget',
            'moduleName': 'missing_dep',
        }
        t = mapping._resolve_type(1)
        assert isinstance(t, JavaType.ShallowClass)
        assert t.fully_qualified_name == 'missing_dep.Widget'


class TestFqnDedupSupertypes:
    """Tests that FQN-deduplicated types don't produce self-referential supertypes.

    Python's namedtuple pattern ``class Pair(namedtuple('Pair', ...))`` creates
    two types with the same FQN. The type mapping deduplicates by FQN, which can
    cause the single JavaType.Class object to have itself as its own supertype.
    """

    def test_namedtuple_subclass_no_self_supertype(self):
        """A class extending a namedtuple with the same name must not have
        itself as its own supertype.

        This is the pattern from importlib_metadata._collections.Pair that
        caused StackOverflowError in TypeUtils.isAssignableTo() on Moderne.
        """
        source = 'x = 1'
        mapping = PythonTypeMapping(source)

        # Simulate what ty-types produces for:
        #   class Pair(collections.namedtuple('Pair', 'name value')): ...
        # Two classLiteral descriptors with the same FQN but different type_ids.
        # type_id 1: the namedtuple-generated Pair, a tuple
        # type_id 2: the class Pair, whose supertype is type_id 1
        mapping._type_registry[3] = {
            'kind': 'classLiteral',
            'className': 'tuple',
            'moduleName': 'builtins',
            'supertypes': [],
        }
        mapping._type_registry[1] = {
            'kind': 'classLiteral',
            'className': 'Pair',
            'moduleName': 'mymodule',
            'supertypes': [3],
        }
        mapping._type_registry[2] = {
            'kind': 'classLiteral',
            'className': 'Pair',
            'moduleName': 'mymodule',
            'supertypes': [1],
        }

        type_pair = mapping._resolve_type(2)

        assert type_pair is not None
        assert isinstance(type_pair, JavaType.FullyQualified)
        assert type_pair.fully_qualified_name == 'mymodule.Pair'

        # Types are keyed by FQN once they leave the parser, so a namesake supertype
        # would become the class itself there
        supertype = getattr(type_pair, '_supertype', None)
        assert isinstance(supertype, JavaType.FullyQualified)
        assert supertype.fully_qualified_name != 'mymodule.Pair'
        assert supertype is mapping._resolve_type(3)

    @staticmethod
    def _namesake_registry(mapping):
        # class Pair(namedtuple('Pair', ...)) overriding __str__, with the generated Pair
        # declaring _replace, __str__ and a `name` field
        mapping._type_registry[3] = {'kind': 'classLiteral', 'className': 'tuple', 'moduleName': 'builtins',
                                     'supertypes': []}
        mapping._type_registry[10] = {'kind': 'function', 'name': '_replace', 'parameters': []}
        mapping._type_registry[11] = {'kind': 'function', 'name': '__str__', 'parameters': []}
        mapping._type_registry[12] = {'kind': 'function', 'name': '__str__', 'parameters': []}
        mapping._type_registry[13] = {'kind': 'instance', 'className': 'str'}
        mapping._type_registry[1] = {'kind': 'classLiteral', 'className': 'Pair', 'moduleName': 'mymodule',
                                     'supertypes': [3],
                                     'members': [{'name': '_replace', 'typeId': 10},
                                                 {'name': '__str__', 'typeId': 11},
                                                 {'name': 'name', 'typeId': 13, 'instanceAttribute': True}]}
        mapping._type_registry[2] = {'kind': 'classLiteral', 'className': 'Pair', 'moduleName': 'mymodule',
                                     'supertypes': [1], 'members': [{'name': '__str__', 'typeId': 12}]}

    def test_namesake_members_fold_into_the_class(self):
        """The class keeps what it inherited from the namesake it no longer extends,
        and its own declarations override the namesake's."""
        mapping = PythonTypeMapping('x = 1')
        self._namesake_registry(mapping)

        pair = mapping._resolve_type(2)
        namesake = mapping._resolve_type(1)

        methods = {m._name: m for m in pair._methods}
        assert sorted(methods) == ['__str__', '_replace']
        assert all(m._declaring_type is pair for m in pair._methods)
        assert [v._name for v in pair._members] == ['name']
        assert pair._members[0]._owner is pair
        # the class's own __str__, not a copy of the namesake's
        assert methods['__str__'] not in namesake._methods
        # the namesake is left as it was
        assert all(m._declaring_type is namesake for m in namesake._methods)
        assert namesake._members[0]._owner is namesake

    def test_class_sharing_the_namesake_does_not_see_the_class_methods(self):
        """Another class extending the same generated namedtuple keeps it as its
        supertype, which does not gain the folding class's overrides."""
        mapping = PythonTypeMapping('x = 1')
        self._namesake_registry(mapping)
        mapping._type_registry[4] = {'kind': 'classLiteral', 'className': 'Other', 'moduleName': 'mymodule',
                                     'supertypes': [1]}

        mapping._resolve_type(2)
        other = mapping._resolve_type(4)

        assert other._supertype is mapping._resolve_type(1)
        assert [m._name for m in other._supertype._methods] == ['_replace', '__str__']
        assert all(m._declaring_type is other._supertype for m in other._supertype._methods)


def _parse_with_types(files: dict, main_filename: str = 'm.py'):
    """Parse ``main_filename`` with type attribution enabled.

    Sibling modules in ``files`` are written into the same workspace so ty can
    resolve cross-module references. Returns ``(cu, tmpdir, client)``; the
    caller must call :func:`_cleanup_parse`.

    Each source is dedented so callers can pass cleanly indented triple-quoted
    strings; byte offsets used for type lookup are relative to the dedented text.
    """
    files = {name: dedent(src) for name, src in files.items()}
    tmpdir = tempfile.mkdtemp()
    for name, src in files.items():
        path = os.path.join(tmpdir, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, 'w', encoding='utf-8') as f:
            f.write(src)
    client = TyTypesClient()
    client.initialize(tmpdir)
    main_src = files[main_filename]
    main_path = os.path.join(tmpdir, main_filename)
    cu = ParserVisitor(main_src, main_path, client).visit_Module(ast.parse(main_src.removeprefix('\ufeff')))
    return cu, tmpdir, client


def _cleanup_parse(tmpdir, client):
    """Helper: tear down resources from :func:`_parse_with_types`."""
    client.shutdown()
    import shutil
    shutil.rmtree(tmpdir, ignore_errors=True)


@requires_ty_types_cli
def test_a_file_opening_with_a_byte_order_mark_is_attributed():
    cu, tmpdir, client = _parse_with_types({'m.py': '\ufeffdef helper(x: int) -> int:\n    return x\n\n\nhelper(1)\n'})
    try:
        [call] = _collect_method_invocations(cu)
        assert call.method_type.declaring_type.fully_qualified_name == 'm'
        assert call.method_type.return_type == JavaType.Primitive.Int
    finally:
        _cleanup_parse(tmpdir, client)


def test_a_call_after_a_non_ascii_character_on_its_line_is_attributed():
    cu, tmpdir, client = _parse_with_types({'m.py': 'def helper(x: int) -> int:\n    return x\n\n\ns = "é"; helper(1)\n'})
    try:
        [call] = _collect_method_invocations(cu)
        assert call.method_type.declaring_type.fully_qualified_name == 'm'
    finally:
        _cleanup_parse(tmpdir, client)


def test_a_call_after_a_form_feed_is_attributed():
    cu, tmpdir, client = _parse_with_types({'m.py': 'def helper(x: int) -> int:\n    return x\n\x0c\n\nhelper(1)\n'})
    try:
        [call] = _collect_method_invocations(cu)
        assert call.method_type.declaring_type.fully_qualified_name == 'm'
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
def test_a_star_parameters_declaration_shares_the_variable_of_its_uses():
    cu, tmpdir, client = _parse_with_types({'m.py': '''
        def g(*args: int, **  # a line break may part the stars from the name
              kwargs: str):
            return args, kwargs
    '''})
    try:
        declared: dict = {}
        used: dict = {}

        class _Collector(PythonVisitor):
            def visit_variable_declarations(self, vd, p):
                for nv in vd.variables:
                    declared[nv.name.simple_name] = nv
                return vd

            def visit_identifier(self, ident, p):
                used[ident.simple_name] = ident
                return ident

        _Collector().visit(cu, None)
        for name in ('args', 'kwargs'):
            use_type = used[name].type
            assert use_type is not None
            assert declared[name].name.type == use_type
            assert declared[name].variable_type is used[name].field_type
    finally:
        _cleanup_parse(tmpdir, client)


def _collect_method_invocations(cu) -> list:
    """Collect all J.MethodInvocation nodes in a parsed tree."""
    found: list = []

    class _Collector(PythonVisitor):
        def visit_method_invocation(self, mi, p):
            found.append(mi)
            return super().visit_method_invocation(mi, p)

    _Collector().visit(cu, None)
    return found


def _collect_class_declarations(cu) -> dict:
    """Collect J.ClassDeclaration nodes in a parsed tree, keyed by simple name."""
    found: dict = {}

    class _Collector(PythonVisitor):
        def visit_class_declaration(self, cd, p):
            found[cd.name.simple_name] = cd
            return super().visit_class_declaration(cd, p)

    _Collector().visit(cu, None)
    return found


@requires_ty_types_cli
def test_field_specifier_assignment_takes_declared_type():
    src = '''
        from dataclasses import dataclass, field
        from typing import Final

        @dataclass
        class D:
            q: int = field(default=1)
            r: "int" = field(default=2)
            s: Final = field(default=3)
            t: Missing = field(default=4)
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        found: list = []

        class _Collector(PythonVisitor):
            def visit_assignment(self, a, p):
                found.append(a)
                return super().visit_assignment(a, p)

        _Collector().visit(cu, None)
        assignment = found[0]
        target = assignment.variable.expression
        assert assignment.type == JavaType.Primitive.Int
        assert target.type == JavaType.Primitive.Int
        assert target.field_type.type == JavaType.Primitive.Int

        quoted = found[1]
        assert quoted.type == JavaType.Primitive.Int
        assert quoted.variable.expression.type == JavaType.Primitive.Int

        bare_final = found[2]
        assert isinstance(bare_final.type, JavaType.Unknown)
        assert isinstance(bare_final.variable.expression.type, JavaType.Unknown)

        # a name that resolves to nothing is unknown too, and has no qualified name to compare
        unresolved = found[3]
        assert isinstance(unresolved.type, JavaType.Unknown)
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
def test_quoted_type_hint_takes_the_type_it_names():
    src = '''
        def f() -> "int":
            return 1

        a: "int"
        b: "list[int]" = []
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        hints: list = []

        class _Collector(PythonVisitor):
            def visit_type_hint(self, hint, p):
                hints.append(hint)
                return super().visit_type_hint(hint, p)

        _Collector().visit(cu, None)
        returns, annotation_only, with_value = hints
        assert returns.type == JavaType.Primitive.Int
        assert annotation_only.type == JavaType.Primitive.Int
        assert isinstance(with_value.type, JavaType.Parameterized)
        assert with_value.type.fully_qualified_name == 'list'
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestMethodInvocationResultType:
    """J.MethodInvocation.type must reflect the callee's return type.

    Mirrors the Java contract where ``J.MethodInvocation.getType()`` returns
    ``methodType == null ? null : methodType.getReturnType()``. Without this,
    receivers like ``get_user().attr`` are untyped and recipes cannot reason
    about the result of a call.
    """

    def test_method_invocation_type_is_return_type(self):
        src = '''
            class Widget:
                pass

            def make_widget() -> Widget:
                return Widget()

            w = make_widget()
        '''
        cu, tmpdir, client = _parse_with_types({'m.py': src})
        try:
            make = [c for c in _collect_method_invocations(cu)
                    if c.name.simple_name == 'make_widget']
            assert make, "expected a make_widget() invocation in the tree"
            t = make[0].type
            assert t is not None, \
                "MethodInvocation.type must reflect the method's return type, not None"
            assert isinstance(t, JavaType.Class)
            assert t.fully_qualified_name == 'm.Widget'
        finally:
            _cleanup_parse(tmpdir, client)

    def test_method_invocation_type_matches_method_return_type(self):
        """The derived ``type`` equals the underlying ``method_type.return_type``."""
        src = '''
            class Widget:
                pass

            def make_widget() -> Widget:
                return Widget()

            w = make_widget()
        '''
        cu, tmpdir, client = _parse_with_types({'m.py': src})
        try:
            make = [c for c in _collect_method_invocations(cu)
                    if c.name.simple_name == 'make_widget']
            assert make
            mi = make[0]
            assert mi.method_type is not None
            assert mi.type is mi.method_type.return_type
        finally:
            _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestSupertypeChainResolution:
    """A subclass chain must be walkable across module boundaries.

    ty-types (>= 0.0.39) surfaces a base class as a classLiteral with its real
    fully-qualified name even when the base lives in another module, so
    ``ClassDeclaration.type`` carries a resolved ``_supertype`` chain rather
    than dead-ending at ``JavaType.Unknown``.
    """

    def test_cross_module_supertype_chain(self):
        base = "class Base:\n    pass\n"
        main = '''
            from basemod import Base

            class Mid(Base):
                pass

            class Leaf(Mid):
                pass
        '''
        cu, tmpdir, client = _parse_with_types(
            {'basemod.py': base, 'm.py': main}, main_filename='m.py')
        try:
            classes = _collect_class_declarations(cu)

            mid = classes['Mid'].type
            assert isinstance(mid, JavaType.Class)
            assert isinstance(mid._supertype, JavaType.FullyQualified)
            assert not isinstance(mid._supertype, JavaType.Unknown), \
                "cross-module base must resolve to a real class, not Unknown"
            assert mid._supertype.fully_qualified_name == 'basemod.Base'

            leaf = classes['Leaf'].type
            assert isinstance(leaf, JavaType.Class)
            assert leaf._supertype.fully_qualified_name == 'm.Mid'
            # Transitive: Leaf -> Mid -> Base, crossing the module boundary.
            grand = leaf._supertype._supertype
            assert grand is not None
            assert grand.fully_qualified_name == 'basemod.Base'
        finally:
            _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
@pytest.mark.parametrize('decorator', ['mock.patch.object(Request, "send")', 'mock.patch("m.Request.send")'])
def test_a_class_decorated_into_a_union_is_typed_as_itself(decorator):
    """A decorator read through a name bound twice types the decorated binding as a union,
    which a class declaration, as the class it declares, never is."""
    src = f'''
        try:
            from unittest import mock
        except ImportError:
            import mock


        class Request:
            def send(self): ...


        @{decorator}
        class TestBuildProxy:
            pass
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        declared = _collect_class_declarations(cu)['TestBuildProxy'].type
        assert isinstance(declared, JavaType.Class)
        assert declared.fully_qualified_name == 'm.TestBuildProxy'
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
@pytest.mark.parametrize('returned', ['int', '"Bar"'])
def test_a_class_decorated_into_another_type_is_typed_as_itself(returned):
    src = f'''
        class Bar:
            pass


        class Base:
            pass


        def replace(c) -> {returned}:
            ...


        @replace
        class Foo(Base):
            def method(self):
                ...
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        declared = _collect_class_declarations(cu)['Foo'].type
        assert type(declared) is JavaType.Class
        assert declared.fully_qualified_name == 'm.Foo'
        assert declared.supertype.fully_qualified_name == 'm.Base'
        assert [method.name for method in declared._methods] == ['method']
        assert [annotation.fully_qualified_name for annotation in declared._annotations] == ['m.replace']
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
def test_a_class_without_methods_decorated_into_another_type_keeps_its_bases():
    src = '''
        class Base:
            pass


        class Mixin:
            pass


        def replace(c) -> int:
            ...


        @replace
        class Foo(Base, Mixin):
            pass
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        declared = _collect_class_declarations(cu)['Foo'].type
        assert declared.fully_qualified_name == 'm.Foo'
        assert declared.supertype.fully_qualified_name == 'm.Base'
        assert [interface.fully_qualified_name for interface in declared.interfaces] == ['m.Mixin']
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
def test_a_decorated_function_does_not_rename_the_classes_after_it():
    src = '''
        import functools


        @functools.lru_cache
        def cached():
            return 1


        class Base:
            pass


        class Foo(Base):
            pass
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        declared = _collect_class_declarations(cu)['Foo'].type
        assert type(declared) is JavaType.Class
        assert declared.fully_qualified_name == 'm.Foo'
        assert declared.supertype.fully_qualified_name == 'm.Base'
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
def test_decorated_nested_classes_keep_their_declaration_scopes():
    src = '''
        def replace(c) -> int:
            ...


        class Outer:
            @replace
            class Nested:
                pass

            def method(self):
                @replace
                class Local:
                    pass
    '''
    cu, tmpdir, client = _parse_with_types({'m.py': src})
    try:
        classes = _collect_class_declarations(cu)
        nested = classes['Nested'].type
        local = classes['Local'].type
        assert isinstance(nested, JavaType.Class)
        assert nested.fully_qualified_name == 'm.Outer.Nested'
        assert isinstance(local, JavaType.Class)
        assert local.fully_qualified_name == "m.Outer.<locals of function 'method'>.Local"
    finally:
        _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestInheritedCallDeclaringType:
    """Attribution of a call to a method the receiver's class does not override."""

    SRC = '''
        import threading

        class Worker(threading.Thread):
            def run(self):
                pass

        w = Worker()
        w.getName()
        w.run()
    '''

    def test_an_inherited_call_names_the_declaring_class(self):
        cu, tmpdir, client = _parse_with_types({'m.py': self.SRC})
        try:
            declaring = {c.name.simple_name: c.method_type.declaring_type
                         for c in _collect_method_invocations(cu)}

            assert _fqn(declaring['getName']) == 'threading.Thread', \
                f"inherited without override: got {declaring['getName']!r}"

            assert _fqn(declaring['run']) == 'm.Worker', \
                f"overridden, so the subclass declares it: got {declaring['run']!r}"
        finally:
            _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestSelfReceiverDeclaringType:
    """A call through ``self`` or ``cls`` resolves to a class, not to ``Unknown``,
    which ``MethodMatcher`` and ``UsesMethod`` cannot gate on."""

    SRC = '''
        class Base:
            def greet(self):
                return "hi"

            @classmethod
            def build(cls):
                return cls()

        class Child(Base):
            def go(self):
                self.greet()

            @classmethod
            def make(cls):
                return cls.build()
    '''

    def test_self_and_cls_receivers_resolve_to_the_declaring_class(self):
        cu, tmpdir, client = _parse_with_types({'m.py': self.SRC})
        try:
            declaring = {c.name.simple_name: c.method_type.declaring_type
                         for c in _collect_method_invocations(cu)}

            assert _fqn(declaring['greet']) == 'm.Base', \
                f"self-rooted call: got {declaring['greet']!r}"

            assert _fqn(declaring['build']) == 'm.Base', \
                f"cls-rooted call: got {declaring['build']!r}"
        finally:
            _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestSuperReceiverDeclaringType:
    """A `super()`-rooted call is owned by the class declaring what it resolves to."""

    SRC = '''
        class A:
            def f(self) -> int:
                return 1

        class B(A):
            pass

        class C(B):
            def f(self) -> str:
                return "s"

            def go(self):
                super().f()
    '''

    def test_super_takes_the_declaring_class_not_the_pivot(self):
        mapping, tree, tmpdir, client = _make_mapping(self.SRC)
        try:
            super_f = tree.body[2].body[1].body[0].value
            assert _fqn(mapping._get_declaring_type(super_f)) == 'test.A'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestSubprocessEnvironment:
    """TyTypesClient must point ty-types at the running interpreter's
    environment so third-party imports (and their supertypes) resolve, rather
    than relying on an activated venv being present in the ambient environment.
    """

    def test_injects_virtualenv_when_in_venv_and_unset(self):
        env = TyTypesClient._subprocess_env(
            base_env={'PATH': '/usr/bin'},
            prefix='/proj/.venv',
            base_prefix='/usr',
        )
        assert env['VIRTUAL_ENV'] == '/proj/.venv'
        # The venv's bin dir is prepended so ty discovers the right interpreter.
        assert env['PATH'].split(os.pathsep)[0] == os.path.join('/proj/.venv', 'bin')
        assert '/usr/bin' in env['PATH']

    def test_respects_existing_virtualenv(self):
        env = TyTypesClient._subprocess_env(
            base_env={'VIRTUAL_ENV': '/already/set', 'PATH': '/usr/bin'},
            prefix='/proj/.venv',
            base_prefix='/usr',
        )
        # An explicitly chosen environment must never be overridden.
        assert env['VIRTUAL_ENV'] == '/already/set'
        assert env['PATH'] == '/usr/bin'

    def test_no_injection_outside_venv(self):
        env = TyTypesClient._subprocess_env(
            base_env={'PATH': '/usr/bin'},
            prefix='/usr',
            base_prefix='/usr',
        )
        # Not a virtual environment — leave discovery to ty's defaults.
        assert 'VIRTUAL_ENV' not in env
        assert env['PATH'] == '/usr/bin'


@requires_ty_types_cli
class TestMethodDeclarationResultType:
    """J.MethodDeclaration.type must reflect the declared return type
    (mirrors Java J.MethodDeclaration.getType() == methodType.returnType)."""

    def test_method_declaration_type_is_return_type(self):
        src = '''
            class Widget:
                pass

            def make_widget() -> Widget:
                return Widget()
        '''
        cu, tmpdir, client = _parse_with_types({'m.py': src})
        try:
            decls = []

            class _Collector(PythonVisitor):
                def visit_method_declaration(self, md, p):
                    decls.append(md)
                    return super().visit_method_declaration(md, p)

            _Collector().visit(cu, None)
            make = [d for d in decls if d.name.simple_name == 'make_widget']
            assert make, "expected a make_widget() declaration in the tree"
            md = make[0]
            assert md.method_type is not None
            t = md.type
            assert t is not None, \
                "MethodDeclaration.type must reflect the declared return type, not None"
            assert isinstance(t, JavaType.Class)
            assert t.fully_qualified_name == 'm.Widget'
            assert t is md.method_type.return_type
        finally:
            _cleanup_parse(tmpdir, client)


class TestSubclassOfDescriptor:
    """Unit tests for the ty-types `subclassOf` descriptor kind (``type[X]``).

    ty surfaces a *class object* ``type[X]`` as a ``subclassOf`` descriptor whose
    ``base`` is ``X``. A value of this type is the class ``X`` itself, NOT an
    instance of ``X``, so it must resolve to a representation distinct from an
    instance of ``X``: a ``JavaType.Parameterized`` over ``type`` carrying ``X``
    as its sole type parameter (mirroring how ``list[X]`` is modelled). This
    keeps ``is_assignable_to(X, type[X])`` False while leaving the wrapped class
    recoverable through ``type_parameters[0]``.

    Use mock descriptors so the logic is exercised without the ty-types CLI.
    End-to-end tests against real source live in TestClassObjectTypeAttribution.
    """

    def test_subclass_of_resolves_to_parameterized_type_over_base(self):
        """``type[M]`` resolves to ``Parameterized`` over ``type`` with ``M``."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'classLiteral', 'className': 'M', 'moduleName': 'mymod',
        }
        mapping._type_registry[10] = {
            'kind': 'subclassOf', 'display': 'type[M]', 'base': 5,
        }
        result = mapping._resolve_type(10)
        assert isinstance(result, JavaType.Parameterized)
        assert result.type.fully_qualified_name == 'type'
        assert result.type_parameters is not None
        assert len(result.type_parameters) == 1
        wrapped = result.type_parameters[0]
        assert isinstance(wrapped, JavaType.FullyQualified)
        assert wrapped.fully_qualified_name == 'mymod.M'

    def test_subclass_of_not_assignable_to_base_instance(self):
        """A ``type[M]`` value is NOT assignable to the instance type ``M``."""
        from rewrite.python.type_utils import is_assignable_to
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'classLiteral', 'className': 'M', 'moduleName': 'mymod',
        }
        mapping._type_registry[10] = {'kind': 'subclassOf', 'base': 5}
        result = mapping._resolve_type(10)
        assert not is_assignable_to('mymod.M', result)

    def test_subclass_of_assignable_to_type(self):
        """A ``type[M]`` value IS assignable to ``type``."""
        from rewrite.python.type_utils import is_assignable_to
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'classLiteral', 'className': 'M', 'moduleName': 'mymod',
        }
        mapping._type_registry[10] = {'kind': 'subclassOf', 'base': 5}
        result = mapping._resolve_type(10)
        assert is_assignable_to('type', result)

    def test_instance_is_assignable_to_base(self):
        """Contrast: an *instance* of ``M`` stays assignable to ``M``."""
        from rewrite.python.type_utils import is_assignable_to
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'classLiteral', 'className': 'M', 'moduleName': 'mymod',
        }
        mapping._type_registry[6] = {
            'kind': 'instance', 'className': 'M', 'moduleName': 'mymod', 'classId': 5,
        }
        result = mapping._resolve_type(6)
        assert is_assignable_to('mymod.M', result)

    def test_subclass_of_without_base_is_unknown(self):
        """A ``subclassOf`` descriptor lacking ``base`` degrades to Unknown."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[12] = {'kind': 'subclassOf', 'display': 'type[?]'}
        result = mapping._resolve_type(12)
        assert isinstance(result, JavaType.Unknown)

    def test_subclass_of_declaring_type_resolves_to_base(self):
        """The declaring-type path resolves ``type[M]`` through to ``M``.

        A classmethod/attribute reached through a ``type[M]`` value is declared
        on ``M`` (or its metaclass), so the declaring type must remain ``M`` — a
        ``FullyQualified``, not the ``type`` wrapper.
        """
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'instance', 'className': 'M', 'moduleName': 'mymod',
        }
        mapping._type_registry[10] = {'kind': 'subclassOf', 'base': 5}
        result = mapping._resolve_declaring_type(10)
        assert result is not None
        assert result.fully_qualified_name == 'mymod.M'


class TestTypeFormDescriptor:
    """Unit tests for the ty-types 0.0.44 `typeForm` descriptor kind.

    PEP 747 `TypeForm[T]` values (a type expression used as a runtime value,
    e.g. ``x: TypeForm[str] = str``) are surfaced by ty-types >= 0.0.44 as a
    first-class ``typeForm`` descriptor carrying a ``typeArgument`` reference,
    rather than the older ``other`` fallback. Like ``subclassOf`` (``type[X]``),
    a ``TypeForm[T]`` value is the *type* ``T`` used as a value, not an instance
    of ``T``, so it resolves to a class-object representation: a
    ``Parameterized`` over ``type`` wrapping ``T`` (the wrapped argument stays
    recoverable through ``type_parameters[0]``).

    Use mock descriptors so the logic is exercised without the ty-types CLI.
    End-to-end tests against real source live in TestTypeFormIntegration below.
    """

    def test_type_form_resolves_to_class_object_over_primitive_argument(self):
        """`TypeForm[str]` resolves to a class object wrapping its argument (str)."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[3] = {'kind': 'instance', 'className': 'str'}
        mapping._type_registry[10] = {
            'kind': 'typeForm', 'display': 'TypeForm[str]', 'typeArgument': 3,
        }
        result = mapping._resolve_type(10)
        assert isinstance(result, JavaType.Parameterized)
        assert result.type.fully_qualified_name == 'type'
        assert result.type_parameters == [JavaType.Primitive.String]

    def test_type_form_resolves_to_class_object_over_class_argument(self):
        """`TypeForm[MyClass]` wraps the resolved class type as a class object."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'classLiteral', 'className': 'MyClass', 'moduleName': 'mymod',
        }
        mapping._type_registry[11] = {
            'kind': 'typeForm', 'display': 'TypeForm[MyClass]', 'typeArgument': 5,
        }
        result = mapping._resolve_type(11)
        assert isinstance(result, JavaType.Parameterized)
        assert result.type.fully_qualified_name == 'type'
        assert result.type_parameters is not None
        assert result.type_parameters[0].fully_qualified_name == 'mymod.MyClass'

    def test_type_form_declaring_type_resolves_to_type_argument(self):
        """Declaring-type resolution unwraps `typeForm` to its argument too,
        mirroring `subclassOf`."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[5] = {
            'kind': 'instance', 'className': 'MyClass', 'moduleName': 'mymod',
        }
        mapping._type_registry[11] = {
            'kind': 'typeForm', 'display': 'TypeForm[MyClass]', 'typeArgument': 5,
        }
        result = mapping._resolve_declaring_type(11)
        assert result is not None
        assert result.fully_qualified_name == 'mymod.MyClass'

    def test_type_form_without_type_argument_is_unknown(self):
        """A `typeForm` descriptor lacking `typeArgument` degrades to Unknown
        rather than raising."""
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[12] = {'kind': 'typeForm', 'display': 'TypeForm[?]'}
        result = mapping._resolve_type(12)
        assert isinstance(result, JavaType.Unknown)


@requires_ty_types_cli
class TestTypeFormIntegration:
    """End-to-end tests exercising ty-types 0.0.44 TypeForm output.

    Requires ty-types >= 0.0.44, which surfaces PEP 747 `TypeForm[T]` as a
    first-class `typeForm` descriptor whose `typeArgument` is the wrapped type
    (for `TypeForm[str]`, an `instance` of `str`). Without the `typeForm`
    handling in type_mapping this regresses to Unknown on 0.0.44; with it, the
    reference resolves to `str`. CLIs predating the TypeForm variant infer the
    reference as the `str` *class* instead, so this assertion is version-gated
    (same contract as the ParamSpec/Concatenate integration tests).
    """

    def test_type_form_value_resolves_to_class_object_over_argument(self):
        """Reading a `TypeForm[str]` value resolves to a class object wrapping `str`."""
        source = '''
            from typing_extensions import TypeForm
            string_form: TypeForm[str] = str
            ref = string_form
        '''
        mapping, tree, tmpdir, client = _make_mapping(source)
        try:
            ref = tree.body[2].value  # `string_form` on the RHS of `ref = string_form`
            result = mapping.type(ref)
            assert isinstance(result, JavaType.Parameterized)
            assert result.type.fully_qualified_name == 'type'
            assert result.type_parameters == [JavaType.Primitive.String]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestClassObjectTypeAttribution:
    """End-to-end: a ``type[X]`` class object must be distinct from an instance.

    A parameter ``c: type[M]`` is a *class object*; a parameter ``inst: M`` is an
    *instance*. Before the fix both resolved to the identical ``JavaType.Class``
    for ``M``, so recipes could not tell class access from instance access (e.g.
    ``ReplaceModelFieldsInstanceAccess`` rewrote class access ``settings_cls.``
    ``model_fields`` as if it were an instance). After the fix only the instance
    is assignable to ``M``; the class object is assignable to ``type`` instead,
    with ``M`` still recoverable.

    First-party only — no third-party dependency environment required.
    """

    _SOURCE = dedent('''
        class M:
            x: int = 0

        def via_type_param(c: type[M]):
            return c

        def via_instance_param(inst: M):
            return inst
    ''')

    @staticmethod
    def _collect_ident_types(cu, name):
        from rewrite.java.tree import Identifier
        collected = []

        class _Collector(PythonVisitor):
            def visit_identifier(self, ident: Identifier, p):
                if ident.simple_name == name and ident.type is not None:
                    collected.append(ident.type)
                return super().visit_identifier(ident, p)

        _Collector().visit(cu, None)
        return collected

    def test_type_param_is_class_object_not_instance(self):
        from rewrite.python.type_utils import is_assignable_to
        cu, tmpdir, client = _parse_with_types({'m.py': self._SOURCE}, 'm.py')
        try:
            c_types = self._collect_ident_types(cu, 'c')
            inst_types = self._collect_ident_types(cu, 'inst')
            assert c_types, "no typed `c` identifier found in parsed LST"
            assert inst_types, "no typed `inst` identifier found in parsed LST"

            # The instance parameter IS assignable to M.
            assert all(is_assignable_to('m.M', t) for t in inst_types), \
                "an instance of M must be assignable to M"
            # The class-object parameter is NOT assignable to the instance type M …
            assert not any(is_assignable_to('m.M', t) for t in c_types), \
                "a type[M] class object must NOT be assignable to instance type M"
            # … but IS assignable to `type`.
            assert all(is_assignable_to('type', t) for t in c_types), \
                "a type[M] class object must be assignable to `type`"
        finally:
            _cleanup_parse(tmpdir, client)

    def test_type_param_wrapped_class_recoverable(self):
        cu, tmpdir, client = _parse_with_types({'m.py': self._SOURCE}, 'm.py')
        try:
            c_types = self._collect_ident_types(cu, 'c')
            param = next((t for t in c_types if isinstance(t, JavaType.Parameterized)), None)
            assert param is not None, "type[M] must resolve to a Parameterized type"
            assert param.type.fully_qualified_name == 'type'
            assert param.type_parameters and len(param.type_parameters) == 1
            assert param.type_parameters[0].fully_qualified_name == 'm.M'
        finally:
            _cleanup_parse(tmpdir, client)

    def test_classmethod_reached_through_type_param_resolves(self):
        """A classmethod reached via a ``type[M]`` value resolves to ``M``.

        Requirement 2: the wrapped class stays usable — the declaring-type path
        attributes ``c.make()`` to a method declared on ``M``, not on ``type``.
        """
        source = '''
            class M:
                @classmethod
                def make(cls) -> 'M':
                    return cls()

            def use(c: type[M]):
                return c.make()
        '''
        cu, tmpdir, client = _parse_with_types({'m.py': source}, 'm.py')
        try:
            calls = [mi for mi in _collect_method_invocations(cu)
                     if mi.name.simple_name == 'make']
            assert calls, "expected a c.make() invocation in the tree"
            mt = calls[0].method_type
            assert mt is not None, \
                "a classmethod reached through type[M] must still resolve"
            assert mt.declaring_type is not None
            # Declared on the class M (its FQN), not on the `type` wrapper.
            fqn = mt.declaring_type.fully_qualified_name
            assert fqn in ('m.M', 'M'), fqn
            assert fqn != 'type'
        finally:
            _cleanup_parse(tmpdir, client)

    def test_classmethod_cls_param_unchanged(self):
        """The implicit ``cls`` of a @classmethod stays a class object.

        ty already treats ``cls`` as a class object (not assignable to the
        instance type); the fix must not regress that to instance assignability.
        """
        from rewrite.python.type_utils import is_assignable_to
        source = '''
            class M:
                @classmethod
                def make(cls):
                    return cls
        '''
        cu, tmpdir, client = _parse_with_types({'m.py': source}, 'm.py')
        try:
            cls_types = self._collect_ident_types(cu, 'cls')
            assert cls_types, "no typed `cls` identifier found in parsed LST"
            assert not any(is_assignable_to('m.M', t) for t in cls_types), \
                "the classmethod `cls` is a class object, not an instance of M"
        finally:
            _cleanup_parse(tmpdir, client)


def _uv_available() -> bool:
    import shutil
    return shutil.which('uv') is not None


requires_uv = pytest.mark.skipif(
    not _uv_available(),
    reason="uv is not installed (needed to build a dependency workspace)"
)


class TestSubprocessEnvVirtualEnv:
    """Unit tests for TyTypesClient._subprocess_env explicit virtual_env handling.

    The normal CLI parse path resolves a project's third-party dependencies into
    a cached workspace venv and points ty-types at it via ``virtual_env``. An
    explicit ``virtual_env`` must win over both the running interpreter's
    ``sys.prefix`` fallback and any inherited ``VIRTUAL_ENV``.
    """

    def test_explicit_virtual_env_is_set_and_on_path(self):
        env = TyTypesClient._subprocess_env(
            base_env={'PATH': '/usr/bin'},
            virtual_env='/tmp/ws/.venv',
        )
        assert env['VIRTUAL_ENV'] == '/tmp/ws/.venv'
        bin_dir = os.path.join('/tmp/ws/.venv', 'Scripts' if os.name == 'nt' else 'bin')
        assert env['PATH'].split(os.pathsep)[0] == bin_dir

    def test_explicit_virtual_env_overrides_inherited(self):
        env = TyTypesClient._subprocess_env(
            base_env={'PATH': '/usr/bin', 'VIRTUAL_ENV': '/inherited/.venv'},
            virtual_env='/tmp/ws/.venv',
        )
        assert env['VIRTUAL_ENV'] == '/tmp/ws/.venv'

    def test_explicit_virtual_env_overrides_sys_prefix_fallback(self):
        # Even when the running interpreter looks like a venv (prefix != base),
        # an explicit virtual_env takes precedence over the sys.prefix fallback.
        env = TyTypesClient._subprocess_env(
            base_env={'PATH': '/usr/bin'},
            prefix='/some/dev/.venv',
            base_prefix='/usr',
            virtual_env='/tmp/ws/.venv',
        )
        assert env['VIRTUAL_ENV'] == '/tmp/ws/.venv'

    def test_project_venv_outranks_inherited_environments_but_not_an_explicit_one(self, tmp_path):
        venv = tmp_path / '.venv'
        venv.mkdir()
        inherited = {'PATH': '/usr/bin', 'VIRTUAL_ENV': '/inherited/.venv'}

        def subprocess_env(**kwargs):
            return TyTypesClient._subprocess_env(base_env=inherited, project_root=str(tmp_path), **kwargs)

        assert subprocess_env()['VIRTUAL_ENV'] == '/inherited/.venv'

        (venv / 'pyvenv.cfg').write_text('home = /usr/bin\n')
        assert subprocess_env(prefix='/dev/.venv', base_prefix='/usr')['VIRTUAL_ENV'] == str(venv)

        assert subprocess_env(virtual_env='/tmp/ws/.venv')['VIRTUAL_ENV'] == '/tmp/ws/.venv'

    def test_no_virtual_env_keeps_existing_sys_prefix_behavior(self):
        env = TyTypesClient._subprocess_env(
            base_env={'PATH': '/usr/bin'},
            prefix='/dev/.venv',
            base_prefix='/usr',
        )
        assert env['VIRTUAL_ENV'] == '/dev/.venv'

    def test_engine_pythonpath_is_not_inherited_on_any_path(self, tmp_path):
        # ty reads PYTHONPATH as extra search paths, so the engine's own directory would shadow a
        # wheel that shares a top-level name with one of the engine's dependencies.
        (tmp_path / '.venv').mkdir()
        (tmp_path / '.venv' / 'pyvenv.cfg').write_text('home = /usr/bin\n')
        inherited = {'PATH': '/usr/bin', 'PYTHONPATH': '/engine' + os.pathsep + '/recipes'}

        for kwargs in (
            {'virtual_env': '/tmp/ws/.venv'},
            {'project_root': str(tmp_path)},
            {'prefix': '/dev/.venv', 'base_prefix': '/usr'},
            {},
        ):
            env = TyTypesClient._subprocess_env(base_env=inherited, **kwargs)
            assert 'PYTHONPATH' not in env, kwargs
            assert env['PATH'].endswith('/usr/bin')
        assert inherited['PYTHONPATH'], 'the caller\'s environment is left alone'


class TestDependencyPathForwarding:
    """The parse RPC handlers forward the caller-supplied dependency path to
    ty-types via ``TyTypesClient(virtual_env=...)`` and do NOT provision a
    dependency environment themselves.

    Provisioning is the caller's responsibility — the CLI build step for a
    ``mod build``, or the test/template helper in-repo — and the path is handed
    to the handler explicitly as the ``dependencyPath`` request option. This
    keeps the handler a pure consumer with a single injection seam, and lets
    unit tests point ty-types at a workspace they built themselves (overriding
    the build convention) instead of relying on an in-handler auto-build.
    """

    _captured: list = []

    class _StubTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            TestDependencyPathForwarding._captured.append(virtual_env)

        def initialize(self, project_root):
            return True

        @property
        def is_available(self):
            # False so PythonTypeMapping skips real type lookups: we only care
            # which virtual_env the handler constructed the client with.
            return False

        def get_types(self, *args, **kwargs):
            return None

        def shutdown(self):
            pass

    @pytest.fixture(autouse=True)
    def _patch_client(self, monkeypatch):
        import rewrite.python.ty_client as ty_mod
        TestDependencyPathForwarding._captured = []
        monkeypatch.setattr(ty_mod, 'TyTypesClient',
                            TestDependencyPathForwarding._StubTyClient)
        yield

    def test_handle_parse_forwards_dependency_path(self, tmp_path):
        from rewrite.rpc import server
        (tmp_path / "m.py").write_text("x = 1\n")
        server.handle_parse({
            "inputs": [str(tmp_path / "m.py")],
            "relativeTo": str(tmp_path),
            "dependencyPath": "/deps/proj/.venv",
        })
        assert self._captured == ["/deps/proj/.venv"]

    def test_handle_parse_project_forwards_dependency_path(self, tmp_path):
        from rewrite.rpc import server
        (tmp_path / "m.py").write_text("x = 1\n")
        server.handle_parse_project({
            "projectPath": str(tmp_path),
            "dependencyPath": "/deps/proj/.venv",
        })
        assert self._captured == ["/deps/proj/.venv"]

    def test_handle_parse_without_dependency_path_does_not_auto_provision(self, tmp_path, monkeypatch):
        # A pyproject.toml with dependencies present must NOT trigger an
        # in-handler dependency build when no dependencyPath is forwarded.
        # Stub the workspace builder so that, if the handler ever reached for it,
        # we'd capture a non-None venv (failing the assert) — without running uv.
        import importlib
        from rewrite.rpc import server
        autows = tmp_path / "autows"
        (autows / ".venv").mkdir(parents=True)
        dw_mod = importlib.import_module("rewrite.python.template.dependency_workspace")
        monkeypatch.setattr(
            dw_mod.DependencyWorkspace,
            "get_or_create_from_pyproject",
            staticmethod(lambda content: str(autows)),
        )
        (tmp_path / "pyproject.toml").write_text(
            '[project]\nname = "x"\nversion = "0"\ndependencies = ["pydantic"]\n')
        (tmp_path / "m.py").write_text("x = 1\n")
        server.handle_parse({
            "inputs": [str(tmp_path / "m.py")],
            "relativeTo": str(tmp_path),
        })
        assert self._captured == [None]


@requires_ty_types_cli
@requires_uv
class TestExternalSupertypeResolutionInParsePath:
    """The normal parse path must resolve first-party classes' supertypes that
    come from installed third-party dependencies (e.g. ``class User(BaseModel)``
    where ``BaseModel`` is ``pydantic``), even when the interpreter running the
    parse does NOT have those dependencies installed.

    This is the CLI ``mod build`` scenario: the RPC server runs on an
    interpreter that has only ``openrewrite`` + ``ty-types`` installed (not the
    project's deps), and the project directory has no ``.venv``. The parse path
    must build a dependency workspace from the project's ``pyproject.toml`` so
    ty-types can resolve ``pydantic`` and surface ``User``'s supertype.

    NOTE: this test is only meaningful when ``pydantic`` is NOT importable in
    the test interpreter; otherwise ty-types would resolve it ambiently.
    """

    _SOURCE = dedent('''
        from pydantic import BaseModel


        class User(BaseModel):
            name: str

            def field_names(self):
                return list(self.model_fields.keys())
    ''')
    _PYPROJECT = dedent('''
        [project]
        name = "tyrepro"
        version = "0.0.0"
        requires-python = ">=3.10"
        dependencies = ["pydantic>=2.11"]
    ''')

    @pytest.fixture(autouse=True)
    def _skip_if_pydantic_ambient(self):
        try:
            import pydantic  # noqa: F401
            pytest.skip("pydantic is importable in the test interpreter; "
                        "ty-types would resolve it ambiently, masking the fix")
        except ImportError:
            pass

    def _dependency_venv(self):
        # The caller (here, the test; in production, the CLI build step) builds
        # the dependency environment and forwards its path. The handler itself
        # never provisions.
        from rewrite.python.template.dependency_workspace import DependencyWorkspace
        workspace = DependencyWorkspace.get_or_create_from_pyproject(self._PYPROJECT)
        return os.path.join(workspace, ".venv")

    def _parse_project(self, tmp_path, dependency_path):
        from rewrite.rpc import server
        proj = tmp_path / "proj"
        proj.mkdir()
        (proj / "pyproject.toml").write_text(self._PYPROJECT)
        (proj / "models.py").write_text(self._SOURCE)
        params = {
            "inputs": [str(proj / "models.py")],
            "relativeTo": str(proj),
        }
        if dependency_path is not None:
            params["dependencyPath"] = dependency_path
        ids = server.handle_parse(params)
        assert ids, "handle_parse returned no results"
        return server.local_objects[ids[0]]

    def _collect_self_types(self, cu):
        from rewrite.java.tree import Identifier
        collected = []

        class _Collector(PythonVisitor):
            def visit_identifier(self, ident: Identifier, p):
                if ident.simple_name == 'self':
                    collected.append(ident.type)
                return super().visit_identifier(ident, p)

        _Collector().visit(cu, None)
        return collected

    def test_self_receiver_is_assignable_to_basemodel(self, tmp_path):
        from rewrite.python.type_utils import is_assignable_to
        cu = self._parse_project(tmp_path, self._dependency_venv())
        self_types = self._collect_self_types(cu)
        assert self_types, "no `self` identifiers found in parsed LST"
        assert any(
            is_assignable_to("pydantic.main.BaseModel", t) for t in self_types
        ), (
            "the `self` receiver's type does not resolve as a subclass of "
            "pydantic.main.BaseModel; the first-party class supertype was not "
            "populated from the forwarded dependency environment"
        )

    def test_without_dependency_path_supertype_is_not_resolved(self, tmp_path):
        # No dependency path forwarded → the handler must not provision pydantic
        # itself, so ty-types cannot resolve the external base class and the
        # `self` receiver does not resolve as a BaseModel subclass.
        from rewrite.python.type_utils import is_assignable_to
        cu = self._parse_project(tmp_path, None)
        self_types = self._collect_self_types(cu)
        assert self_types, "no `self` identifiers found in parsed LST"
        assert not any(
            is_assignable_to("pydantic.main.BaseModel", t) for t in self_types
        ), (
            "without a forwarded dependency path the parser must not auto-provision "
            "pydantic, so the supertype must not resolve to BaseModel"
        )


@requires_ty_types_cli
@requires_uv
class TestProjectParseSupertypeAcrossFiles:
    """Multi-file project parse path, exactly as the CLI's ``mod build`` uses it.

    ``mod build`` calls ``rpc.parseProject`` -> ``handle_parse_project``, which
    parses every ``.py`` file in the project through a SINGLE shared ty-types
    session. ty's ``--serve`` session emits each type descriptor only once per
    session, so a type first seen in an earlier file (e.g. ``pydantic.BaseModel``)
    is not re-sent in a later file's ``getTypes`` response. Because the parser
    builds a fresh per-file type registry, a first-party class in any file but the
    first loses its third-party supertype, and ``self`` stops resolving as a
    ``BaseModel`` subclass.

    Two peer model files make the failure order-independent: whichever file ty
    processes second drops its base, so requiring BOTH to resolve fails regardless
    of the directory walk order. This is the gap that single-file ``handle_parse``
    tests (see ``TestExternalSupertypeResolutionInParsePath``) cannot catch,
    because a fresh session per parse never triggers the dedup.
    """

    _PYPROJECT = dedent('''
        [project]
        name = "tyrepro"
        version = "0.0.0"
        requires-python = ">=3.10"
        dependencies = ["pydantic>=2.11"]
    ''')
    _A = dedent('''
        from pydantic import BaseModel


        class A(BaseModel):
            x: int

            def fa(self):
                return self.model_fields
    ''')
    _B = dedent('''
        from pydantic import BaseModel


        class B(BaseModel):
            y: int

            def fb(self):
                return self.model_fields
    ''')

    @pytest.fixture(autouse=True)
    def _skip_if_pydantic_ambient(self):
        try:
            import pydantic  # noqa: F401
            pytest.skip("pydantic is importable in the test interpreter; "
                        "ty-types would resolve it ambiently, masking the bug")
        except ImportError:
            pass

    def _dependency_venv(self):
        from rewrite.python.template.dependency_workspace import DependencyWorkspace
        workspace = DependencyWorkspace.get_or_create_from_pyproject(self._PYPROJECT)
        return os.path.join(workspace, ".venv")

    def _self_types(self, cu):
        from rewrite.java.tree import Identifier
        collected = []

        class _Collector(PythonVisitor):
            def visit_identifier(self, ident: Identifier, p):
                if ident.simple_name == 'self':
                    collected.append(ident.type)
                return super().visit_identifier(ident, p)

        _Collector().visit(cu, None)
        return collected

    def test_supertype_resolves_in_every_file_of_a_project(self, tmp_path):
        from rewrite.rpc import server
        from rewrite.python.type_utils import is_assignable_to

        proj = tmp_path / "proj"
        proj.mkdir()
        (proj / "pyproject.toml").write_text(self._PYPROJECT)
        (proj / "a.py").write_text(self._A)
        (proj / "b.py").write_text(self._B)

        items = server.handle_parse_project({
            "projectPath": str(proj),
            "relativeTo": str(proj),
            "dependencyPath": self._dependency_venv(),
        })
        assert items, "handle_parse_project returned no results"

        by_name = {}
        for it in items:
            obj = server.resolve_local_object(it["id"])
            sp = getattr(obj, "source_path", None)
            if sp:
                by_name[os.path.basename(str(sp))] = obj

        for fname in ("a.py", "b.py"):
            cu = by_name.get(fname)
            assert cu is not None, f"{fname} missing from parse results"
            self_types = self._self_types(cu)
            assert self_types, f"no `self` identifiers found in {fname}"
            assert all(
                is_assignable_to("pydantic.main.BaseModel", t) for t in self_types
            ), (
                f"`self` in {fname} did not resolve as a pydantic.main.BaseModel "
                "subclass; the shared ty-types session dropped the supertype "
                "descriptor for a file parsed after the first"
            )

@requires_ty_types_cli
class TestClassMembers:
    """``JavaType.Class.members`` must be populated with a class's attributes
    (annotated class/instance variables), not just its methods.

    Before this, the ``classLiteral`` branch of the type mapping only emitted
    ``JavaType.Method`` for function-kind members and silently dropped every
    attribute, so attribute-rich classes (dataclasses, pydantic/ORM models)
    came back with ``getMembers()`` empty and recipes that reason about fields
    had nothing to work with.

    The class type is obtained via a method invocation's ``declaring_type``,
    which the ``classLiteral`` branch builds (and enriches with members).
    """

    def _class_type(self, source: str):
        """Parse ``source`` (whose last statement is a method call on an
        instance) and return the callee's ``declaring_type`` — the populated
        ``JavaType.Class`` — along with cleanup handles."""
        mapping, tree, tmpdir, client = _make_mapping(source)
        call = tree.body[-1].value
        result = mapping.method_invocation_type(call)
        assert result is not None and isinstance(result._declaring_type, JavaType.Class)
        return result._declaring_type, mapping, tmpdir, client

    def test_dataclass_members_populated(self):
        src = '''
            from dataclasses import dataclass


            @dataclass
            class Point:
                x: int
                y: int = 0
                label: str = "p"

                def describe(self) -> str:
                    return self.label

            Point(1).describe()
        '''
        cls, mapping, tmpdir, client = self._class_type(src)
        try:
            members = cls._members
            assert members is not None, "dataclass should expose its fields as members"
            by_name = {v._name: v for v in members}

            assert by_name['x']._type == JavaType.Primitive.Int
            assert by_name['y']._type == JavaType.Primitive.Int
            assert by_name['label']._type == JavaType.Primitive.String

            # Each member is a JavaType.Variable owned by the class.
            for v in members:
                assert isinstance(v, JavaType.Variable)
                assert v._owner is cls

            # ty emits both the declared type and the default-value literal for a
            # field; members must be de-duplicated by name.
            assert len(members) == len(by_name), \
                f"members contain duplicate names: {[v._name for v in members]}"

            # Methods must still populate (no regression).
            assert cls._methods is not None
            assert 'describe' in [m._name for m in cls._methods]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_plain_class_members_populated(self):
        src = '''
            class Config:
                count: int = 0
                name: str
                ratio: float = 1.5

                def label(self) -> str:
                    return self.name

            Config().label()
        '''
        cls, mapping, tmpdir, client = self._class_type(src)
        try:
            by_name = {v._name: v for v in (cls._members or [])}
            assert by_name['count']._type == JavaType.Primitive.Int
            assert by_name['name']._type == JavaType.Primitive.String
            # ty treats a `float` annotation as accepting `int` too, so the
            # declared type can come back as a union that includes Double.
            ratio_type = by_name['ratio']._type
            ratio_bounds = getattr(ratio_type, '_bounds', [ratio_type])
            assert JavaType.Primitive.Double in ratio_bounds

            # A function-kind member must not leak into the variables.
            assert 'label' not in by_name
            assert cls._methods is not None
            assert 'label' in [m._name for m in cls._methods]
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_each_class_attribute_is_one_method_or_member_under_its_own_name(self):
        src = '''
            from typing import Any, Callable, ParamSpec, TypeVar

            P = ParamSpec('P')
            R = TypeVar('R')

            def deco(f: Callable[P, R]) -> Callable[P, R]:
                return f

            def helper(self) -> int:
                return 1

            class V:
                def __mul__(self, o: int) -> int:
                    return o
                __rmul__ = __mul__

                @deco
                def wrapped(self) -> int:
                    return 1

                hook: Any
                hook = helper

                def go(self) -> None: ...

            V().go()
        '''
        cls, mapping, tmpdir, client = self._class_type(src)
        try:
            # `@deco` gives `wrapped` a nameless callable descriptor.
            assert sorted(m._name for m in cls._methods or []) == \
                ['__mul__', '__rmul__', 'go', 'wrapped']
            # The `Any` declaration claims the name before the function binding.
            assert [v._name for v in cls._members or []] == ['hook']
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_self_typed_member_does_not_hang(self):
        # A member whose declared type is the owning class must resolve without
        # infinitely recursing (the cycle guard already covers methods; members
        # must rely on the same mechanism).
        src = '''
            class Node:
                value: int
                next: "Node" = None

                def get(self) -> int:
                    return self.value

            Node().get()
        '''
        cls, mapping, tmpdir, client = self._class_type(src)
        try:
            by_name = {v._name: v for v in (cls._members or [])}
            assert by_name['value']._type == JavaType.Primitive.Int

            next_type = by_name['next']._type
            assert isinstance(next_type, JavaType.Class)
            assert next_type.fully_qualified_name.endswith('Node')
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    _HOOK = '''
        class Hook:
            count: int = 0
            def __init__(self) -> None:
                self.x = 1
            def __setattr__(self, k: str, v: object) -> None: ...
            @property
            def y(self) -> int: return 1
            def m(self) -> None:
                self
        h = Hook(); h.x; h.y
    '''

    @staticmethod
    def _assert_hook_fields(cls):
        by_name = {v._name: v for v in cls._members or []}
        assert sorted(by_name) == ['count', 'x', 'y']
        assert by_name['x']._type == JavaType.Primitive.Int
        assert by_name['y']._type == JavaType.Primitive.Int

    def test_properties_and_self_assigned_attributes_are_fields(self):
        mapping, tree, tmpdir, client = _make_mapping(self._HOOK)
        try:
            self._assert_hook_fields(mapping.type(tree.body[1].targets[0]))
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_self_assigned_attribute_is_a_field_whatever_its_value(self):
        src = '''
            import os
            def f() -> int: return 1
            class K: ...
            class C:
                def __init__(self) -> None:
                    self.g = f
                    self.k = K
                    self.mod = os
            c = C()
        '''
        mapping, tree, tmpdir, client = _make_mapping(src)
        try:
            cls = mapping.type(tree.body[-1].targets[0])
            assert [m._name for m in cls._methods or []] == ['__init__']
            by_name = {v._name: v._type for v in cls._members or []}
            assert by_name['g'] == JavaType.Primitive.Int
            assert by_name['k'].fully_qualified_name == 'test.K'
            assert by_name['mod'].fully_qualified_name == 'os'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_fields_are_reachable_through_self(self):
        mapping, tree, tmpdir, client = _make_mapping(self._HOOK)
        try:
            self_type = mapping.type(tree.body[0].body[-1].body[-1].value)
            assert isinstance(self_type, JavaType.GenericTypeVariable)
            self._assert_hook_fields(self_type._bounds[0])
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
class TestTypedDictMembers:
    """A ``TypedDict`` carries its declared keys in the descriptor's ``fields``;
    those must surface as ``JavaType.Class.members`` rather than being dropped.

    ty emits a ``typedDict`` descriptor (distinct from the class's
    ``classLiteral``) as the *type of a value* annotated with the TypedDict, so
    a recipe reasoning over such a value previously saw an empty shell class.
    Pydantic-core schemas (``AnySchema``, ``ListSchema``, …) are TypedDicts and
    were the prime offenders.
    """

    def _value_type(self, source: str):
        """Parse ``source`` (whose last statement is an expression whose type is
        a TypedDict) and return ``mapping.type`` for that expression."""
        mapping, tree, tmpdir, client = _make_mapping(source)
        node = tree.body[-1].value
        result = mapping.type(node)
        return result, mapping, tmpdir, client

    def test_typed_dict_fields_are_members(self):
        src = '''
            from typing import TypedDict


            class Movie(TypedDict):
                name: str
                year: int

            movie: Movie = {"name": "x", "year": 2020}
            movie
        '''
        cls, mapping, tmpdir, client = self._value_type(src)
        try:
            assert isinstance(cls, JavaType.Class)
            assert not isinstance(cls, JavaType.ShallowClass), \
                "a TypedDict gets members filled in, so it must be a full Class"
            assert cls.fully_qualified_name.endswith('Movie')
            by_name = {v._name: v for v in (cls._members or [])}
            assert by_name['name']._type == JavaType.Primitive.String
            assert by_name['year']._type == JavaType.Primitive.Int

            # Each member is a JavaType.Variable owned by the class.
            for v in cls._members:
                assert isinstance(v, JavaType.Variable)
                assert v._owner is cls
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_self_referential_typed_dict_does_not_hang(self):
        # ty emits a TypedDict field whose type is the same TypedDict (the
        # field's typeId points back at the owning descriptor). Resolving the
        # member must lean on the shared `_resolve_type` cycle guard rather than
        # recursing forever.
        src = '''
            from typing import TypedDict


            class Tree(TypedDict):
                label: str
                child: "Tree"

            t: Tree = {"label": "root", "child": {}}
            t
        '''
        cls, mapping, tmpdir, client = self._value_type(src)
        try:
            assert isinstance(cls, JavaType.Class)
            by_name = {v._name: v for v in (cls._members or [])}
            assert by_name['label']._type == JavaType.Primitive.String

            child_type = by_name['child']._type
            assert isinstance(child_type, JavaType.Class)
            assert child_type.fully_qualified_name.endswith('Tree')
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


@requires_ty_types_cli
@requires_uv
class TestPydanticModelMembers:
    """A ``pydantic.BaseModel`` subclass must expose its annotated fields as
    ``JavaType.Class.members``, resolved through a forwarded dependency
    environment (the CLI ``mod build`` scenario). Mirrors the supertype-
    resolution setup in ``TestExternalSupertypeResolutionInParsePath``.
    """

    _SOURCE = dedent('''
        from pydantic import BaseModel


        class User(BaseModel):
            name: str
            age: int = 0

            def greeting(self) -> str:
                return self.name
    ''')
    _PYPROJECT = dedent('''
        [project]
        name = "tyrepro"
        version = "0.0.0"
        requires-python = ">=3.10"
        dependencies = ["pydantic>=2.11"]
    ''')

    @pytest.fixture(autouse=True)
    def _skip_if_pydantic_ambient(self):
        try:
            import pydantic  # noqa: F401
            pytest.skip("pydantic is importable in the test interpreter; "
                        "ty-types would resolve it ambiently")
        except ImportError:
            pass

    def _dependency_venv(self):
        from rewrite.python.template.dependency_workspace import DependencyWorkspace
        workspace = DependencyWorkspace.get_or_create_from_pyproject(self._PYPROJECT)
        return os.path.join(workspace, ".venv")

    def _user_class_type(self, tmp_path):
        from rewrite.rpc import server
        proj = tmp_path / "proj"
        proj.mkdir()
        (proj / "pyproject.toml").write_text(self._PYPROJECT)
        (proj / "models.py").write_text(self._SOURCE)
        ids = server.handle_parse({
            "inputs": [str(proj / "models.py")],
            "relativeTo": str(proj),
            "dependencyPath": self._dependency_venv(),
        })
        assert ids, "handle_parse returned no results"
        cu = server.local_objects[ids[0]]

        cls = _collect_class_declarations(cu)['User'].type
        assert isinstance(cls, JavaType.Class), \
            f"User class type not resolved: {cls!r}"
        return cls

    def test_pydantic_fields_are_members(self, tmp_path):
        cls = self._user_class_type(tmp_path)
        by_name = {v._name: v for v in (cls._members or [])}
        assert 'name' in by_name, \
            f"pydantic field `name` missing from members: {sorted(by_name)}"
        assert by_name['name']._type == JavaType.Primitive.String
        assert by_name['age']._type == JavaType.Primitive.Int
        for v in cls._members:
            assert isinstance(v, JavaType.Variable)
            assert v._owner is cls

        # Methods still populate.
        assert cls._methods is not None
        assert 'greeting' in [m._name for m in cls._methods]


def _first_import(cu):
    """The first import name a compilation unit binds."""
    from rewrite.python.tree import MultiImport
    stmt = cu.statements[0]
    return stmt.names[0] if isinstance(stmt, MultiImport) else stmt


@requires_ty_types_cli
class TestSymbolIdentityAcrossImportForms:
    """A function's identity is its declaring type's FQN plus its name, the module ty
    defines it in — the same pair however the source spelled the import, as a class's
    own FQN already is."""

    def _assert_names(self, source, owner, name):
        cu, tmpdir, client = _parse_with_types({'m.py': source})
        try:
            call = cu.statements[1]
            assert (call.method_type.declaring_type.fully_qualified_name,
                    call.method_type.name) == (owner, name)
            qualid_type = _first_import(cu).qualid.type
            if isinstance(qualid_type, JavaType.Method):
                assert (qualid_type.declaring_type.fully_qualified_name,
                        qualid_type.name) == (owner, name)
        finally:
            _cleanup_parse(tmpdir, client)

    # `asyncio` re-exports the `sleep` that `asyncio.tasks` defines, written through
    # the facade, through the defining module, as an attribute of the package, and
    # under a name of the file's own choosing.
    @pytest.mark.parametrize('source', [
        'from asyncio import sleep\nsleep(1)\n',
        'from asyncio.tasks import sleep\nsleep(1)\n',
        'import asyncio\nasyncio.sleep(1)\n',
        'from asyncio import sleep as nap\nnap(1)\n',
    ], ids=['through-facade', 'through-definer', 'as-attribute', 'under-an-alias'])
    def test_a_reexported_function_has_one_identity(self, source):
        self._assert_names(source, 'asyncio.tasks', 'sleep')

    def test_a_platform_module_is_named_by_its_portable_alias(self):
        self._assert_names('from posixpath import join\njoin("a", "b")\n', 'os.path', 'join')

    @pytest.mark.parametrize('member', [
        'def bar():\n    return 1\n',
        'def factory():\n    def d():\n        return 1\n    return d\n\n\nbar = factory()\n',
    ], ids=['typed', 'untyped'])
    @pytest.mark.parametrize('source', [
        'import pkg.api\npkg.api.baz()\n',
        'from pkg.api import baz\nbaz()\n',
    ], ids=['as-attribute', 'through-facade'])
    def test_a_reexported_module_member_names_the_definition(self, member, source):
        cu, tmpdir, client = _parse_with_types({
            'pkg/__init__.py': '',
            'pkg/_impl.py': member,
            'pkg/api.py': 'from pkg._impl import bar as baz\n',
            'm.py': source,
        })
        try:
            method_type = cu.statements[1].method_type
            assert (method_type.declaring_type.fully_qualified_name,
                    method_type.name) == ('pkg._impl', 'bar')
        finally:
            _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestSymbolTheStubsDoNotDeclare:
    """A symbol no stub declares is named by the import that binds it — reached through
    a from-import, or through a receiver whose own import names the module."""

    LIB = 'def present():\n    return 1\n'

    def _call_names(self, source, call_index=1):
        cu, tmpdir, client = _parse_with_types({'lib.py': self.LIB, 'm.py': source})
        try:
            method_type = cu.statements[call_index].method_type
            declaring_type = method_type.declaring_type
            return (getattr(declaring_type, 'fully_qualified_name', None), method_type.name)
        finally:
            _cleanup_parse(tmpdir, client)

    @pytest.mark.parametrize('source', [
        'import lib\nlib.gone()\n',
        'from lib import gone\ngone()\n',
        'from lib import gone as g\ng()\n',
    ], ids=['as-attribute', 'through-from-import', 'under-an-alias'])
    def test_an_undeclared_symbol_has_one_identity(self, source):
        assert self._call_names(source) == ('lib', 'gone')

    def _call_owners(self, source):
        cu, tmpdir, client = _parse_with_types({'lib.py': self.LIB, 'm.py': source})
        try:
            return [getattr(c.method_type.declaring_type, 'fully_qualified_name', None)
                    for c in _collect_method_invocations(cu)]
        finally:
            _cleanup_parse(tmpdir, client)

    def test_a_name_another_scope_binds_keeps_its_import_here(self):
        assert self._call_owners(
            'from lib import gone\ngone()\n'
            'class C:\n    def gone(self):\n        pass\n    def m(self):\n        gone()\n'
            'def f(gone=None):\n    pass\n') == ['lib', 'lib'], \
            'a class body is not visible to its methods, and a parameter only to its function'
        assert self._call_owners(
            'from lib import gone as g\ng()\nclass C:\n    def g(self):\n        pass\n') == ['lib']

        assert self._call_owners(
            'from lib import gone\ngone()\ndef f():\n    global gone\n    return gone\n') == ['lib'], \
            'a global declaration binds nothing until something assigns it'

    def test_a_name_an_enclosing_scope_binds_is_not_attributed(self):
        assert self._call_owners(
            'from lib import gone\n'
            'def f(gone):\n    def inner():\n        gone()\n'
            'class C:\n    gone = None\n    gone()\n') == [None, None]
        assert self._call_owners(
            'from lib import gone\ngone()\ndef f():\n    global gone\n    gone = None\n') == [None], \
            'a global declaration binds at module scope'

        assert self._call_owners(
            'from lib import gone\ngone()\ndef f(a=(gone := 1)):\n    pass\n') == [None], \
            'a default is evaluated in the scope around its function'
        assert self._call_owners(
            'from lib import gone\nclass C[gone]:\n    def m(self):\n        gone()\n') == [None], \
            "a class's type parameters reach its methods"

    def test_an_import_in_a_function_does_not_bind_at_module_scope(self):
        owner, _ = self._call_names('def g():\n    from lib import gone\ngone()\n')
        assert owner is None, 'a function-scope import binds only inside that function'

    @pytest.mark.parametrize('source', [
        'import sys\nif sys.version_info < (3, 11):\n    from lib import gone\ngone()\n',
        'import sys\nif sys.platform == "linux":\n    if sys.version_info < (3, 11):\n'
        '        from lib import gone\ngone()\n',
    ], ids=['guarded', 'nested-guards'])
    def test_an_import_under_an_unconditional_if_binds_at_module_scope(self, source):
        assert self._call_names(source, -1) == ('lib', 'gone')

    def test_an_import_with_an_else_branch_is_not_attributed(self):
        owner, _ = self._call_names(
            'import sys\nif sys.version_info < (3, 11):\n    from lib import gone\n'
            'else:\n    from lib import present\ngone()\n', -1)
        assert owner is None, 'the branches are alternatives, so neither one binds'

    def test_an_import_in_a_try_is_not_attributed(self):
        owner, _ = self._call_names(
            'try:\n    from lib import gone\nexcept ImportError:\n    pass\ngone()\n', -1)
        assert owner is None, 'a `try` body is not one of the scopes this reads'

    def test_a_receiver_names_the_module_its_import_binds(self):
        cu, tmpdir, client = _parse_with_types(
            {'m.py': 'import nosuchmod\nimport nosuch.pkg as np\n'
                     'nosuchmod.gone()\nnp.sub.gone()\n'})
        try:
            owners = [c.method_type.declaring_type.fully_qualified_name
                      for c in _collect_method_invocations(cu)]
            assert owners == ['nosuchmod', 'nosuch.pkg.sub'], \
                'a receiver names the module its import binds, not the chain it spells'
        finally:
            _cleanup_parse(tmpdir, client)


@requires_ty_types_cli
class TestImportNameAttribution:
    """Each import name's qualid carries the type of the symbol it binds."""

    def _qualid_type(self, src):
        cu, tmpdir, client = _parse_with_types({'m.py': src})
        try:
            return _first_import(cu).qualid.type
        finally:
            _cleanup_parse(tmpdir, client)

    def test_reexported_function(self):
        t = self._qualid_type('from os.path import join\n')
        assert isinstance(t, JavaType.Method), f"expected Method, got {t!r}"
        assert t.name == 'join'
        assert t.declaring_type.fully_qualified_name == 'os.path'

    def test_reexported_function_with_alias(self):
        t = self._qualid_type('from os.path import join as j\n')
        assert isinstance(t, JavaType.Method), f"expected Method, got {t!r}"
        assert t.name == 'join'
        assert t.declaring_type.fully_qualified_name == 'os.path'

    def test_import_and_call_name_the_same_module(self):
        from rewrite.python.import_utils import get_canonical_fqn
        cu, tmpdir, client = _parse_with_types(
            {'m.py': 'from os.path import join\nx = join("/tmp", "f")\n'})
        try:
            imp = _first_import(cu)
            call = cu.statements[1].assignment
            assert imp.qualid.name.type.declaring_type.fully_qualified_name == \
                call.method_type.declaring_type.fully_qualified_name == 'os.path'
            assert get_canonical_fqn(imp) == 'os.path.join'
        finally:
            _cleanup_parse(tmpdir, client)

    def test_reexported_class(self):
        t = self._qualid_type('from collections.abc import Iterable\n')
        assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
        assert t.fully_qualified_name == 'typing.Iterable'

    def test_plain_module_import(self):
        t = self._qualid_type('import os\n')
        assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
        assert t.fully_qualified_name == 'os'

    def test_plain_dotted_module_import(self):
        # ty types the Alias binding as just the root package `os`
        t = self._qualid_type('import os.path\n')
        assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
        assert t.fully_qualified_name == 'os.path'

    def test_plain_dotted_module_import_with_alias(self):
        t = self._qualid_type('import os.path as osp\n')
        assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
        assert t.fully_qualified_name == 'os.path'

    def test_from_import_of_module(self):
        t = self._qualid_type('from os import path\n')
        assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
        assert t.fully_qualified_name == 'os.path'

    def test_unresolvable_import_stays_untyped(self):
        t = self._qualid_type('from nonexistent_module_xyz import something\n')
        assert t is None or isinstance(t, JavaType.Unknown)


@dataclass(frozen=True)
class FqnCase:
    """One row of the descriptor→FQN contract. ``source``'s last statement is a
    bare expression; the type attributed to it must be keyed by ``expected``.
    ``type_parameters``, when set, additionally pins the resolved generic
    arguments.
    """
    id: str
    kind: str
    source: str
    expected: str
    type_parameters: Optional[Tuple[object, ...]] = None


# The fully-qualified name each ty descriptor kind must map to. `test.py` is the
# module under test, so locally-defined types are rooted at `test`; `builtins` is
# stripped. The Java port at
# core/serialization/.../v3/type/python/PythonTypeMapping.java in moderne-cli
# must agree row for row — see TestDescriptorFqnContract for why.
_FQN_CASES = (
    FqnCase(
        id='class_literal',
        kind='classLiteral',
        source='''
            class C:
                pass

            C
        ''',
        expected='test.C',
    ),
    FqnCase(
        id='instance',
        kind='instance',
        source='''
            class C:
                pass

            c = C()
            c
        ''',
        expected='test.C',
    ),
    FqnCase(
        id='builtin_instance',
        kind='instance (builtins)',
        source='''
            xs = [1]
            xs
        ''',
        expected='list',
        type_parameters=(JavaType.Primitive.Int,),
    ),
    FqnCase(
        id='tuple_elements',
        kind='instance (tupleElements)',
        # `tuple` has one generic slot, so `typeArgs` collapses this to
        # `tuple[int | str]`; only `tupleElements` keeps the positions apart.
        source='''
            t: tuple[int, str] = (1, "a")
            t
        ''',
        expected='tuple',
        type_parameters=(JavaType.Primitive.Int, JavaType.Primitive.String),
    ),
    FqnCase(
        id='known_instance_functools_partial',
        kind='knownInstance',
        source='''
            import functools

            p = functools.partial(len)
            p
        ''',
        expected='functools.partial',
    ),
    FqnCase(
        id='known_instance_range',
        kind='knownInstance',
        source='''
            r = range(3)
            r
        ''',
        expected='range',
    ),
    FqnCase(
        id='known_instance_method_wrapper',
        kind='knownInstance',
        # Wrapping a callable instance rather than a function makes this a
        # MethodWrapper. The call expression is the wrapper; a class attribute
        # holding it reads back as `Caller`, which the descriptor protocol unwraps.
        source='''
            class Caller:
                def __call__(self, x: int) -> str:
                    return ""

            staticmethod(Caller())
        ''',
        expected='staticmethod',
    ),
    FqnCase(
        id='special_form',
        kind='specialForm',
        # ty emits specialForm names qualified, so the descriptor's `name` is the FQN.
        source='''
            import typing

            typing.Protocol
        ''',
        expected='typing.Protocol',
    ),
    FqnCase(
        id='enum_member',
        kind='enumLiteral',
        source='''
            from enum import Enum


            class Color(Enum):
                RED = 1
                GREEN = 2

            Color.RED
        ''',
        expected='test.Color',
    ),
    FqnCase(
        id='typed_dict',
        kind='typedDict',
        source='''
            from typing import TypedDict


            class Movie(TypedDict):
                name: str

            m: Movie = {"name": "x"}
            m
        ''',
        expected='test.Movie',
    ),
    FqnCase(
        id='new_type',
        kind='newType',
        source='''
            from typing import NewType

            UserId = NewType("UserId", int)
            u = UserId(1)
            u
        ''',
        expected='test.UserId',
    ),
    FqnCase(
        id='nested_class_instance',
        kind='instance (nested)',
        source='''
            class Outer:
                class Inner:
                    pass

            o = Outer.Inner()
            o
        ''',
        expected='test.Outer.Inner',
    ),
)


def _fqn(java_type) -> Optional[str]:
    """The name a resolved type is keyed by, unwrapping a Parameterized to its raw
    type (``list[int]`` is keyed by ``list``)."""
    if isinstance(java_type, JavaType.Parameterized):
        java_type = java_type._type
    return (java_type.fully_qualified_name
            if isinstance(java_type, JavaType.FullyQualified)
            and not isinstance(java_type, JavaType.Unknown) else None)


def _fqn_params(case: FqnCase):
    return pytest.param(case, id=case.id)


@requires_ty_types_cli
class TestDescriptorFqnContract:
    """The FQN each ty descriptor kind maps to, stated as a table. A dependency
    type table resolves only when its entries carry the FQNs attribution mints at
    parse time: an unqualified name fails to resolve and collides with its
    namesakes.
    """

    @pytest.mark.parametrize('case', [_fqn_params(c) for c in _FQN_CASES])
    def test_descriptor_maps_to_fqn(self, case: FqnCase):
        mapping, tree, tmpdir, client = _make_mapping(case.source)
        try:
            resolved = mapping.type(tree.body[-1].value)
            assert _fqn(resolved) == case.expected, \
                f"{case.kind} mapped to {_fqn(resolved)!r}"
            if case.type_parameters is not None:
                assert isinstance(resolved, JavaType.Parameterized)
                assert tuple(resolved._type_parameters) == case.type_parameters
        finally:
            _cleanup_mapping(mapping, tmpdir, client)

    def test_same_named_typed_dicts_in_different_modules_stay_distinct(self):
        source = '''
            from typing import TypedDict

            from other import Movie as OtherMovie


            class Movie(TypedDict):
                name: str

            here: Movie = {"name": "x"}
            there: OtherMovie = {"title": "y"}
        '''
        other = '''
            from typing import TypedDict


            class Movie(TypedDict):
                title: str
        '''
        mapping, tree, tmpdir, client = _make_mapping(source, {'other.py': other})
        try:
            here = mapping.type(tree.body[-2].target)
            there = mapping.type(tree.body[-1].target)
            assert _fqn(here) != _fqn(there), \
                f"both TypedDicts collapsed onto {_fqn(here)!r}"
            assert _fqn(here) == 'test.Movie'
            assert _fqn(there) == 'other.Movie'
        finally:
            _cleanup_mapping(mapping, tmpdir, client)


class TestQualifiedNameForwardCompatibility:
    """Descriptor-level coverage of ``_class_fqn`` and the declaring-type path,
    driven from hand-built descriptors so each shape is pinned independently of
    what a given ty-types build emits.
    """

    @staticmethod
    def _resolve(descriptor, type_id=400):
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[type_id] = descriptor
        return mapping, mapping._resolve_type(type_id)

    def test_nested_class_literal_uses_qualified_name(self):
        _, result = self._resolve({
            'kind': 'classLiteral', 'className': 'Inner', 'moduleName': 'a.b',
            'qualifiedName': 'a.b.Outer.Inner',
        })
        assert _fqn(result) == 'a.b.Outer.Inner'

    def test_class_literal_falls_back_to_module_name(self):
        _, result = self._resolve({
            'kind': 'classLiteral', 'className': 'Inner', 'moduleName': 'a.b',
        })
        assert _fqn(result) == 'a.b.Inner'

    def test_nested_instance_uses_qualified_name(self):
        mapping, result = self._resolve({
            'kind': 'instance', 'className': 'Inner', 'moduleName': 'a.b',
            'qualifiedName': 'a.b.Outer.Inner',
        })
        assert _fqn(result) == 'a.b.Outer.Inner'
        # An invocation binds only when the declaring path agrees.
        assert _fqn(mapping._resolve_declaring_type(400)) == 'a.b.Outer.Inner'

    def test_builtins_stays_unqualified(self):
        _, result = self._resolve({
            'kind': 'instance', 'className': 'list', 'moduleName': 'builtins',
            'qualifiedName': 'builtins.list',
        })
        assert _fqn(result) == 'list'

    def test_typed_dict_uses_qualified_name(self):
        mapping, result = self._resolve({
            'kind': 'typedDict', 'name': 'Movie', 'qualifiedName': 'a.Movie',
            'fields': [],
        })
        assert _fqn(result) == 'a.Movie'
        # An invocation binds only when the declaring path agrees.
        assert _fqn(mapping._resolve_declaring_type(400)) == 'a.Movie'

    def test_method_qualified_name_reduces_to_its_owning_class(self):
        # A boundMethod's `qualifiedName` names the method; a declaring type is the
        # class, so taking it verbatim would stop MethodMatcher binding anything.
        mapping = PythonTypeMapping("", file_path=None)
        desc = {'kind': 'boundMethod', 'className': 'C', 'moduleName': 'a',
                'name': 'm', 'qualifiedName': 'a.C.m'}
        assert _fqn(mapping._class_reference(desc)) == 'a.C'
        assert _fqn(mapping._get_declaration_declaring_type(desc)) == 'a.C'

    def test_member_named_after_its_own_class_keeps_the_class(self):
        # `class Color(Enum): Color = 1` is legal, so a suffix match alone would
        # strip the class segment and leave the module.
        mapping = PythonTypeMapping("", file_path=None)
        assert mapping._class_fqn({
            'kind': 'enumLiteral', 'className': 'Color', 'memberName': 'Color',
            'qualifiedName': 'a.Color'}) != 'a'

    def test_absent_name_yields_no_fqn(self):
        mapping = PythonTypeMapping("", file_path=None)
        assert mapping._class_fqn({'kind': 'newType', 'name': None,
                                   'moduleName': 'a'}, 'name') == ''

    def test_class_mid_resolution_is_not_named_by_its_placeholder(self):
        # A cycle placeholder has no name yet, so the descriptor's own FQN is better.
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {'kind': 'classLiteral', 'className': 'C',
                                     'moduleName': 'a'}
        mapping._type_registry[2] = {'kind': 'instance', 'className': 'C',
                                     'moduleName': 'a', 'classId': 1}
        mapping._resolving_type_ids.add(1)
        assert _fqn(mapping._class_reference(mapping._type_registry[2])) == 'a.C'

    def test_value_and_declaring_agree_when_only_the_class_is_qualified(self):
        # ty may qualify classLiteral before instance. An explicit classId names the
        # class outright, so both paths must take its FQN rather than the instance's.
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {
            'kind': 'classLiteral', 'className': 'Inner', 'moduleName': 'a.b',
            'qualifiedName': 'a.b.Outer.Inner'}
        mapping._type_registry[2] = {
            'kind': 'instance', 'className': 'Inner', 'moduleName': 'a.b', 'classId': 1}
        assert _fqn(mapping._resolve_type(2)) == 'a.b.Outer.Inner'
        assert _fqn(mapping._resolve_declaring_type(2)) == 'a.b.Outer.Inner'

    def test_same_name_in_another_module_is_not_borrowed_from_the_index(self):
        # The classLiteral index is keyed by simple name, so without a classId it can
        # offer an unrelated module's class; only an FQN match may be taken.
        mapping = PythonTypeMapping("", file_path=None)
        mapping._type_registry[1] = {
            'kind': 'classLiteral', 'className': 'Inner', 'moduleName': 'a.b',
            'qualifiedName': 'a.b.Outer.Inner'}
        mapping._class_literal_index['Inner'] = 1
        mapping._type_registry[2] = {
            'kind': 'instance', 'className': 'Inner', 'moduleName': 'z',
            'qualifiedName': 'z.Inner'}
        assert _fqn(mapping._resolve_type(2)) == 'z.Inner'
        assert _fqn(mapping._resolve_declaring_type(2)) == 'z.Inner'

    def test_member_qualified_enum_name_resolves_to_the_class(self):
        # Holds under either reading of `qualifiedName` on a member descriptor.
        _, result = self._resolve({
            'kind': 'enumLiteral', 'className': 'Color', 'memberName': 'RED',
            'qualifiedName': 'a.Color.RED',
        })
        assert _fqn(result) == 'a.Color'

    def test_new_type_uses_qualified_name(self):
        mapping, result = self._resolve({
            'kind': 'newType', 'name': 'UserId', 'qualifiedName': 'a.UserId',
        })
        assert _fqn(result) == 'a.UserId'
        # An invocation binds only when the declaring path agrees.
        assert _fqn(mapping._resolve_declaring_type(400)) == 'a.UserId'

    def test_enum_literal_uses_qualified_name(self):
        _, result = self._resolve({
            'kind': 'enumLiteral', 'className': 'Color', 'memberName': 'RED',
            'qualifiedName': 'a.Color',
        })
        assert _fqn(result) == 'a.Color'
        assert result._kind == JavaType.FullyQualified.Kind.Enum

    def test_enum_complement_uses_module_name(self):
        # enumComplement carries moduleName, so the fallback qualifies it — this
        # row holds whether or not the descriptor gains `qualifiedName`.
        _, result = self._resolve({
            'kind': 'enumComplement', 'className': 'Color', 'moduleName': 'a',
            'excludedNames': ['RED'],
        })
        assert _fqn(result) == 'a.Color'
        assert result._kind == JavaType.FullyQualified.Kind.Enum

    def test_type_alias_fallback_uses_qualified_name(self):
        _, result = self._resolve({
            'kind': 'typeAlias', 'name': 'Alias', 'qualifiedName': 'a.Alias',
        })
        assert _fqn(result) == 'a.Alias'



@requires_ty_types_cli
class TestDecoratorAttribution:
    """A decorator's annotation type names the function or class it applies, under the
    module the source imported it from — not the type applying it returns."""

    DECORATORS = """
        def wrap(fn):
            return fn


        def factory(*methods):
            def decorator(fn):
                return fn
            return decorator


        require = factory("GET")


        class Registered:
            def __init__(self, cls):
                self.cls = cls
    """

    def _decorator_type(self, src):
        cu, tmpdir, client = _parse_with_types({'deco.py': self.DECORATORS, 'm.py': src})
        try:
            return cu.statements[-1].leading_annotations[0].annotation_type.type
        finally:
            _cleanup_parse(tmpdir, client)

    def _assert_named(self, src, fqn):
        t = self._decorator_type(src)
        assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
        assert t.fully_qualified_name == fqn

    def test_function_decorator(self):
        self._assert_named('from deco import wrap\n\n@wrap\ndef f():\n    pass\n', 'deco.wrap')

    def test_decorator_factory_call_names_the_factory(self):
        self._assert_named("from deco import factory\n\n@factory('GET')\ndef f():\n    pass\n",
                           'deco.factory')

    def test_aliased_decorator_names_the_symbol_imported(self):
        self._assert_named('from deco import wrap as w\n\n@w\ndef f():\n    pass\n', 'deco.wrap')

    def test_dotted_decorator(self):
        self._assert_named('import deco\n\n@deco.wrap\ndef f():\n    pass\n', 'deco.wrap')

    def test_class_decorator_keeps_its_class_type(self):
        self._assert_named('from deco import Registered\n\n@Registered\nclass C:\n    pass\n',
                           'deco.Registered')

    def test_decorator_an_untyped_factory_produced(self):
        # ty has no type for `require` at all; the import binding is what names it
        self._assert_named('from deco import require\n\n@require\ndef f():\n    pass\n',
                           'deco.require')

    def test_decorator_on_class_from_untyped_factory(self):
        self._assert_named('from deco import require\n\n@require\nclass C:\n    pass\n',
                           'deco.require')

    def test_rebound_name_is_not_attributed_from_its_import(self):
        t = self._decorator_type(
            'from deco import require\n\nrequire = None\n\n@require\ndef f():\n    pass\n')
        assert not (isinstance(t, JavaType.Class) and
                    t.fully_qualified_name == 'deco.require'), f"falsely attributed {t!r}"

    # A package re-exporting from a private module, the shape pytest and click have.
    # `require` is what an untyped factory produced, so ty has no type for it.
    PACKAGE = {
        'pkg/__init__.py': '',
        'pkg/_impl.py': 'def tag(fn):\n    return fn\n\n\n'
                        'def factory(m):\n    def d(fn):\n        return fn\n    return d\n\n\n'
                        'require = factory("GET")\n',
        'pkg/api.py': 'from pkg._impl import tag, require\n',
    }

    def _assert_named_in_package(self, src, fqn):
        cu, tmpdir, client = _parse_with_types({**self.PACKAGE, 'm.py': src})
        try:
            t = cu.statements[-1].leading_annotations[0].annotation_type.type
            assert isinstance(t, JavaType.Class), f"expected Class, got {t!r}"
            assert t.fully_qualified_name == fqn
        finally:
            _cleanup_parse(tmpdir, client)

    def test_dotted_decorator_types_the_identifier_too(self):
        cu, tmpdir, client = _parse_with_types(
            {'deco.py': self.DECORATORS, 'm.py': 'import deco\n\n@deco.wrap\ndef f():\n    pass\n'})
        try:
            at = cu.statements[-1].leading_annotations[0].annotation_type
            assert at.type.fully_qualified_name == 'deco.wrap'
            assert at.name.type is at.type
        finally:
            _cleanup_parse(tmpdir, client)

    def test_decorator_the_file_defines_itself(self):
        self._assert_named('def wrap(fn):\n    return fn\n\n@wrap\ndef f():\n    pass\n', 'm.wrap')

    def test_decorator_names_the_module_defining_it(self):
        self._assert_named_in_package(
            'import pkg.api\n\n@pkg.api.tag\ndef f():\n    pass\n', 'pkg._impl.tag')

        self._assert_named_in_package(
            'from pkg.api import tag\n\n@tag\ndef f():\n    pass\n', 'pkg._impl.tag')

    def test_an_untyped_decorator_names_the_module_defining_it(self):
        self._assert_named_in_package(
            'import pkg\nimport pkg.api\n\n@pkg.api.require\ndef f():\n    pass\n',
            'pkg._impl.require')

        # A star import spells no name at all, so only the binding can name what it binds.
        self._assert_named_in_package(
            'from pkg.api import *\n\n@require\ndef f():\n    pass\n', 'pkg._impl.require')


class TestSessionTypeFallback:
    """A file's registry reads the ty session's descriptors without copying them in."""

    def test_a_files_own_descriptor_comes_first_then_the_sessions(self):
        session = {1: {'kind': 'instance', 'className': 'int'},
                   2: {'kind': 'instance', 'className': 'str'}}
        registry = _WithFallback(session)
        registry[2] = {'kind': 'instance', 'className': 'bytes'}

        assert registry.get(1) is session[1]
        assert registry.get(2) == {'kind': 'instance', 'className': 'bytes'}
        assert registry.get(3) is None
        assert registry.get(3, {}) == {}
        # Iterating and membership see only the file's own descriptors.
        assert list(registry) == [2]
        assert 1 not in registry


@requires_ty_types_cli
class TestCallsOnProjectInstances:
    """A call on an instance of a class the project defines is owned by that class,
    named after the module defining it, however the instance was reached."""

    PACKAGE = {
        'acme/__init__.py': 'from acme._client import Client\n',
        'acme/_client.py': '''
            class Transport:
                def send(self, data: bytes) -> int:
                    return len(data)


            class Client:
                def __init__(self) -> None:
                    self.transport = Transport()

                def get(self, url: str) -> str:
                    return url

                def fetch(self, data: bytes) -> int:
                    return self.transport.send(data)
            ''',
    }

    def _method_types(self, main_filename='m.py', src=None):
        files = {**self.PACKAGE, 'm.py': src} if src is not None else self.PACKAGE
        cu, tmpdir, client = _parse_with_types(files, main_filename)
        try:
            return [(mi.name.simple_name, mi.method_type) for mi in _collect_method_invocations(cu)]
        finally:
            _cleanup_parse(tmpdir, client)

    @staticmethod
    def _owner(method_types, name):
        [method_type] = [t for n, t in method_types if n == name]
        return method_type.declaring_type.fully_qualified_name

    def test_a_call_on_a_locally_constructed_instance(self):
        method_types = self._method_types(src='''
            from acme._client import Client


            def run():
                client = Client()
                return client.get("/")
            ''')
        [get] = [t for n, t in method_types if n == 'get']
        assert get.declaring_type.fully_qualified_name == 'acme._client.Client'
        assert get.return_type == JavaType.Primitive.String

    def test_a_call_on_an_attribute_of_self(self):
        assert self._owner(self._method_types('acme/_client.py'), 'send') == 'acme._client.Transport'

    @pytest.mark.parametrize('src', [
        'from acme import Client\n\nClient().get("/")\n',
        'import acme\n\nacme.Client().get("/")\n',
        'from acme import Client\n\nc = Client()\nc.get("/")\n',
    ], ids=['from-import', 'module-attribute', 'assigned'])
    def test_a_call_through_a_reexported_import_names_the_defining_module(self, src):
        assert self._owner(self._method_types(src=src), 'get') == 'acme._client.Client'

    def test_a_receiver_ty_only_partly_knows_is_owned_by_the_member_it_knows(self):
        method_types = self._method_types(src='''
            from acme import Client


            def run(payload):
                (payload or Client()).get("/")
                (payload or "x").upper()
            ''')
        assert self._owner(method_types, 'get') == 'acme._client.Client'
        assert self._owner(method_types, 'upper') == 'str'

    def test_a_member_none_of_a_partly_known_receivers_types_declare_stays_unknown(self):
        method_types = self._method_types(src='''
            def run(payload):
                (payload or "x").decode()
                (payload or {}).nosuch()
            ''')
        assert [n for n, _ in method_types] == ['decode', 'nosuch']
        assert all(isinstance(t.declaring_type, JavaType.Unknown) for _, t in method_types)

    def test_a_member_no_type_declares_on_an_optional_receiver_is_owned_as_on_the_type(self):
        method_types = self._method_types(src='''
            from acme import Client


            def run(client: Client | None, plain: Client):
                client.removed()
                plain.removed()
            ''')
        assert [t.declaring_type.fully_qualified_name for _, t in method_types] == [
            'acme._client.Client', 'acme._client.Client']

    def test_a_class_ty_only_partly_knows_owns_a_call_through_it(self):
        method_types = self._method_types(src='''
            from acme import Client


            def run(fallback, flag):
                owner = fallback if flag else Client
                owner.get(Client(), "/")
            ''')
        assert self._owner(method_types, 'get') == 'acme._client.Client'

    def test_an_unknown_receiver_is_not_named_after_its_spelling(self):
        method_types = self._method_types(src='def run(obj):\n    obj.options.get("x")\n')
        [(_, get)] = method_types
        assert isinstance(get.declaring_type, JavaType.Unknown)
