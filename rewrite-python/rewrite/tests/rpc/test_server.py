import pytest


def test_require_tree_rejects_dict_fallback():
    """A top-level SourceFile must be a Tree. The receiver returns a generic
    ``{'kind': value_type, ...}`` dict for value_types it has no codec for —
    that fallback is fine for nested fragments but lets unknown source files
    leak into the visitor framework, where they crash with
    ``AttributeError: 'dict' object has no attribute 'is_acceptable'``.
    Verify the guard converts that into the same "No RPC codec" error the
    ADD path raises so the failure mode is consistent."""
    import pytest
    from rewrite.rpc.server import _require_tree

    with pytest.raises(RuntimeError, match="No RPC codec registered"):
        _require_tree(
            {"kind": "org.openrewrite.docker.tree.Docker$Document"},
            "org.openrewrite.docker.tree.Docker$Document",
        )

    with pytest.raises(RuntimeError, match="No RPC codec registered"):
        _require_tree(None, "org.openrewrite.text.PlainText")


def test_handle_parse_preserves_empty_text(tmp_path, monkeypatch):
    import rewrite.rpc.server as server

    observed = {}

    # given
    def fake_parse_python_source(source, path="<unknown>", relative_to=None, ty_client=None, **_):
        observed["source"] = source
        observed["path"] = path
        # Read while the batch is still in flight; the file is removed once it ends.
        observed["content_at_parse"] = open(path, encoding="utf-8").read()
        return {"id": "empty-file"}

    monkeypatch.setattr(server, "parse_python_source", fake_parse_python_source)

    # when
    result = server.handle_parse(
        {
            "relativeTo": str(tmp_path),
            "inputs": [{"text": "", "sourcePath": "pkg/__init__.py"}],
        }
    )

    # then
    assert result == ["empty-file"]
    assert observed["source"] == ""
    assert observed["path"] == str(tmp_path / "pkg" / "__init__.py")
    assert observed["content_at_parse"] == ""


def test_pip_install_recipe_package_shape(tmp_path, monkeypatch):
    import rewrite.rpc.server as server
    import subprocess

    install_dir = tmp_path / "recipes"
    captured = {}

    class FakeCompletedProcess:
        returncode = 0
        stdout = ""
        stderr = ""

    def fake_run(cmd, capture_output=False, text=False):
        captured["cmd"] = cmd
        return FakeCompletedProcess()

    monkeypatch.setattr(subprocess, "run", fake_run)

    server._pip_install_recipe_package(
        "openrewrite-recipes-python", "1.2.3", install_dir
    )

    assert install_dir.exists()
    assert captured["cmd"][1:] == [
        "-m", "pip", "install",
        "--upgrade",
        "--target", str(install_dir),
        "openrewrite-recipes-python==1.2.3",
    ]
    assert str(install_dir.resolve()) in __import__("sys").path


def test_pip_install_recipe_package_passes_upgrade(tmp_path, monkeypatch):
    # `pip install --target` refuses to replace an already-populated package
    # directory without --upgrade, silently leaving stale files from a prior
    # version. Recipe versions are immutable, so reinstalling a version *change*
    # into the shared install dir must overwrite cleanly.
    import subprocess

    import rewrite.rpc.server as server

    install_dir = tmp_path / "recipes"
    captured = {}

    class FakeCompletedProcess:
        returncode = 0
        stdout = ""
        stderr = ""

    def fake_run(cmd, capture_output=False, text=False):
        captured["cmd"] = cmd
        return FakeCompletedProcess()

    monkeypatch.setattr(subprocess, "run", fake_run)

    server._pip_install_recipe_package(
        "openrewrite-recipes-python", "1.2.3", install_dir
    )

    assert "--upgrade" in captured["cmd"]


def test_pip_install_recipe_package_comparator_spec(tmp_path, monkeypatch):
    import rewrite.rpc.server as server
    import subprocess

    install_dir = tmp_path / "recipes"

    class FakeCompletedProcess:
        returncode = 0
        stdout = ""
        stderr = ""

    for version, expected_spec in [
        (">=1.0", "openrewrite-recipes-python>=1.0"),
        ("~=1.4", "openrewrite-recipes-python~=1.4"),
    ]:
        captured = {}

        def fake_run(cmd, capture_output=False, text=False):
            captured["cmd"] = cmd
            return FakeCompletedProcess()

        monkeypatch.setattr(subprocess, "run", fake_run)

        server._pip_install_recipe_package(
            "openrewrite-recipes-python", version, install_dir
        )

        assert captured["cmd"][1:] == [
            "-m", "pip", "install",
            "--upgrade",
            "--target", str(install_dir),
            expected_spec,
        ], f"version {version!r}: expected spec {expected_spec!r}"


