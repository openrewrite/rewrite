"""Tests for the DependencyTypes RPC handler (a pip dependency's exported types).

Mirrors the JavaScript package-exported-types test: enumerate a dependency's own
public types into JavaType and confirm the classes come out with populated methods
(the gap the normal parse-time mapping path leaves empty). The enumeration tests
require the ty-types CLI; the coordinate-resolution helpers are unit-tested
without it.
"""
import os
import shutil
import sys
import tempfile
from pathlib import Path

import pytest

from rewrite.java import JavaType
from rewrite.python.ty_client import TyTypesClient
from rewrite.rpc.receive_queue import RpcReceiveQueue
from rewrite.rpc.server import (
    _artifact_files,
    _dist_info_dir,
    _enumerate_artifact,
    _resolve_dist_artifacts,
    _richness,
    _typeshed_stdlib_dir,
    _write_stdlib_ty_config,
    handle_dependency_types,
)


def _ty_types_cli_available() -> bool:
    try:
        from ty_types.__main__ import find_ty_types_bin  # noqa: F401
        return True
    except Exception:
        return shutil.which('ty-types') is not None


requires_ty_types_cli = pytest.mark.skipif(
    not _ty_types_cli_available(),
    reason="ty-types CLI is not installed (ensure ty-types binary is on PATH)",
)

FIXTURE = '''
class Greeter:
    def __init__(self, name: str) -> None:
        self.name = name

    def greet(self, greeting: str) -> str:
        return greeting + self.name

    def reset(self) -> None:
        self.name = ""


class Repository:
    def find(self, id: str):
        ...

    def save(self, entity) -> None:
        ...
'''


def _cls(fqn: str) -> JavaType.Class:
    c = JavaType.Class()
    c._flags_bit_map = 0
    c._kind = JavaType.FullyQualified.Kind.Class
    c._fully_qualified_name = fqn
    return c


class TestResolveDistArtifacts:
    """Filesystem-only; no ty binary required."""

    def _site_packages(self, tmp_path) -> Path:
        sp = tmp_path / "env" / "lib" / "python3.12" / "site-packages"
        sp.mkdir(parents=True)
        return sp

    def test_record_keeps_own_sources_stub_first(self, tmp_path):
        sp = self._site_packages(tmp_path)
        pkg = sp / "greetlib"
        pkg.mkdir()
        (pkg / "__init__.py").write_text("class A: ...\n")
        (pkg / "thing.py").write_text("class Thing: ...\n")
        (pkg / "thing.pyi").write_text("class Thing: ...\n")
        (pkg / "data.json").write_text("{}")
        di = sp / "greetlib-1.0.0.dist-info"
        di.mkdir()
        (di / "RECORD").write_text(
            "greetlib/__init__.py,,\n"
            "greetlib/thing.py,,\n"
            "greetlib/thing.pyi,,\n"
            "greetlib/data.json,,\n"          # not a source
            "greetlib/missing.py,,\n"         # listed but absent
            "../../../bin/greet.py,,\n")      # escapes site-packages
        files = _resolve_dist_artifacts("greetlib", "1.0.0", sp)
        assert files == [str(pkg / "__init__.py"), str(pkg / "thing.pyi"), str(pkg / "thing.py")]

    def test_record_with_data_scheme_prefix_resolves_installed_files(self, tmp_path):
        sp = self._site_packages(tmp_path)
        pkg = sp / "tritonlike"
        pkg.mkdir()
        (pkg / "__init__.py").write_text("")
        (pkg / "_auth.py").write_text("")
        di = sp / "tritonlike-2.0.dist-info"
        di.mkdir()
        (di / "RECORD").write_text(
            "tritonlike-2.0.data/purelib/tritonlike/__init__.py,,\n"
            "tritonlike-2.0.data/platlib/tritonlike/_auth.py,,\n")
        assert _resolve_dist_artifacts("tritonlike", "2.0", sp) == [
            str(pkg / "__init__.py"), str(pkg / "_auth.py")]

    def test_record_keeps_files_linked_from_outside_site_packages(self, tmp_path):
        store = tmp_path / "store"
        (store / "wimport").mkdir(parents=True)
        (store / "wimport" / "__init__.py").write_text("class W: ...\n")
        (store / "wimport" / "__init__.pyi").write_text("class W: ...\n")
        sp = self._site_packages(tmp_path)
        (sp / "wimport").mkdir()
        for name in ("__init__.py", "__init__.pyi"):
            (sp / "wimport" / name).symlink_to(store / "wimport" / name)
        (tmp_path / "env" / "bin").mkdir()
        (tmp_path / "env" / "bin" / "wtool.py").write_text("")
        di = sp / "weird_name-1.0.dist-info"
        di.mkdir()
        (di / "RECORD").write_text(
            "wimport/__init__.py,,\n"
            "wimport/__init__.pyi,,\n"
            "../../../bin/wtool.py,,\n")
        assert _resolve_dist_artifacts("weird-name", "1.0", sp) == [
            str(sp / "wimport" / "__init__.pyi"), str(sp / "wimport" / "__init__.py")]

    def test_record_naming_no_existing_file_falls_back_to_top_level(self, tmp_path):
        sp = self._site_packages(tmp_path)
        pkg = sp / "greet_impl"
        pkg.mkdir()
        (pkg / "__init__.py").write_text("")
        di = sp / "greetlib-1.0.0.dist-info"
        di.mkdir()
        (di / "RECORD").write_text("elsewhere/__init__.py,,\n")
        (di / "top_level.txt").write_text("greet_impl\n")
        assert _resolve_dist_artifacts("greetlib", "1.0.0", sp) == [str(pkg)]

    def test_dist_info_matches_on_normalized_name(self, tmp_path):
        sp = self._site_packages(tmp_path)
        di = sp / "my_pkg_name-2.1.dist-info"
        di.mkdir()
        assert _dist_info_dir(sp, "My-Pkg.Name", "2.1") == di

    def test_missing_dist_raises(self, tmp_path):
        sp = self._site_packages(tmp_path)
        with pytest.raises(ValueError):
            _dist_info_dir(sp, "absent", "1.0")

    def test_recordless_dist_falls_back_to_top_level(self, tmp_path):
        sp = self._site_packages(tmp_path)
        pkg = sp / "greet_impl"
        pkg.mkdir()
        (pkg / "__init__.py").write_text("")
        di = sp / "greetlib-1.0.0.dist-info"
        di.mkdir()
        (di / "top_level.txt").write_text("greet_impl\n")
        assert _resolve_dist_artifacts("greetlib", "1.0.0", sp) == [str(pkg)]

    def test_recordless_dist_without_top_level_uses_normalized_name(self, tmp_path):
        sp = self._site_packages(tmp_path)
        pkg = sp / "greet_lib"
        pkg.mkdir()
        (pkg / "__init__.py").write_text("")
        (sp / "greet_lib-1.0.0.dist-info").mkdir()
        assert _resolve_dist_artifacts("greet-lib", "1.0.0", sp) == [str(pkg)]