def test_pip_install_local_path_shape(tmp_path, monkeypatch):
    # Local recipe sources are mutable, so --force-reinstall picks up changed
    # content even when the version is unchanged, and --upgrade lets pip replace
    # the existing files under --target. `pip install <path>` also resolves and
    # installs the local package's dependencies — local sources don't carry them.
    import subprocess

    import rewrite.rpc.server as server

    install_dir = tmp_path / "recipes"
    local = tmp_path / "my-recipe"
    captured = {}

    class FakeCompletedProcess:
        returncode = 0
        stdout = ""
        stderr = ""

    def fake_run(cmd, capture_output=False, text=False):
        captured["cmd"] = cmd
        return FakeCompletedProcess()

    monkeypatch.setattr(subprocess, "run", fake_run)

    server._pip_install_local_path(local, install_dir)

    assert install_dir.exists()
    assert captured["cmd"][1:] == [
        "-m", "pip", "install",
        "--force-reinstall", "--upgrade",
        "--target", str(install_dir),
        str(local),
    ]
    assert str(install_dir.resolve()) in __import__("sys").path


def test_handle_install_recipes_local_path_installs_with_deps(tmp_path, monkeypatch):
    # A local-path install must pip-install the path (resolving its deps) when a
    # recipe-install dir is configured. A Python source dir doesn't carry its
    # dependencies, so importing it directly would fail for any recipe with
    # third-party deps — unlike the prepackaged npm/NuGet local artifacts.
    import subprocess

    import rewrite.rpc.server as server
    from rewrite.discovery import RecipeAttribution
    from rewrite.marketplace import RecipeMarketplace

    monkeypatch.setattr(server, "_marketplace", RecipeMarketplace())
    monkeypatch.setattr(server, "_attribution", RecipeAttribution())
    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path / "install")

    captured = {}

    class FakeCompletedProcess:
        returncode = 0
        stdout = ""
        stderr = ""

    def fake_run(cmd, capture_output=False, text=False):
        captured["cmd"] = cmd
        return FakeCompletedProcess()

    monkeypatch.setattr(subprocess, "run", fake_run)

    # A bare directory (no pyproject/setup) makes _find_package_name return None,
    # so activation is skipped — but the install must still have run.
    local = tmp_path / "my-recipe"
    local.mkdir()

    server.handle_install_recipes({"recipes": str(local)})

    assert "cmd" in captured, "expected a pip install for a local-path recipe"
    assert "--force-reinstall" in captured["cmd"]
    assert str(local) in captured["cmd"]


def test_handle_install_recipes_local_path_attributes_to_the_supplied_path(monkeypatch, tmp_path):
    # A local install is attributed to the supplied path (the identity the host keys the bundle by),
    # not the resolved distribution name — matching the facade's local install.
    import rewrite.rpc.server as server
    from rewrite import CategoryDescriptor, Recipe
    from rewrite.discovery import RecipeAttribution
    from rewrite.marketplace import RecipeMarketplace

    class _Sample(Recipe):
        @property
        def name(self): return "org.local.Sample"
        @property
        def display_name(self): return "Sample"
        @property
        def description(self): return "s"

    attribution = RecipeAttribution()
    monkeypatch.setattr(server, "_marketplace", RecipeMarketplace())
    monkeypatch.setattr(server, "_attribution", attribution)
    monkeypatch.setattr(server, "_recipe_install_dir", None)          # no pip; just activate
    monkeypatch.setattr(server, "_find_package_name", lambda p: "sample-dist")
    monkeypatch.setattr(server, "_import_and_activate_package",
                        lambda name, mkt, local_path=None: mkt.install(_Sample, [CategoryDescriptor(display_name="Local")]))

    supplied = str(tmp_path / "my-recipe-src")
    server.handle_install_recipes({"recipes": supplied})

    assert attribution.package_for("org.local.Sample") == supplied   # the path, not "sample-dist"


def test_recipe_descriptor_to_dict_emits_all_collection_keys():
    from rewrite.recipe import RecipeDescriptor
    from rewrite.rpc.server import _recipe_descriptor_to_dict

    descriptor = RecipeDescriptor(
        name="org.example.Foo",
        display_name="Foo",
        description="A recipe.",
        tags=[],
        estimated_effort_per_occurrence=0,
        options=[],
        data_tables=[],
        recipe_list=[],
    )

    result = _recipe_descriptor_to_dict(descriptor)

    for key in ("tags", "options", "preconditions", "recipeList",
                "dataTables", "maintainers", "contributors", "examples"):
        assert key in result, f"missing key: {key}"
        assert result[key] == [], f"{key} should be empty list, got {result[key]!r}"


def test_get_marketplace_row_carries_package_name(monkeypatch):
    """A GetMarketplace row is tagged with the package that contributed the recipe,
    so the host attributes it to its own bundle instead of the requested one."""
    import rewrite.rpc.server as server
    from rewrite.discovery import RecipeAttribution
    from rewrite import CategoryDescriptor, RecipeMarketplace, Recipe

    class _MyRecipe(Recipe):
        @property
        def name(self): return "org.example.MyRecipe"
        @property
        def display_name(self): return "My Recipe"
        @property
        def description(self): return "A recipe."

    marketplace = RecipeMarketplace()
    marketplace.install(_MyRecipe, [CategoryDescriptor(display_name="Test")])

    attribution = RecipeAttribution()
    attribution.record("my-recipes-package", {"org.example.MyRecipe"})
    monkeypatch.setattr(server, "_attribution", attribution)

    rows = server._collect_marketplace_rows(marketplace)

    row = next(r for r in rows if r["descriptor"]["name"] == "org.example.MyRecipe")
    assert row["packageName"] == "my-recipes-package"


def test_handle_install_recipes_local_path_attributes_to_the_path(tmp_path, monkeypatch):
    """A local-path install attributes its recipes to the install path (the host's bundle identity),
    not the distribution name — the host's marketplace filter keys on that path."""
    import rewrite.rpc.server as server
    from rewrite.discovery import RecipeAttribution
    from rewrite import CategoryDescriptor, RecipeMarketplace, Recipe

    class _MyRecipe(Recipe):
        @property
        def name(self): return "org.example.MyRecipe"
        @property
        def display_name(self): return "My Recipe"
        @property
        def description(self): return "A recipe."

    marketplace = RecipeMarketplace()
    monkeypatch.setattr(server, "_marketplace", marketplace)
    monkeypatch.setattr(server, "_attribution", RecipeAttribution())
    monkeypatch.setattr(server, "_recipe_install_dir", None)
    # The distribution name deliberately differs from the install path — attributing to it was the bug.
    monkeypatch.setattr(server, "_find_package_name", lambda path: "some-distribution-name")
    monkeypatch.setattr(server, "_import_and_activate_package",
                        lambda pkg, mkt, local_path=None: mkt.install(_MyRecipe, [CategoryDescriptor(display_name="Test")]))

    local = tmp_path / "my-recipe"
    local.mkdir()

    response = server.handle_install_recipes({"recipes": str(local)})

    assert response["recipesInstalled"] == 1
    # Attributed to the path, not the distribution name.
    assert server._attribution.package_for("org.example.MyRecipe") == str(local)
    # And GetMarketplace surfaces that path as the row's origin, so the host keeps the recipe.
    rows = server._collect_marketplace_rows(marketplace)
    row = next(r for r in rows if r["descriptor"]["name"] == "org.example.MyRecipe")
    assert row["packageName"] == str(local)


def test_get_marketplace_row_unattributed_has_none_package_name(monkeypatch):
    """An unattributed recipe (e.g. a built-in the server recorded no origin for)
    leaves packageName None so the host falls back to the requested bundle."""
    import rewrite.rpc.server as server
    from rewrite.discovery import RecipeAttribution
    from rewrite import CategoryDescriptor, RecipeMarketplace, Recipe

    class _Unattributed(Recipe):
        @property
        def name(self): return "org.example.Unattributed"
        @property
        def display_name(self): return "Unattributed"
        @property
        def description(self): return "A recipe."

    marketplace = RecipeMarketplace()
    marketplace.install(_Unattributed, [CategoryDescriptor(display_name="Test")])
    monkeypatch.setattr(server, "_attribution", RecipeAttribution())

    rows = server._collect_marketplace_rows(marketplace)

    row = next(r for r in rows if r["descriptor"]["name"] == "org.example.Unattributed")
    assert row["packageName"] is None