class TestTypeshedResolution:
    """Filesystem-only; no ty binary required."""

    def _fake_typeshed(self, tmp_path) -> Path:
        stdlib = tmp_path / "typeshed" / "stdlib"
        (stdlib / "os").mkdir(parents=True)
        (stdlib / "VERSIONS").write_text("os: 3.0-\nbuiltins: 3.0-\n")
        (stdlib / "os" / "__init__.pyi").write_text("def getcwd() -> str: ...\n")
        (stdlib / "builtins.pyi").write_text("class int: ...\n")
        return stdlib

    def test_env_var_may_name_root_or_stdlib(self, tmp_path, monkeypatch):
        stdlib = self._fake_typeshed(tmp_path)
        monkeypatch.setenv("REWRITE_PYTHON_TYPESHED", str(stdlib.parent))
        assert _typeshed_stdlib_dir() == stdlib
        monkeypatch.setenv("REWRITE_PYTHON_TYPESHED", str(stdlib))
        assert _typeshed_stdlib_dir() == stdlib

    def test_unset_env_raises(self, monkeypatch):
        monkeypatch.delenv("REWRITE_PYTHON_TYPESHED", raising=False)
        with pytest.raises(ValueError):
            _typeshed_stdlib_dir()

    def test_handler_resolves_stdlib_module_artifact(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server
        stdlib = self._fake_typeshed(tmp_path)
        monkeypatch.setenv("REWRITE_PYTHON_TYPESHED", str(stdlib.parent))
        captured = {}

        def fake_build(own_artifacts, root, virtual_env, stdlib_dir, python_version=None, search_paths=()):
            captured.update(own=own_artifacts, root=root, stdlib=stdlib_dir)
            return [{"state": "END_OF_OBJECT"}]

        monkeypatch.setattr(server, "_build_exported_types_data", fake_build)
        server._dependency_types_pending.clear()
        assert handle_dependency_types({"name": "os"})[-1]["state"] == "END_OF_OBJECT"
        assert captured["own"] == [str(stdlib / "os")]            # package-dir module
        assert captured["stdlib"] == stdlib
        assert handle_dependency_types({"name": "builtins"})[-1]["state"] == "END_OF_OBJECT"
        assert captured["own"] == [str(stdlib / "builtins.pyi")]  # single-stub module

    def test_stdlib_ty_config_carries_requested_version(self, tmp_path):
        stdlib = self._fake_typeshed(tmp_path)
        config_dir = _write_stdlib_ty_config(stdlib, "3.11")
        try:
            content = (Path(config_dir) / "ty.toml").read_text()
            assert 'python-version = "3.11"' in content
            assert f'typeshed = "{stdlib.parent}"' in content
        finally:
            shutil.rmtree(config_dir, ignore_errors=True)

    def test_stdlib_ty_config_falls_back_to_interpreter_minor(self, tmp_path):
        stdlib = self._fake_typeshed(tmp_path)
        interpreter = "%d.%d" % (sys.version_info.major, sys.version_info.minor)
        for requested in (None, "banana", "3", "3.12.1"):
            config_dir = _write_stdlib_ty_config(stdlib, requested)
            try:
                content = (Path(config_dir) / "ty.toml").read_text()
                assert f'python-version = "{interpreter}"' in content
            finally:
                shutil.rmtree(config_dir, ignore_errors=True)

    def test_python_version_reaches_stdlib_build_and_cache_key(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server
        stdlib = self._fake_typeshed(tmp_path)
        monkeypatch.setenv("REWRITE_PYTHON_TYPESHED", str(stdlib.parent))
        captured = {}

        def fake_build(own_artifacts, root, virtual_env, stdlib_dir, python_version=None, search_paths=()):
            captured["python_version"] = python_version
            return [{"state": "CHANGE"}, {"state": "END_OF_OBJECT"}]

        monkeypatch.setattr(server, "_build_exported_types_data", fake_build)
        monkeypatch.setattr(server, "_DEPENDENCY_TYPES_BATCH_SIZE", 1)
        server._dependency_types_pending.clear()
        try:
            server.handle_dependency_types({"name": "os", "pythonVersion": "3.11"})
            assert captured["python_version"] == "3.11"
            assert ("os", None, "3.11", None, ()) in server._dependency_types_pending

            # A different requested version must not drain 3.11's pending pages.
            server.handle_dependency_types({"name": "os", "pythonVersion": "3.12"})
            assert captured["python_version"] == "3.12"
            assert ("os", None, "3.12", None, ()) in server._dependency_types_pending

            server.handle_dependency_types({"name": "os", "pythonVersion": "not-a-version"})
            assert captured["python_version"] is None  # malformed falls back
            assert ("os", None, None, None, ()) in server._dependency_types_pending
        finally:
            server._dependency_types_pending.clear()

    def test_missing_stdlib_module_raises(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server
        stdlib = self._fake_typeshed(tmp_path)
        monkeypatch.setenv("REWRITE_PYTHON_TYPESHED", str(stdlib.parent))
        server._dependency_types_pending.clear()
        with pytest.raises(ValueError):
            handle_dependency_types({"name": "not_a_module"})

    def test_package_request_without_dependency_env_raises(self, monkeypatch):
        import rewrite.rpc.server as server
        monkeypatch.setattr(server, "_last_dependency_path", None)
        monkeypatch.delenv("VIRTUAL_ENV", raising=False)
        server._dependency_types_pending.clear()
        with pytest.raises(ValueError):
            handle_dependency_types({"name": "greetlib", "version": "1.0.0"})

    def test_search_paths_without_path_raises(self):
        with pytest.raises(ValueError, match="searchPaths"):
            handle_dependency_types({"name": "greetlib", "version": "1.0.0", "searchPaths": ["/deps"]})

    def test_package_request_with_path_resolves_there_without_dependency_env(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server
        monkeypatch.setattr(server, "_last_dependency_path", None)
        monkeypatch.delenv("VIRTUAL_ENV", raising=False)
        fetched = tmp_path / "greetlib-1.0.0"
        (fetched / "greetlib").mkdir(parents=True)
        (fetched / "greetlib" / "__init__.py").write_text("class A: ...\n")
        di = fetched / "greetlib-1.0.0.dist-info"
        di.mkdir()
        (di / "RECORD").write_text("greetlib/__init__.py,sha256=abc,16\n")
        captured = {}

        def fake_build(own_artifacts, root, virtual_env, stdlib_dir, python_version=None, search_paths=()):
            captured.update(own_artifacts=own_artifacts, root=root, virtual_env=virtual_env)
            return [{"state": "END_OF_OBJECT"}]

        monkeypatch.setattr(server, "_build_exported_types_data", fake_build)
        server._dependency_types_pending.clear()

        data = handle_dependency_types({"name": "greetlib", "version": "1.0.0", "path": str(fetched)})

        assert data[-1]["state"] == "END_OF_OBJECT"
        assert captured["own_artifacts"] == [str(fetched / "greetlib" / "__init__.py")]
        assert captured["root"] == str(fetched)
        assert captured["virtual_env"] is None


class TestRichness:
    """No ty binary required."""

    def test_supertypes_and_interfaces_count(self):
        method_rich = _cls("m.A")
        method_rich._methods = [None]  # _richness only measures length

        supertype_rich = _cls("m.B")
        supertype_rich._supertype = _cls("m.Base")
        supertype_rich._interfaces = [_cls("m.I1"), _cls("m.I2")]
        supertype_rich._type_parameters = [_cls("m.T")]

        assert _richness(method_rich) == 1
        assert _richness(supertype_rich) == 4  # supertype + 2 interfaces + 1 type param
        # The supertype-rich class must not be judged emptier than the method-rich one.
        assert _richness(supertype_rich) > _richness(method_rich)


class TestArtifactFiles:
    """No ty binary required."""

    def test_pyi_sorts_before_py_sibling(self, tmp_path):
        pkg = tmp_path / "pkg"
        pkg.mkdir()
        (pkg / "thing.py").write_text("class Thing: ...\n")
        (pkg / "thing.pyi").write_text("class Thing: ...\n")
        (pkg / "other.py").write_text("class Other: ...\n")
        names = [os.path.basename(f) for f in _artifact_files(pkg)]
        assert names.index("thing.pyi") < names.index("thing.py")
        assert set(names) == {"thing.pyi", "thing.py", "other.py"}


def _fake_dependency_env(root: Path, name: str = "greetlib", version: str = "1.0.0") -> Path:
    """A minimal installed-dist venv: pyvenv.cfg + site-packages holding the package
    files and a dist-info carrying METADATA/RECORD."""
    venv = root / "env"
    sp = venv / "lib" / f"python{sys.version_info.major}.{sys.version_info.minor}" / "site-packages"
    pkg = sp / name
    pkg.mkdir(parents=True)
    (venv / "pyvenv.cfg").write_text(
        f"home = /usr\nversion = {sys.version_info.major}.{sys.version_info.minor}.0\n")
    (pkg / "__init__.py").write_text(FIXTURE)
    dist_info = sp / f"{name}-{version}.dist-info"
    dist_info.mkdir()
    (dist_info / "METADATA").write_text(f"Metadata-Version: 2.1\nName: {name}\nVersion: {version}\n")
    (dist_info / "RECORD").write_text(
        f"{name}/__init__.py,,\n"
        f"{name}-{version}.dist-info/METADATA,,\n"
        f"{name}-{version}.dist-info/RECORD,,\n")
    return venv


@requires_ty_types_cli
class TestShallowReferenceWireTag:
    """A body-less reference streams with the ShallowClass value type so the
    receiver can tell a stub from a class the dependency defines."""

    def test_shallow_reference_streams_as_shallow_class(self):
        from rewrite.python.type_mapping import PythonTypeMapping
        from rewrite.rpc.python_sender import PythonRpcSender
        from rewrite.rpc.send_queue import RpcSendQueue

        full = _cls("greetlib.Greeter")
        full._supertype = PythonTypeMapping('x = 1')._create_class_type('missing_dep.Base')
        assert isinstance(full._supertype, JavaType.ShallowClass)

        q = RpcSendQueue('org.openrewrite.java.tree.JavaType$Class')
        sender = PythonRpcSender()
        q.send_list([full], None, sender._type_signature,
                    lambda t: sender._visit_type(t, q), as_ref=True)
        tags = {d.get('valueType') for d in q.q}
        assert 'org.openrewrite.java.tree.JavaType$Class' in tags
        assert 'org.openrewrite.java.tree.JavaType$ShallowClass' in tags


class TestExportedTypes:

    def _write_fixture(self, root: str) -> str:
        pkg = os.path.join(root, "greetlib")
        os.makedirs(pkg, exist_ok=True)
        with open(os.path.join(pkg, "__init__.py"), "w", encoding="utf-8") as f:
            f.write(FIXTURE)
        return pkg

    def _enumerate(self, root, artifact) -> dict:
        client = TyTypesClient()
        assert client.initialize(str(root))
        by_fqn: dict = {}
        try:
            _enumerate_artifact(str(artifact), str(root), client, by_fqn, set())
        finally:
            client.shutdown()
        return by_fqn

    def test_enumerates_own_types_with_methods(self):
        root = tempfile.mkdtemp(prefix="rewrite-exported-types-")
        try:
            pkg = self._write_fixture(root)
            client = TyTypesClient()
            assert client.initialize(root)
            by_fqn: dict = {}
            _enumerate_artifact(pkg, root, client, by_fqn, set())
            client.shutdown()

            greeter = by_fqn.get("greetlib.Greeter")
            assert isinstance(greeter, JavaType.Class)
            method_names = {m._name for m in (greeter._methods or [])}
            assert "greet" in method_names
            assert "reset" in method_names

            repo = by_fqn.get("greetlib.Repository")
            assert isinstance(repo, JavaType.Class)
            repo_methods = {m._name for m in (repo._methods or [])}
            assert {"find", "save"} <= repo_methods
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_enumerates_module_level_functions_and_constants(self, tmp_path):
        # A dependency's public API includes module-level functions (click.echo)
        # and constants (os.sep), not just classes. Parse-time attribution gives
        # such a reference the *module* as its declaring type (a JavaType.Class
        # named after the module), so the enumeration must define that module
        # type — with the function as a method and the constant as a member —
        # for the consumer's defined-FQN set to cover it.
        pkg = tmp_path / "toplib"
        pkg.mkdir()
        (pkg / "__init__.py").write_text(
            'GREETING = "hello"\n'
            "TIMEOUT: float\n\n"
            "def shout(text: str) -> str:\n"
            "    return text.upper()\n\n"
            "class Thing:\n"
            "    def run(self) -> None:\n        ...\n")

        by_fqn = self._enumerate(tmp_path, pkg)

        assert "toplib.Thing" in by_fqn

        module_type = by_fqn.get("toplib")
        assert isinstance(module_type, JavaType.Class), \
            "module-level symbols lost: no type defined for module 'toplib'"
        assert "shout" in {m._name for m in (module_type._methods or [])}
        member_names = {v._name for v in (module_type._members or [])}
        assert "GREETING" in member_names
        assert "TIMEOUT" in member_names  # annotation-only, stub-style declaration
        # The class stays under its own FQN, not on the module type.
        assert "Thing" not in {m._name for m in (module_type._methods or [])}

    def test_reexports_are_declared_where_they_are_defined(self, tmp_path):
        # click-style layout: the API is defined in a submodule and re-exported by
        # the package __init__.
        pkg = tmp_path / "relib"
        pkg.mkdir()
        (pkg / "utils.py").write_text(
            'SEP = "/"\n\n'
            "def echo(message: str) -> None:\n"
            "    print(message)\n\n"
            "class Widget:\n"
            "    def draw(self) -> None:\n        ...\n")
        (pkg / "__init__.py").write_text(
            "from relib.utils import echo, SEP, Widget\n")

        by_fqn = self._enumerate(tmp_path, pkg)

        package_type = by_fqn.get("relib")
        assert isinstance(package_type, JavaType.Class)
        assert not (package_type._methods or [])
        assert "SEP" in {v._name for v in (package_type._members or [])}

        # The defining submodule gets its own module type; the class its own FQN.
        utils_type = by_fqn.get("relib.utils")
        assert isinstance(utils_type, JavaType.Class)
        assert "echo" in {m._name for m in (utils_type._methods or [])}
        assert "relib.utils.Widget" in by_fqn

    def test_module_type_respects_public_api_convention(self, tmp_path):
        # Without __all__, underscore names are private; with __all__, it is the
        # public surface — even for names the underscore rule would hide.
        pkg = tmp_path / "conv"
        pkg.mkdir()
        (pkg / "__init__.py").touch()
        (pkg / "noall.py").write_text(
            "VISIBLE = 1\n_HIDDEN = 2\n\n"
            "def visible() -> None:\n    ...\n\n"
            "def _hidden() -> None:\n    ...\n")
        (pkg / "withall.py").write_text(
            '__all__ = ["_special"]\n\n'
            "def _special() -> None:\n    ...\n\n"
            "def other() -> None:\n    ...\n")

        by_fqn = self._enumerate(tmp_path, pkg)

        noall = by_fqn.get("conv.noall")
        assert isinstance(noall, JavaType.Class)
        assert {m._name for m in (noall._methods or [])} == {"visible"}
        assert {v._name for v in (noall._members or [])} == {"VISIBLE"}

        withall = by_fqn.get("conv.withall")
        assert isinstance(withall, JavaType.Class)
        assert {m._name for m in (withall._methods or [])} == {"_special"}
        assert not withall._members  # __all__ itself is not public API

    def test_leaves_out_the_distributions_own_tests(self, tmp_path):
        # A test suite shipped in the wheel is no API of the distribution.
        pkg = tmp_path / "suitelib"
        (pkg / "tests").mkdir(parents=True)
        (pkg / "core" / "tests").mkdir(parents=True)
        (pkg / "__init__.py").write_text("class Api:\n    def call(self) -> None:\n        ...\n")
        (pkg / "core" / "__init__.py").write_text("class Engine:\n    def start(self) -> None:\n        ...\n")
        (pkg / "tests" / "__init__.py").touch()
        (pkg / "tests" / "test_api.py").write_text(
            "class TestApi:\n    def test_call(self) -> None:\n        ...\n")
        (pkg / "core" / "tests" / "__init__.py").touch()
        (pkg / "core" / "tests" / "test_engine.py").write_text(
            "class TestEngine:\n    def test_start(self) -> None:\n        ...\n")

        by_fqn = self._enumerate(tmp_path, pkg)

        assert "suitelib.Api" in by_fqn
        assert "suitelib.core.Engine" in by_fqn
        assert [fqn for fqn in by_fqn if "tests" in fqn.split(".")] == []

    def test_module_level_api_of_a_file_with_crlf_line_endings(self, tmp_path):
        pkg = tmp_path / "crlflib"
        pkg.mkdir()
        (pkg / "__init__.py").write_bytes(
            b"import os\r\n"
            b"\r\n"
            b"GREETING = \"hello\"\r\n"
            b"\r\n"
            b"def shout(text: str) -> str:\r\n"
            b"    return text.upper()\r\n")

        by_fqn = self._enumerate(tmp_path, pkg)

        module_type = by_fqn.get("crlflib")
        assert isinstance(module_type, JavaType.Class)
        assert {m._name for m in (module_type._methods or [])} == {"shout"}
        greeting = next(v for v in module_type._members or [] if v._name == "GREETING")
        assert greeting._type == JavaType.Primitive.String

    def test_module_level_api_of_a_file_opening_with_a_byte_order_mark(self, tmp_path):
        pkg = tmp_path / "bomlib"
        pkg.mkdir()
        (pkg / "__init__.py").write_bytes(
            "\ufeffGREETING = 'hello'\n\ndef shout(text: str) -> str:\n    return text.upper()\n".encode())

        by_fqn = self._enumerate(tmp_path, pkg)

        module_type = by_fqn.get("bomlib")
        assert isinstance(module_type, JavaType.Class)
        assert {m._name for m in (module_type._methods or [])} == {"shout"}

    def test_a_file_in_another_encoding_costs_only_its_own_types(self, tmp_path):
        pkg = tmp_path / "latinlib"
        pkg.mkdir()
        (pkg / "__init__.py").write_text("class Api:\n    def call(self) -> None:\n        ...\n")
        (pkg / "legacy.py").write_bytes(
            b"# -*- coding: latin-1 -*-\nSIGN = '\xb1'\n\nclass Legacy:\n    ...\n")

        by_fqn = self._enumerate(tmp_path, pkg)

        assert "latinlib.Api" in by_fqn

    def test_own_module_filter_excludes_sibling(self):
        # "clickhouse" shares the "click" prefix but not the "click." boundary,
        # so a class it defines must not leak into click's own exported types even
        # when click imports it.
        root = tempfile.mkdtemp(prefix="rewrite-exported-types-")
        try:
            click = os.path.join(root, "click")
            os.makedirs(click, exist_ok=True)
            with open(os.path.join(click, "__init__.py"), "w", encoding="utf-8") as f:
                f.write("from clickhouse import ClickhouseThing\n\n"
                        "class ClickThing:\n"
                        "    def run(self) -> None:\n        ...\n")
            house = os.path.join(root, "clickhouse")
            os.makedirs(house, exist_ok=True)
            with open(os.path.join(house, "__init__.py"), "w", encoding="utf-8") as f:
                f.write("class ClickhouseThing:\n"
                        "    def run(self) -> None:\n        ...\n")

            client = TyTypesClient()
            assert client.initialize(root)
            by_fqn: dict = {}
            _enumerate_artifact(click, root, client, by_fqn, set())
            client.shutdown()

            assert "click.ClickThing" in by_fqn
            assert not any(k.startswith("clickhouse") for k in by_fqn)
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_namespace_package_scopes_to_own_dist(self):
        # A PEP 420 namespace: two dists share google/cloud/ with no __init__.py at google/ or
        # google/cloud/. Enumerating only one dist's files (as RECORD scopes it) must yield that
        # dist's types under their full FQN (site-packages rooting) and never the sibling's.
        root = tempfile.mkdtemp(prefix="rewrite-exported-types-")
        try:
            storage = os.path.join(root, "google", "cloud", "storage")
            os.makedirs(storage, exist_ok=True)
            with open(os.path.join(storage, "__init__.py"), "w", encoding="utf-8") as f:
                f.write("class Blob:\n    def upload(self) -> None:\n        ...\n")
            bigquery = os.path.join(root, "google", "cloud", "bigquery")
            os.makedirs(bigquery, exist_ok=True)
            with open(os.path.join(bigquery, "__init__.py"), "w", encoding="utf-8") as f:
                f.write("class Table:\n    def query(self) -> None:\n        ...\n")

            client = TyTypesClient()
            assert client.initialize(root)
            by_fqn: dict = {}
            _enumerate_artifact(os.path.join(storage, "__init__.py"), root, client, by_fqn, set())
            client.shutdown()

            assert "google.cloud.storage.Blob" in by_fqn
            assert not any(k.startswith("google.cloud.bigquery") for k in by_fqn)
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_dedup_keeps_single_class_for_py_and_pyi(self):
        root = tempfile.mkdtemp(prefix="rewrite-exported-types-")
        try:
            pkg = os.path.join(root, "stubbed")
            os.makedirs(pkg, exist_ok=True)
            with open(os.path.join(pkg, "__init__.py"), "w", encoding="utf-8") as f:
                f.write("")
            with open(os.path.join(pkg, "thing.py"), "w", encoding="utf-8") as f:
                f.write("class Thing:\n"
                        "    def __init__(self):\n        self._url = None\n"
                        "    def api(self):\n        return 0\n")
            with open(os.path.join(pkg, "thing.pyi"), "w", encoding="utf-8") as f:
                f.write("class Thing:\n"
                        "    def api(self) -> int: ...\n")

            client = TyTypesClient()
            assert client.initialize(root)
            by_fqn: dict = {}
            _enumerate_artifact(pkg, root, client, by_fqn, set())
            client.shutdown()

            things = [k for k in by_fqn if k.endswith("thing.Thing")]
            assert len(things) == 1  # the .py and .pyi collapse to one entry
            thing = by_fqn[things[0]]
            api = next(m for m in thing._methods or [] if m._name == "api")
            # The runtime class's self-assigned `_url` makes it richer, yet the stub's signature wins.
            assert api._return_type == JavaType.Primitive.Int
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_multifile_package_does_not_remap(self):
        import rewrite.python.type_mapping as tm

        root = tempfile.mkdtemp(prefix="rewrite-exported-types-")
        try:
            pkg = os.path.join(root, "multi")
            os.makedirs(pkg, exist_ok=True)
            with open(os.path.join(pkg, "__init__.py"), "w", encoding="utf-8") as f:
                f.write("")
            with open(os.path.join(pkg, "a.py"), "w", encoding="utf-8") as f:
                f.write("class Alpha:\n"
                        "    def m(self, x: str) -> str:\n        return x\n")
            # b.py references Alpha, so ty back-fills Alpha into b.py's registry.
            with open(os.path.join(pkg, "b.py"), "w", encoding="utf-8") as f:
                f.write("from multi.a import Alpha\n\n"
                        "value: Alpha = Alpha()\n\n"
                        "class Beta:\n"
                        "    def n(self) -> None:\n        ...\n")

            client = TyTypesClient()
            assert client.initialize(root)
            by_fqn: dict = {}
            processed: set = set()
            _enumerate_artifact(pkg, root, client, by_fqn, processed)

            assert "multi.a.Alpha" in by_fqn
            assert "multi.b.Beta" in by_fqn
            first = set(processed)
            assert first  # something was enumerated

            # A second pass over the same session with the same processed_ids must
            # do no mapping work: every own type id is already recorded.
            calls: list = []
            original = tm.PythonTypeMapping._descriptor_to_java_type

            def counting(self, descriptor):
                calls.append(descriptor.get('kind'))
                return original(self, descriptor)

            tm.PythonTypeMapping._descriptor_to_java_type = counting
            try:
                _enumerate_artifact(pkg, root, client, by_fqn, processed)
            finally:
                tm.PythonTypeMapping._descriptor_to_java_type = original
            client.shutdown()

            assert calls == []         # no re-mapping on the second pass
            assert processed == first  # no new ids recorded
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_handler_resolves_coordinate_from_session_dependency_env(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server

        venv = _fake_dependency_env(tmp_path)
        monkeypatch.setattr(server, "_last_dependency_path", str(venv))
        server._dependency_types_pending.clear()
        batch = handle_dependency_types({"name": "greetlib", "version": "1.0.0"})

        assert batch[0]["state"] == "ADD"       # list opens
        assert batch[1]["state"] == "CHANGE"    # positions array
        assert batch[-1]["state"] == "END_OF_OBJECT"
        positions = batch[1].get("value") or []
        assert len(positions) >= 1
        # A method name reaches the wire, proving methods are populated.
        assert any(m.get("value") == "greet" for m in batch)

    def test_handler_types_path_dependency_for_requested_python_version(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server
        monkeypatch.setattr(server, "_last_dependency_path", None)
        monkeypatch.delenv("VIRTUAL_ENV", raising=False)
        site_packages = tmp_path / "site-packages"
        (site_packages / "verlib").mkdir(parents=True)
        (site_packages / "verlib" / "__init__.py").write_text(
            "import enum\n\n"
            "class Color(enum.StrEnum):\n"
            '    RED = "red"\n')
        dist_info = site_packages / "verlib-1.0.0.dist-info"
        dist_info.mkdir()
        (dist_info / "RECORD").write_text("verlib/__init__.py,,\n")
        monkeypatch.setattr(server, "_DEPENDENCY_TYPES_BATCH_SIZE", 10 ** 9)
        server._dependency_types_pending.clear()

        def refs(python_version):
            data = handle_dependency_types({"name": "verlib", "version": "1.0.0",
                                            "path": str(site_packages),
                                            "pythonVersion": python_version})
            assert data[-1]["state"] == "END_OF_OBJECT"
            return {d.get("value") for d in data if isinstance(d.get("value"), str)}

        # enum.StrEnum exists from Python 3.11 on.
        assert "enum.StrEnum" not in refs("3.10")
        assert "enum.StrEnum" in refs("3.12")

        # ty refuses 3.99, which must cost the version, not the package's own types.
        assert "verlib.Color" in refs("3.99")

    def test_handler_pages_response_across_repeated_requests(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server

        venv = _fake_dependency_env(tmp_path)
        monkeypatch.setattr(server, "_last_dependency_path", str(venv))
        params = {"name": "greetlib", "version": "1.0.0"}
        key = ("greetlib", "1.0.0", None, None, ())
        server._dependency_types_pending.clear()

        # A single-shot run: one response carrying the whole answer.
        monkeypatch.setattr(server, "_DEPENDENCY_TYPES_BATCH_SIZE", 10 ** 9)
        full = server.handle_dependency_types(params)
        assert full[-1]["state"] == "END_OF_OBJECT"
        assert key not in server._dependency_types_pending

        # Same coordinate under a tiny batch size, drained across repeated calls.
        monkeypatch.setattr(server, "_DEPENDENCY_TYPES_BATCH_SIZE", 2)
        collected = []
        while True:
            batch = server.handle_dependency_types(params)
            assert len(batch) <= 2                        # (a) never exceeds batch_size
            collected.extend(batch)
            if key not in server._dependency_types_pending:     # final slice evicts the key
                break

        assert collected == full                          # (b) same items, same order
        assert collected[-1]["state"] == "END_OF_OBJECT"
        assert key not in server._dependency_types_pending      # (c) evicted after final slice

    @staticmethod
    def _read_path_dependency(site_packages: Path, name: str, **extra):
        params = {"name": name, "version": "1.0.0", "path": str(site_packages), **extra}
        q = RpcReceiveQueue({}, None, lambda: handle_dependency_types(params))
        fqns = q.receive_list()
        types = q.receive_list()
        assert q.take().state == "END_OF_OBJECT"
        return set(fqns), {t.fully_qualified_name: t for t in types}

    def test_handler_extracts_all_owned_roots_in_one_request(self, tmp_path, monkeypatch):
        site_packages = tmp_path / "site-packages"
        namespace = site_packages / "namespace"
        namespace.mkdir(parents=True)
        (namespace / "adapter.py").write_text(
            "from bare import Base\n"
            "from namespace.neighbor import External\n"
            "class Adapter(Base, External): ...\n")
        (namespace / "neighbor.py").write_text("class External: ...\n")
        (site_packages / "bare.py").write_text(
            "class Base:\n    def render(self) -> str: ...\n")
        dist_info = site_packages / "wheel-1.0.0.dist-info"
        dist_info.mkdir()
        (dist_info / "RECORD").write_text("namespace/adapter.py,,\nbare.py,,\n")

        calls = []
        send = TyTypesClient._send_request

        def record(client, method, *args, **kwargs):
            if method in ("getTypes", "getLibraryApi"):
                calls.append(method)
            return send(client, method, *args, **kwargs)

        monkeypatch.setattr(TyTypesClient, "_send_request", record)
        fqns, types = self._read_path_dependency(site_packages, "wheel")

        assert fqns == {"bare.Base", "namespace.adapter.Adapter"}
        adapter = types["namespace.adapter.Adapter"]
        assert adapter._supertype is types["bare.Base"]
        assert {m._name for m in adapter._supertype._methods} == {"render"}
        external, = adapter._interfaces
        assert isinstance(external, JavaType.ShallowClass)
        assert external.fully_qualified_name == "namespace.neighbor.External"
        assert calls == ["getLibraryApi"]

    def test_handler_respects_exports_and_keeps_defining_module_names(self, tmp_path):
        package = tmp_path / "facade"
        package.mkdir()
        (package / "__init__.py").write_text(
            "from ._impl import Widget, speak as announce\n"
            "__all__ = ['Widget', 'announce', 'COUNT']\n"
            "COUNT: int = 1\n"
            "class Hidden: ...\n")
        (package / "_impl.py").write_text(
            "__all__ = ['Widget']\n"
            "class Widget: ...\n"
            "def speak(text: str) -> str: ...\n")
        dist_info = tmp_path / "facade-1.0.0.dist-info"
        dist_info.mkdir()
        (dist_info / "RECORD").write_text("facade/__init__.py,,\nfacade/_impl.py,,\n")

        fqns, types = self._read_path_dependency(tmp_path, "facade")

        assert fqns == {"facade", "facade._impl", "facade._impl.Widget"}
        assert not types["facade"]._methods
        count, = types["facade"]._members
        assert (count._name, count._type) == ("COUNT", JavaType.Primitive.Int)
        speak, = types["facade._impl"]._methods
        assert (speak._name, speak._return_type) == ("speak", JavaType.Primitive.String)

    def test_handler_uses_the_defining_module_of_a_decorated_reexport(self, tmp_path):
        package = tmp_path / "facade"
        package.mkdir()
        (package / "__init__.py").write_text(
            "from .dependency import open_value as open_alias\n"
            "from external import open_external\n"
            "__all__ = ['open_alias', 'open_external']\n")
        (package / "dependency.py").write_text(
            "from contextlib import contextmanager\n"
            "__all__ = []\n"
            "@contextmanager\n"
            "def open_value():\n"
            "    yield 1\n")
        (tmp_path / "external.py").write_text(
            "from contextlib import contextmanager\n"
            "@contextmanager\n"
            "def open_external():\n"
            "    yield 2\n")
        dist_info = tmp_path / "facade-1.0.0.dist-info"
        dist_info.mkdir()
        (dist_info / "RECORD").write_text("facade/__init__.py,,\nfacade/dependency.py,,\n")

        fqns, types = self._read_path_dependency(tmp_path, "facade")

        assert fqns == {"facade.dependency"}
        method, = types["facade.dependency"]._methods
        assert method._name == "open_value"

    @staticmethod
    def _path_request_fqns(site_packages: Path, monkeypatch) -> set:
        import rewrite.rpc.server as server
        monkeypatch.setattr(server, "_last_dependency_path", None)
        monkeypatch.delenv("VIRTUAL_ENV", raising=False)
        monkeypatch.setattr(server, "_DEPENDENCY_TYPES_BATCH_SIZE", 10 ** 9)
        server._dependency_types_pending.clear()
        data = handle_dependency_types({"name": "greetlib", "version": "1.0.0",
                                        "path": str(site_packages)})
        assert data[-1]["state"] == "END_OF_OBJECT"
        return {d.get("value") for d in data if isinstance(d.get("value"), str)}

    def test_handler_keeps_valid_sources_when_a_recordless_wheel_has_a_dangling_link(self, tmp_path):
        package = tmp_path / "greetlib"
        package.mkdir()
        (package / "__init__.py").write_text("class Greeter: ...\n")
        (package / "removed.py").symlink_to(tmp_path / "missing.py")
        (tmp_path / "greetlib-1.0.0.dist-info").mkdir()

        fqns, _ = self._read_path_dependency(tmp_path, "greetlib")

        assert fqns == {"greetlib.Greeter"}

    def test_handler_types_path_dependency_whose_files_link_outside_it(self, tmp_path):
        store = tmp_path / "store"
        store.mkdir()
        (store / "wimport.py").write_text("class W: ...\n")
        site_packages = tmp_path / "site-packages"
        (site_packages / "wimport").mkdir(parents=True)
        (site_packages / "wimport" / "__init__.py").symlink_to(store / "wimport.py")
        dist_info = site_packages / "weird_name-1.0.0.dist-info"
        dist_info.mkdir()
        (dist_info / "RECORD").write_text("wimport/__init__.py,,\n")

        fqns, _ = self._read_path_dependency(site_packages, "weird-name")

        assert fqns == {"wimport.W"}

    def test_handler_resolves_imports_through_search_paths(self, tmp_path):
        dependency = tmp_path / "dependency"
        (dependency / "dpkg").mkdir(parents=True)
        (dependency / "dpkg" / "__init__.py").write_text("class Base: ...\n")
        wheel = tmp_path / "wheel"
        (wheel / "vpkg").mkdir(parents=True)
        (wheel / "vpkg" / "__init__.py").write_text("import dpkg\n\nclass Child(dpkg.Base): ...\n")
        dist_info = wheel / "vpkg-1.0.0.dist-info"
        dist_info.mkdir()
        (dist_info / "RECORD").write_text("vpkg/__init__.py,,\n")

        fqns, types = self._read_path_dependency(wheel, "vpkg", searchPaths=[str(dependency)])

        # A resolved `import dpkg` binds a module, not a variable, so `vpkg` gets no module type.
        assert fqns == {"vpkg.Child"}
        assert types["vpkg.Child"]._supertype.fully_qualified_name == "dpkg.Base"

    def test_handler_types_path_dependency_reached_through_a_symlink(self, tmp_path, monkeypatch):
        # tmp_path is already resolved, so the symlink has to be made here.
        venv = _fake_dependency_env(tmp_path / "real")
        link = tmp_path / "link"
        link.symlink_to(tmp_path / "real", target_is_directory=True)
        site_packages = link / venv.relative_to(tmp_path / "real") / "lib" / \
            f"python{sys.version_info.major}.{sys.version_info.minor}" / "site-packages"

        assert "greetlib.Greeter" in self._path_request_fqns(site_packages, monkeypatch)

    def test_handler_types_path_dependency_under_a_non_bmp_directory_name(self, tmp_path, monkeypatch):
        venv = _fake_dependency_env(tmp_path / "\N{GRINNING FACE}")
        site_packages = venv / "lib" / \
            f"python{sys.version_info.major}.{sys.version_info.minor}" / "site-packages"

        assert "greetlib.Greeter" in self._path_request_fqns(site_packages, monkeypatch)

    def test_handler_types_dependency_env_reached_through_a_symlink(self, tmp_path, monkeypatch):
        import rewrite.rpc.server as server
        venv = _fake_dependency_env(tmp_path / "real")
        link = tmp_path / "link"
        link.symlink_to(tmp_path / "real", target_is_directory=True)
        monkeypatch.setattr(server, "_last_dependency_path", str(link / venv.relative_to(tmp_path / "real")))
        monkeypatch.setattr(server, "_DEPENDENCY_TYPES_BATCH_SIZE", 10 ** 9)
        server._dependency_types_pending.clear()

        data = handle_dependency_types({"name": "greetlib", "version": "1.0.0"})

        assert "greetlib.Greeter" in {d.get("value") for d in data if isinstance(d.get("value"), str)}

    def test_handler_types_path_dependency_inside_a_project(self, tmp_path, monkeypatch):
        venv = _fake_dependency_env(tmp_path)
        (tmp_path / "pyproject.toml").write_text('[project]\nname = "app"\nversion = "0.1"\n')
        site_packages = venv / "lib" / \
            f"python{sys.version_info.major}.{sys.version_info.minor}" / "site-packages"

        assert "greetlib.Greeter" in self._path_request_fqns(site_packages, monkeypatch)