def test_prepare_recipe_emits_validation_for_missing_required_option(monkeypatch):
    """The server reports a rejected option on the response node rather than failing the request,
    so the host can present it per option instead of as a stack trace."""
    import rewrite.rpc.server as server
    from rewrite.marketplace import RecipeMarketplace
    from rewrite import Recipe, CategoryDescriptor
    from rewrite.recipe import option
    from dataclasses import dataclass, field

    @dataclass
    class _RequiresText(Recipe):
        text: str = field(default=None, metadata=option(
            display_name="Text", description="Required text."))

        @property
        def name(self): return "org.example.RequiresText"
        @property
        def display_name(self): return "Requires text"
        @property
        def description(self): return "A recipe with a required option."

    marketplace = RecipeMarketplace()
    marketplace.install(_RequiresText, [CategoryDescriptor(display_name="Test")])
    monkeypatch.setattr(server, "_marketplace", marketplace)

    response = server.handle_prepare_recipe({"id": "org.example.RequiresText"})

    assert response["validations"] == [{"option": "text", "message": "is required"}]


def test_prepare_recipe_validates_required_options_of_children(monkeypatch):
    """Validation recurses through the whole prepared tree (like the C#, JS and Go servers), so a
    composite's child reports its own rejected options on its own node."""
    import rewrite.rpc.server as server
    from rewrite.marketplace import RecipeMarketplace
    from rewrite import Recipe, CategoryDescriptor
    from rewrite.recipe import option
    from dataclasses import dataclass, field

    @dataclass
    class _RequiresText(Recipe):
        text: str = field(default=None, metadata=option(
            display_name="Text", description="Required text."))

        @property
        def name(self): return "org.example.ChildRequiresText"
        @property
        def display_name(self): return "Child requires text"
        @property
        def description(self): return "A child recipe with a required option."

    class _CompositeWithInvalidChild(Recipe):
        @property
        def name(self): return "org.example.CompositeWithInvalidChild"
        @property
        def display_name(self): return "Composite with an invalid child"
        @property
        def description(self): return "A composite whose child lacks a required option."

        def recipe_list(self):
            return [_RequiresText()]

    marketplace = RecipeMarketplace()
    marketplace.install(_CompositeWithInvalidChild, [CategoryDescriptor(display_name="Test")])
    monkeypatch.setattr(server, "_marketplace", marketplace)

    response = server.handle_prepare_recipe({"id": "org.example.CompositeWithInvalidChild"})

    assert "validations" not in response, "the composite itself has no bad options"
    assert response["recipeList"][0]["validations"] == [{"option": "text", "message": "is required"}]


def test_prepare_java_recipe_raises_on_validations(monkeypatch):
    """The peer reports rejected options instead of failing the request, so this side has to refuse
    rather than hand back a half-configured recipe. There is no validate stage here to defer to."""
    import pytest
    import rewrite.rpc.server as server
    from rewrite.rpc.rpc_recipe import prepare_java_recipe

    monkeypatch.setattr(server, "send_request", lambda method, params: {
        'id': 'x',
        'editVisitor': 'edit:x',
        'descriptor': {},
        'validations': [{'option': 'text', 'message': 'is required'}],
    })

    with pytest.raises(ValueError, match="`text` is required"):
        prepare_java_recipe("org.openrewrite.text.ChangeText")


def test_prepare_java_recipe_raises_on_a_childs_validations(monkeypatch):
    """Every node of the tree carries its own validations, so a composite whose child is missing an
    option has to be refused too — the TypeScript client walks recipeList for the same reason."""
    import pytest
    import rewrite.rpc.server as server
    from rewrite.rpc.rpc_recipe import prepare_java_recipe

    monkeypatch.setattr(server, "send_request", lambda method, params: {
        'id': 'x',
        'editVisitor': 'edit:x',
        'descriptor': {},
        'recipeList': [{
            'id': 'c',
            'editVisitor': 'edit:c',
            'descriptor': {},
            'validations': [{'option': 'text', 'message': 'is required'}],
        }],
    })

    with pytest.raises(ValueError, match="`text` is required"):
        prepare_java_recipe("org.example.CompositeWithInvalidChild")


def test_prepare_recipe_returns_whole_child_tree(monkeypatch):
    """PrepareRecipe prepares and returns the whole tree (recipeList), so the host builds it
    locally instead of a round trip per child."""
    import rewrite.rpc.server as server
    from rewrite.marketplace import RecipeMarketplace
    from rewrite import Recipe, CategoryDescriptor

    class _Leaf(Recipe):
        @property
        def name(self): return "org.example.Leaf"
        @property
        def display_name(self): return "Leaf"
        @property
        def description(self): return "A leaf recipe."

    class _Composite(Recipe):
        @property
        def name(self): return "org.example.Composite"
        @property
        def display_name(self): return "Composite"
        @property
        def description(self): return "A composite recipe."

        def recipe_list(self):
            return [_Leaf()]

    marketplace = RecipeMarketplace()
    marketplace.install(_Composite, [CategoryDescriptor(display_name="Test")])
    monkeypatch.setattr(server, "_marketplace", marketplace)

    response = server.handle_prepare_recipe({"id": "org.example.Composite"})

    assert "recipeList" in response
    assert [c["descriptor"]["name"] for c in response["recipeList"]] == ["org.example.Leaf"]


def test_prepare_recipe_same_type_children_preserve_distinct_options(monkeypatch):
    """A composite whose recipe_list() yields multiple instances of the same recipe class with
    different option values must keep each prepared child's own id and options, rather than
    collapsing them."""
    import rewrite.rpc.server as server
    from rewrite.marketplace import RecipeMarketplace
    from rewrite import Recipe, CategoryDescriptor
    from rewrite.recipe import option
    from dataclasses import dataclass, field

    @dataclass
    class _SetsText(Recipe):
        text: str = field(default=None, metadata=option(
            display_name="Text", description="Text value."))

        @property
        def name(self): return "org.example.SetsText"
        @property
        def display_name(self): return "Sets text"
        @property
        def description(self): return "A recipe with a text option."

    class _CompositeSameType(Recipe):
        @property
        def name(self): return "org.example.CompositeSameType"
        @property
        def display_name(self): return "Composite with same-type children"
        @property
        def description(self): return "A composite with distinct-option children of one type."

        def recipe_list(self):
            return [_SetsText(text="a"), _SetsText(text="b"), _SetsText(text="c")]

    marketplace = RecipeMarketplace()
    marketplace.install(_CompositeSameType, [CategoryDescriptor(display_name="Test")])
    monkeypatch.setattr(server, "_marketplace", marketplace)

    response = server.handle_prepare_recipe({"id": "org.example.CompositeSameType"})

    children = response["recipeList"]
    assert [c["descriptor"]["name"] for c in children] == ["org.example.SetsText"] * 3

    ids = [c["id"] for c in children]
    assert len(set(ids)) == 3

    def text_of(child):
        return next(o["value"] for o in child["descriptor"]["options"] if o["name"] == "text")
    assert [text_of(c) for c in children] == ["a", "b", "c"]


def test_hub_release_rewinds_send_refs_in_lockstep_with_the_child():
    """A child drops its receive refs for a file when the broadcast Evict reaches it, so the facade
    must return its send-ref numbering to exactly the pre-file value. If the facade kept advancing,
    it would emit a GET_REF for a ref the child no longer holds; if it rewound while the child did
    not, it would reuse a number still bound to the old object and serve a wrong tree silently."""
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    bundle, first, second = "pkg", "file-1", "file-2"
    refs = server._hub_send_refs[bundle] = ReferenceMap()

    # Serving the first file advances this child's numbering and records where it started.
    server._hub_send_checkpoint.setdefault((bundle, first), refs.snapshot())
    refs.create(object())
    refs.create(object())
    server._hub_served[(bundle, first)] = object()
    server._hub_tree[first] = object()

    server._hub_release(first)

    # Everything that file introduced is gone, and the counter is back where it began.
    assert refs.snapshot() == 0
    assert len(refs) == 0
    assert (bundle, first) not in server._hub_served
    assert (bundle, first) not in server._hub_send_checkpoint
    assert first not in server._hub_tree

    # So the next file reuses the same ref numbers rather than continuing past them.
    server._hub_send_checkpoint.setdefault((bundle, second), refs.snapshot())
    assert server._hub_send_checkpoint[(bundle, second)] == 0


def test_project_root_roots_ty_independently_of_relative_to(tmp_path, monkeypatch):
    """``projectRoot`` is where ty is rooted; ``relativeTo`` is the base source
    paths are made relative to. A caller whose generated ``ty.toml`` sits outside
    its source tree needs the two pointed at different directories."""
    import rewrite.rpc.server as server
    import rewrite.python.ty_client as ty_client_module

    sources = tmp_path / "src"
    sources.mkdir()
    (sources / "a.py").write_text("x = 1\n", encoding="utf-8")
    config_root = tmp_path / "cfg"
    config_root.mkdir()

    observed = {}

    class FakeTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            pass

        def initialize(self, project_root):
            observed["ty_root"] = project_root
            return True

        def shutdown(self):
            pass

    monkeypatch.setattr(ty_client_module, "TyTypesClient", FakeTyClient)

    def fake_parse_python_file(path, relative_to=None, ty_client=None, **_):
        observed["relative_to"] = relative_to
        return {"id": "parsed"}

    monkeypatch.setattr(server, "parse_python_file", fake_parse_python_file)

    result = server.handle_parse({
        "inputs": [{"path": str(sources / "a.py")}],
        "relativeTo": str(sources),
        "projectRoot": str(config_root),
    })

    assert result == ["parsed"]
    assert observed["ty_root"] == str(config_root)
    assert observed["relative_to"] == str(sources)


def test_project_language_level_comes_from_the_source_tree(tmp_path, monkeypatch):
    """``projectRoot`` may hold only a generated ``ty.toml``; the manifests declaring the
    project's Python version sit with the sources. That version also selects the py2 parser."""
    import rewrite.rpc.server as server
    import rewrite.python.ty_client as ty_client_module

    sources = tmp_path / "src"
    sources.mkdir()
    (sources / "pyproject.toml").write_text(
        '[project]\nname = "legacy"\nversion = "0.0.0"\nrequires-python = ">=2.7,<3"\n',
        encoding="utf-8")
    (sources / "app.py").write_text("print 'hello'\n", encoding="utf-8")
    config_root = tmp_path / "cfg"
    config_root.mkdir()

    observed = {}

    class FakeTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            observed["ty_python_version"] = python_version

        def initialize(self, project_root):
            return True

        def shutdown(self):
            pass

    monkeypatch.setattr(ty_client_module, "TyTypesClient", FakeTyClient)

    def fake_parse_python_file(path, relative_to=None, ty_client=None, **kw):
        observed["project_language_level"] = kw.get("project_language_level")
        return {"id": "parsed"}

    monkeypatch.setattr(server, "parse_python_file", fake_parse_python_file)

    server.handle_parse({
        "inputs": [{"path": str(sources / "app.py")}],
        "relativeTo": str(sources),
        "projectRoot": str(config_root),
    })

    assert observed["project_language_level"] == "2.7"


def test_inline_source_is_written_where_ty_is_rooted(tmp_path, monkeypatch):
    """The root ty is initialized at is ``projectRoot``, which the caller may point away
    from the sources."""
    import rewrite.rpc.server as server
    import rewrite.python.ty_client as ty_client_module

    sources = tmp_path / "src"
    sources.mkdir()
    ty_root = tmp_path / "cfg"
    ty_root.mkdir()

    observed = {}

    class FakeTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            pass

        def initialize(self, project_root):
            observed["ty_root"] = project_root
            return True

        def shutdown(self):
            pass

    monkeypatch.setattr(ty_client_module, "TyTypesClient", FakeTyClient)

    def fake_parse_python_source(source, path="<unknown>", relative_to=None, ty_client=None, **_):
        observed["path"] = path
        observed["relative_to"] = relative_to
        observed["content_at_parse"] = open(path, encoding="utf-8").read()
        return {"id": "inline"}

    monkeypatch.setattr(server, "parse_python_source", fake_parse_python_source)

    server.handle_parse({
        "inputs": [{"text": "x = 1\n", "sourcePath": "pkg/a.py"}],
        "relativeTo": str(sources),
        "projectRoot": str(ty_root),
    })

    assert observed["path"] == str(ty_root / "pkg" / "a.py")
    assert observed["content_at_parse"] == "x = 1\n"
    # The base passed alongside it keeps the reported source path the caller's own.
    assert observed["relative_to"] == observed["ty_root"]

    # The caller's directory is left as it was found; a later parse rooted here would
    # otherwise pick these up as project sources.
    assert not (ty_root / "pkg" / "a.py").exists()
    assert not (ty_root / "pkg").exists()


def test_consecutive_parses_each_use_their_own_project_root(tmp_path, monkeypatch):
    """One peer serves many parse calls in sequence, each naming its own ``projectRoot``.
    A ty client outliving a call would resolve later calls against the first one's config."""
    import rewrite.rpc.server as server
    import rewrite.python.ty_client as ty_client_module

    sources = tmp_path / "src"
    sources.mkdir()
    (sources / "a.py").write_text("x = 1\n", encoding="utf-8")
    roots = [tmp_path / "cfg-a", tmp_path / "cfg-b"]
    for r in roots:
        r.mkdir()

    initialized = []

    class FakeTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            pass

        def initialize(self, project_root):
            initialized.append(project_root)
            return True

        def shutdown(self):
            pass

    monkeypatch.setattr(ty_client_module, "TyTypesClient", FakeTyClient)
    monkeypatch.setattr(server, "parse_python_file",
                        lambda path, relative_to=None, ty_client=None, **kw: {"id": "parsed"})

    for root in roots:
        server.handle_parse({
            "inputs": [{"path": str(sources / "a.py")}],
            "relativeTo": str(sources),
            "projectRoot": str(root),
        })

    assert initialized == [str(roots[0]), str(roots[1])], \
        "each call roots ty at its own projectRoot; a client carried over unrooted " \
        "would leave later calls resolving against the first call's config"


def test_a_source_the_caller_already_had_survives_the_parse(tmp_path, monkeypatch):
    import rewrite.rpc.server as server
    import rewrite.python.ty_client as ty_client_module

    pkg = tmp_path / "pkg"
    pkg.mkdir()
    existing = pkg / "a.py"
    existing.write_text("original = 1\n", encoding="utf-8")

    class FakeTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            pass

        def initialize(self, project_root):
            return True

        def shutdown(self):
            pass

    monkeypatch.setattr(ty_client_module, "TyTypesClient", FakeTyClient)
    monkeypatch.setattr(server, "parse_python_source",
                        lambda source, path="<unknown>", relative_to=None, ty_client=None, **_: {"id": "inline"})

    server.handle_parse({
        "inputs": [{"text": "replaced = 2\n", "sourcePath": "pkg/a.py"}],
        "relativeTo": str(tmp_path),
    })

    assert existing.exists(), "a file the server did not create must not be removed"
    assert pkg.exists()


def test_source_path_is_not_relativized_against_an_inferred_project_root(tmp_path, monkeypatch):
    """Without a ``relativeTo`` the host's other parsers keep its input paths as given,
    so an inferred project root may only root ty, not rebase the LST's source path."""
    import rewrite.rpc.server as server
    import rewrite.python.ty_client as ty_client_module
    from pathlib import Path

    # given
    (tmp_path / "pyproject.toml").write_text('[project]\nname = "demo"\n', encoding="utf-8")
    source_path = tmp_path / "demo" / "http.py"

    observed = {}

    class FakeTyClient:
        def __init__(self, virtual_env=None, python_version=None):
            pass

        def initialize(self, project_root):
            observed["ty_root"] = project_root
            return True

        def shutdown(self):
            pass

    monkeypatch.setattr(ty_client_module, "TyTypesClient", FakeTyClient)

    parse_python_source = server.parse_python_source

    def untyped_parse_python_source(source, path="<unknown>", relative_to=None, ty_client=None, **kw):
        return parse_python_source(source, path, relative_to, None, **kw)

    monkeypatch.setattr(server, "parse_python_source", untyped_parse_python_source)

    # when
    ids = server.handle_parse({"inputs": [{"text": "x = 1\n", "sourcePath": str(source_path)}]})

    # then
    assert server.local_objects[ids[0]].source_path == Path(source_path)
    assert observed["ty_root"] == str(tmp_path)


def test_generate_names_a_python_file_by_its_java_type(monkeypatch):
    """The host builds each generated file from the type the response names, so a Python source
    file has to be named as the Java `Py$CompilationUnit` it is registered as. Named by its
    Python class, the host read it as some other object and failed with `Expected
    END_OF_OBJECT`, so no file a Python scanning recipe generated ever reached the run."""
    import ast
    from pathlib import Path

    import rewrite.rpc.server as server
    from rewrite import CategoryDescriptor, ScanningRecipe
    from rewrite.marketplace import RecipeMarketplace
    from rewrite.python._parser_visitor import ParserVisitor

    class _WritesAModule(ScanningRecipe):
        @property
        def name(self): return "org.example.WritesAModule"
        @property
        def display_name(self): return "Writes a module"
        @property
        def description(self): return "Generates one Python source file."

        def initial_value(self, ctx): return None

        def scanner(self, acc):
            from rewrite.visitor import TreeVisitor
            return TreeVisitor.noop()

        def generate(self, acc, ctx):
            source = "x = 1\n"
            cu = ParserVisitor(source, None, None).visit_Module(ast.parse(source))
            return [cu.replace(_source_path=Path("pkg/generated.py"))]

    marketplace = RecipeMarketplace()
    marketplace.install(_WritesAModule, [CategoryDescriptor(display_name="Test")])
    monkeypatch.setattr(server, "_marketplace", marketplace)

    prepared = server.handle_prepare_recipe({"id": "org.example.WritesAModule"})
    response = server.handle_generate({"id": prepared["id"]})

    assert response["sourceFileTypes"] == ["org.openrewrite.python.tree.Py$CompilationUnit"]


def _recipe_class(recipe_name):
    from rewrite import Recipe

    class _R(Recipe):
        @property
        def name(self): return recipe_name
        @property
        def display_name(self): return recipe_name
        @property
        def description(self): return "r"
    return _R


def test_a_failed_built_in_activation_leaves_no_marketplace_behind(monkeypatch):
    import rewrite
    import rewrite.discovery as discovery
    import rewrite.rpc.server as server
    from rewrite import CategoryDescriptor
    from rewrite.discovery import RecipeAttribution

    # given
    def activate(marketplace):
        marketplace.install(_recipe_class("org.openrewrite.python.Partial"), [CategoryDescriptor(display_name="Python")])
        raise RuntimeError("built-in recipe failed to load")

    monkeypatch.setattr(server, "_marketplace", None)
    monkeypatch.setattr(server, "_attribution", RecipeAttribution())
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_recipe_install_dir", None)
    monkeypatch.setattr(discovery, "entry_points", lambda group: [])
    monkeypatch.setattr(rewrite, "activate", activate)

    # when
    with pytest.raises(RuntimeError, match="built-in recipe failed to load"):
        server._get_marketplace()

    # then
    assert server._marketplace is None


def test_install_of_a_package_whose_entry_point_fails_partway_registers_nothing(monkeypatch):
    import importlib.metadata

    import rewrite.rpc.server as server
    from rewrite import CategoryDescriptor
    from rewrite.discovery import RecipeAttribution
    from rewrite.marketplace import RecipeMarketplace

    # given
    def activate(marketplace):
        marketplace.install(_recipe_class("org.example.Partial"), [CategoryDescriptor(display_name="Test")])
        raise RuntimeError("second recipe failed to load")

    class _EP:
        name = "partial-recipes"
        value = "partial_recipes:activate"
        dist = type("Dist", (), {"name": "partial-recipes"})()

        def load(self):
            return activate

    marketplace = RecipeMarketplace()
    attribution = RecipeAttribution()
    monkeypatch.setattr(server, "_marketplace", marketplace)
    monkeypatch.setattr(server, "_attribution", attribution)
    monkeypatch.setattr(server, "_recipe_install_dir", None)
    monkeypatch.setattr(importlib.metadata, "entry_points", lambda group: [_EP()])

    # when
    with pytest.raises(RuntimeError, match="second recipe failed to load"):
        server.handle_install_recipes({"recipes": {"packageName": "partial-recipes"}})

    # then
    assert marketplace.all_recipes() == []
    assert attribution.recipes_for("partial-recipes") == set()
