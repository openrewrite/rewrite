import pytest

from rewrite.rpc.facade import Facade


class _FakeChildren:
    def __init__(self):
        self.calls = []
        self.data_table_store = None
        self._owner = {"pkg.R": "pkg"}

    def set_data_table_store(self, params):
        self.data_table_store = params

    def install(self, bundle, spec, force=False, attribution_name=None):
        self.calls.append(("install", bundle, spec, force, attribution_name))
        return [{"descriptor": {"name": "pkg.R"}}]

    def resolved_version(self, bundle):
        return "1.0.5"          # what pip resolved — deliberately != the requested "1.0"

    def marketplace(self):
        return [{"descriptor": {"name": "pkg.R"}}]

    def owner(self, name):
        return self._owner.get(name)

    def hosts(self, bundle):
        return False

    def hosting(self):
        return False

    def hosts_every_bundle(self):
        return False

    def request(self, bundle, method, params):
        self.calls.append(("request", bundle, method))
        if method == "PrepareRecipe":
            return {
                "id": "prep-1",
                "editVisitor": "edit:prep-1",
                "scanVisitor": "scan:prep-1",
                "recipeList": [{"id": "prep-2", "editVisitor": "edit:prep-2", "recipeList": []}],
            }
        if method == "BatchVisit":
            # record which visitors this child received, and echo one result per visitor
            vs = [v["visitor"] for v in params.get("visitors", [])]
            self.calls.append(("batch", bundle, vs))
            return {"results": [{"visitor": v} for v in vs]}
        return {"ok": method}


def test_facade_install_marketplace_prepare_visit_generate_routing():
    children = _FakeChildren()
    f = Facade(children)

    # install a package spec -> bundle keyed by package name; version reported is the RESOLVED one
    resp = f.install_recipes({"recipes": {"packageName": "pkg", "version": "1.0"}})
    assert resp == {"recipesInstalled": 1, "version": "1.0.5"}
    # registry spec: no force, no attribution override (recipes carry the distribution's own name)
    assert children.calls[0] == ("install", "pkg", "pkg==1.0", False, None)

    # marketplace served from the merged cache
    assert f.get_marketplace({}) == [{"descriptor": {"name": "pkg.R"}}]

    # prepare routes to the owning child and registers visitor/recipe ownership (root + nested)
    prep = f.prepare_recipe({"id": "pkg.R"})
    assert prep["id"] == "prep-1"

    # visit routes by visitor name to the child that prepared it (nested included)
    assert f.visit({"visitor": "edit:prep-1"}) == {"ok": "Visit"}
    assert f.visit({"visitor": "edit:prep-2"}) == {"ok": "Visit"}

    # generate routes by prepared-recipe id
    assert f.generate({"id": "prep-2"}) == {"ok": "Generate"}

    # SetDataTableStore is broadcast to the children (recipes emit rows there), not kept on the facade
    assert f.set_data_table_store({"kind": "CSV", "outputDir": "/out"}) is True
    assert children.data_table_store == {"kind": "CSV", "outputDir": "/out"}


def test_facade_installs_a_local_path_by_resolved_distribution_name(tmp_path):
    src = tmp_path / "my-recipes"
    src.mkdir()
    (src / "pyproject.toml").write_text('[project]\nname = "my-local-recipes"\nversion = "0.1.0"\n')

    children = _FakeChildren()
    f = Facade(children)
    resp = f.install_recipes({"recipes": str(src)})

    # filtered by the resolved dist name, but force-reinstalled and attributed to the supplied path
    assert children.calls[0] == ("install", "my-local-recipes", str(src), True, str(src))
    assert resp == {"recipesInstalled": 1, "version": "1.0.5"}


def test_facade_rejects_a_local_path_without_a_resolvable_name(tmp_path):
    empty = tmp_path / "no-metadata"
    empty.mkdir()
    f = Facade(_FakeChildren())
    try:
        f.install_recipes({"recipes": str(empty)})
        assert False, "expected a ValueError for an unresolvable local path"
    except ValueError as e:
        assert "distribution name" in str(e)


def test_facade_batch_visit_splits_consecutive_runs_across_bundles():
    children = _FakeChildren()
    f = Facade(children)
    # visitors owned by two different bundles; the scheduler batches them across recipes
    f._bundle_by_visitor.update({"edit:a1": "A", "edit:a2": "A", "edit:b1": "B"})

    resp = f.batch_visit({"treeId": "T", "visitors": [
        {"visitor": "edit:a1"}, {"visitor": "edit:a2"}, {"visitor": "edit:b1"}]})

    # per-visitor results returned in the original order
    assert resp == {"results": [{"visitor": "edit:a1"}, {"visitor": "edit:a2"}, {"visitor": "edit:b1"}]}
    # dispatched as maximal consecutive same-owner runs: A gets [a1,a2], then B gets [b1]
    batches = [c for c in children.calls if c[0] == "batch"]
    assert batches == [("batch", "A", ["edit:a1", "edit:a2"]), ("batch", "B", ["edit:b1"])]


def test_facade_batch_visit_re_splits_when_owners_alternate():
    children = _FakeChildren()
    f = Facade(children)
    f._bundle_by_visitor.update({"edit:a": "A", "edit:b": "B"})
    f.batch_visit({"treeId": "T", "visitors": [
        {"visitor": "edit:a"}, {"visitor": "edit:b"}, {"visitor": "edit:a"}]})
    batches = [c for c in children.calls if c[0] == "batch"]
    assert batches == [("batch", "A", ["edit:a"]), ("batch", "B", ["edit:b"]), ("batch", "A", ["edit:a"])]


class _EditingChildren(_FakeChildren):
    """Every BatchVisit reports that its visitors modified the tree."""
    def __init__(self, modified=True):
        super().__init__()
        self._modified = modified

    def request(self, bundle, method, params):
        if method == "BatchVisit":
            vs = [v["visitor"] for v in params.get("visitors", [])]
            self.calls.append(("batch", bundle, vs))
            return {"results": [{"visitor": v, "modified": self._modified} for v in vs]}
        if method == "Visit":
            self.calls.append(("visit", bundle, params.get("visitor")))
            return {"modified": self._modified}
        return super().request(bundle, method, params)


def test_cross_bundle_batch_pulls_each_bundles_edit_into_the_hub_in_order():
    children = _EditingChildren()
    pulls = []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)))
    f._bundle_by_visitor.update({"edit:a": "A", "edit:b": "B"})

    f.batch_visit({"treeId": "T", "sourceFileType": "py",
                   "visitors": [{"visitor": "edit:a"}, {"visitor": "edit:b"}]})

    # dispatched as consecutive same-owner runs
    assert [c for c in children.calls if c[0] == "batch"] == [
        ("batch", "A", ["edit:a"]), ("batch", "B", ["edit:b"])]
    # each run's edit is pulled into the facade's tree in order, so B starts from A's result
    assert pulls == [("A", "T", "py"), ("B", "T", "py")]


def test_single_visit_pulls_its_edit_into_the_hub():
    children = _EditingChildren()
    pulls = []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)))
    f._bundle_by_visitor["edit:a"] = "A"

    f.visit({"visitor": "edit:a", "treeId": "T", "sourceFileType": "py"})

    assert pulls == [("A", "T", "py")]


def test_single_visit_does_not_pull_when_nothing_changed():
    children = _EditingChildren(modified=False)
    pulls = []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)))
    f._bundle_by_visitor["edit:a"] = "A"

    f.visit({"visitor": "edit:a", "treeId": "T", "sourceFileType": "py"})

    assert pulls == []


def test_single_bundle_batch_still_pulls_its_edit_into_the_hub():
    children = _EditingChildren()
    pulls = []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)))
    f._bundle_by_visitor.update({"edit:a1": "A", "edit:a2": "A"})

    f.batch_visit({"treeId": "T", "sourceFileType": "py",
                   "visitors": [{"visitor": "edit:a1"}, {"visitor": "edit:a2"}]})

    # one run, but the facade still owns the tree so it pulls the result back
    assert [c for c in children.calls if c[0] == "batch"] == [("batch", "A", ["edit:a1", "edit:a2"])]
    assert pulls == [("A", "T", "py")]


def test_unmodified_run_is_not_pulled():
    children = _EditingChildren(modified=False)
    pulls = []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)))
    f._bundle_by_visitor.update({"edit:a": "A"})

    f.batch_visit({"treeId": "T", "visitors": [{"visitor": "edit:a"}]})

    assert pulls == []  # nothing changed -> nothing to fetch back


def test_handle_request_answers_print_from_the_facades_own_tree(monkeypatch, tmp_path):
    import rewrite.rpc.server as server

    class _FakeFacade:
        def routes_to_children(self): return True
        def get_marketplace(self, params): ...
        def install_recipes(self, params): ...
        def prepare_recipe(self, params): ...
        def set_data_table_store(self, params): ...
        def visit(self, params): ...
        def batch_visit(self, params): ...
        def generate(self, params): ...

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _FakeFacade())
    monkeypatch.setattr(server, "handle_print", lambda p: "local-print")

    # a tree the facade already holds is served from its own copy, no acquire needed
    acquired = []
    monkeypatch.setattr(server, "_hub_acquire", lambda oid, sft: acquired.append(oid))
    monkeypatch.setitem(server._hub_tree, "T1", object())
    assert server.handle_request("Print", {"treeId": "T1", "sourceFileType": "py"}) == "local-print"
    assert acquired == []

    # one it doesn't hold yet is acquired here, at the top level, then served locally
    assert server.handle_request("Print", {"treeId": "other", "sourceFileType": "py"}) == "local-print"
    assert acquired == ["other"]


def test_handle_request_does_not_acquire_non_tree_objects(monkeypatch, tmp_path):
    import rewrite.rpc.server as server

    class _FakeFacade:
        def routes_to_children(self): return True
        def get_marketplace(self, params): ...
        def install_recipes(self, params): ...
        def prepare_recipe(self, params): ...
        def set_data_table_store(self, params): ...
        def visit(self, params): ...
        def batch_visit(self, params): ...
        def generate(self, params): ...

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _FakeFacade())
    monkeypatch.setattr(server, "handle_get_object", lambda p: "local-get")

    acquired = []
    monkeypatch.setattr(server, "_hub_acquire", lambda oid, sft: acquired.append(oid))

    # The execution context: fetched by id, no sourceFileType.
    assert server.handle_request("GetObject", {"id": "ctx-1"}) == "local-get"
    assert acquired == []

    # A tree carries its type and is still acquired.
    assert server.handle_request("GetObject", {"id": "tree-1", "sourceFileType": "py"}) == "local-get"
    assert acquired == ["tree-1"]


def test_each_visit_starts_from_the_tree_java_holds_now(monkeypatch, tmp_path):
    import rewrite.rpc.server as server

    visited = []

    class _FakeFacade:
        def routes_to_children(self): return True
        def get_marketplace(self, params): ...
        def install_recipes(self, params): ...
        def prepare_recipe(self, params): ...
        def set_data_table_store(self, params): ...
        def generate(self, params): ...

        def visit(self, params):
            visited.append(server._hub_tree[params["treeId"]])
            return {"modified": False}

        def batch_visit(self, params):
            visited.append(server._hub_tree[params["treeId"]])
            return {"results": []}

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _FakeFacade())
    _isolated_hub(monkeypatch, server)

    # A Java recipe edits the file between the two requests.
    java_versions = [object(), object()]
    from_java = iter(java_versions)
    monkeypatch.setattr(server, "get_object_from_java", lambda obj_id, source_file_type=None: next(from_java))

    server.handle_request("Visit", {"treeId": "T", "sourceFileType": "py", "visitor": "edit:a"})
    server.handle_request("BatchVisit", {"treeId": "T", "sourceFileType": "py", "visitors": [{"visitor": "edit:b"}]})

    assert visited == java_versions


def test_handle_request_routes_to_facade_in_facade_mode(monkeypatch, tmp_path):
    import rewrite.rpc.server as server

    routed = {}

    class _FakeFacade:
        def routes_to_children(self): return True

        def get_marketplace(self, params):
            routed["marketplace"] = True
            return ["facade-rows"]

        def install_recipes(self, params):
            routed["install"] = params
            return {"recipesInstalled": 0, "version": None}

        def prepare_recipe(self, params): ...
        def batch_visit(self, params): ...
        def set_data_table_store(self, params):
            routed["store"] = params
            return True
        def visit(self, params): ...
        def generate(self, params): ...

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _FakeFacade())

    assert server.handle_request("GetMarketplace", {}) == ["facade-rows"]
    # SetDataTableStore routes to the facade (which broadcasts to children) in facade mode
    assert server.handle_request("SetDataTableStore", {"kind": "CSV"}) is True
    assert routed["store"] == {"kind": "CSV"}
    assert routed.get("marketplace") is True

    r = {"recipes": {"packageName": "pkg"}}
    assert server.handle_request("InstallRecipes", r) == {"recipesInstalled": 0, "version": None}
    assert routed["install"] == r


def test_hub_release_rolls_each_childs_ref_table_back_in_lockstep():
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    server._hub_tree["T"] = object()
    server._hub_served[("A", "T")] = object()
    # child A had 2 refs in each direction before this file, then the file introduced 3 and 4
    refs = server._hub_send_refs["A"] = ReferenceMap()
    survivors = [object(), object()]
    for obj in survivors + [object(), object()]:
        refs.create(obj)
    server._hub_send_checkpoint[("A", "T")] = 2
    recv = server._hub_recv_refs["A"] = {i: object() for i in range(1, 5)}
    kept = {i: recv[i] for i in (1, 2)}
    server._hub_recv_checkpoint[("A", "T")] = 2

    server._hub_release("T")

    # only the refs this file introduced are dropped; the pre-file ones survive
    assert [refs.get(obj) for obj in survivors] == [1, 2]
    assert len(refs) == 2
    assert refs.snapshot() == 2                     # counter rewound so the next file re-ADDs
    assert recv == kept
    assert "T" not in server._hub_tree
    assert ("A", "T") not in server._hub_served
    assert ("A", "T") not in server._hub_send_checkpoint
    assert ("A", "T") not in server._hub_recv_checkpoint


class _PreconditionChildren(_FakeChildren):
    def request(self, bundle, method, params):
        if method == "PrepareRecipe":
            return {
                "id": "prep-1",
                "editVisitor": "edit:prep-1",
                "editPreconditions": [{"visitorName": "edit:precond-1", "visitorOptions": None}],
                "scanPreconditions": [{"visitorName": "scan:precond-2", "visitorOptions": None}],
                "recipeList": [],
            }
        return super().request(bundle, method, params)


def test_precondition_visitors_route_to_the_child_that_prepared_them():
    children = _PreconditionChildren()
    f = Facade(children)
    f.prepare_recipe({"id": "pkg.R"})

    assert f.visit({"visitor": "edit:precond-1"}) == {"ok": "Visit"}
    assert f.visit({"visitor": "scan:precond-2"}) == {"ok": "Visit"}


# --- built-in (service) visitors -------------------------------------------------------------
#
# Built-in visitors like AutoFormatVisitor/AddImport belong to no recipe bundle, so instead of
# failing with "No child owns visitor" the facade runs them itself against the working tree.

_AUTO_FORMAT = "org.openrewrite.python.format.AutoFormatVisitor"
_ADD_IMPORT = "org.openrewrite.python.AddImport"


def _local_facade(children, ran):
    return Facade(
        children,
        local_visit=lambda items, params: [
            ran.append((i["visitor"], i.get("visitorOptions"), params.get("treeId")))
            or {"modified": True, "deleted": False, "hasNewMessages": False, "searchResultIds": []}
            for i in items
        ],
        is_local_visitor=lambda name: name in (_AUTO_FORMAT, _ADD_IMPORT),
    )


def test_single_visit_of_a_built_in_visitor_runs_on_the_facade():
    children = _EditingChildren()
    ran = []
    f = _local_facade(children, ran)

    resp = f.visit({"visitor": _ADD_IMPORT, "treeId": "T", "sourceFileType": "py",
                    "visitorOptions": {"module": "collections.abc", "name": "Iterable"}})

    assert resp == {"modified": True}
    # the options reach the visitor, and no child was asked to do anything
    assert ran == [(_ADD_IMPORT, {"module": "collections.abc", "name": "Iterable"}, "T")]
    assert children.calls == []


def test_batch_visit_interleaves_built_ins_with_bundle_owned_visitors_in_order():
    children = _EditingChildren()
    ran = []
    f = _local_facade(children, ran)
    f._bundle_by_visitor.update({"edit:a": "A", "edit:b": "B"})

    resp = f.batch_visit({"treeId": "T", "sourceFileType": "py", "visitors": [
        {"visitor": "edit:a"}, {"visitor": _AUTO_FORMAT}, {"visitor": "edit:b"}]})

    # one result per visitor, in the order the host asked for them
    assert len(resp["results"]) == 3
    assert [r.get("visitor") for r in resp["results"]] == ["edit:a", None, "edit:b"]
    # the built-in ran on the facade, between the two children
    assert ran == [(_AUTO_FORMAT, None, "T")]
    assert [c for c in children.calls if c[0] == "batch"] == [
        ("batch", "A", ["edit:a"]), ("batch", "B", ["edit:b"])]


def _parse_python(source: str):
    import ast
    from rewrite.python._parser_visitor import ParserVisitor
    return ParserVisitor(source, None, None).visit_Module(ast.parse(source))


def _print_python(cu) -> str:
    from rewrite.python.printer import PythonPrinter, PrintOutputCapture
    return PythonPrinter().print(cu, PrintOutputCapture(None))


def _isolated_hub(monkeypatch, server):
    """Fresh hub state so this test neither sees nor leaves module-global tables."""
    for name in ("_hub_tree", "_hub_served", "_hub_send_refs", "_hub_recv_refs",
                 "_hub_send_checkpoint", "_hub_recv_checkpoint", "_hub_last_served", "local_objects",
                 "_ref_checkpoints", "_local_ref_checkpoints"):
        monkeypatch.setattr(server, name, {})
    monkeypatch.setattr(server, "_hub_deleted", set())


def test_local_visit_advances_the_hub_tree_and_the_next_serve_carries_it_to_the_child(monkeypatch):
    """A built-in visitor runs against the facade's own tree, so the only way its edit reaches a
    child is the next _hub_serve_child diff. That works because _hub_local_visit advances _hub_tree
    but deliberately leaves _hub_served alone: _hub_served is the "before" each child's diff is
    generated against, so keeping it at the pre-edit tree is what makes the delta include the edit.
    If it were updated here the facade would think the child already had this tree and serve a
    no-op, and the child would visit a stale file."""
    import rewrite.rpc.server as server

    cu = _parse_python("x = 1\n")
    tree_id, sft, bundle = str(cu.id), "org.openrewrite.python.tree.Py$CompilationUnit", "pkg"

    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "get_object_from_java",
                        lambda obj_id, source_file_type=None: cu if obj_id == tree_id else None)

    assert server._hub_acquire(tree_id, sft) is cu

    # The child is served the pre-edit tree in full.
    full = server._hub_serve_child(bundle, tree_id, sft)
    assert server._hub_served[(bundle, tree_id)] is cu

    results = server._hub_local_visit(
        [{"visitor": _ADD_IMPORT,
          "visitorOptions": {"module": "collections.abc", "name": "Iterable",
                             "only_if_referenced": False}}],
        {"treeId": tree_id, "sourceFileType": sft})

    assert results == [{"modified": True, "deleted": False,
                        "hasNewMessages": False, "searchResultIds": []}]

    # The facade's tree advanced...
    edited = server._hub_tree[tree_id]
    assert edited is not cu
    assert _print_python(edited) == "from collections.abc import Iterable\nx = 1\n"
    assert server.local_objects[tree_id] is edited
    # ...while what the child was last served did not, so the next diff still has an edit to carry.
    assert server._hub_served[(bundle, tree_id)] is cu

    delta = server._hub_serve_child(bundle, tree_id, sft)
    # A diff against what the child already holds (CHANGE at the root, not a second full ADD)
    # carrying the added import and nothing else.
    assert full[0]["state"] == "ADD" and delta[0]["state"] == "CHANGE"
    added = [d.get("valueType") for d in delta if d["state"] == "ADD"]
    assert "org.openrewrite.python.tree.Py$MultiImport" in added
    values = [d.get("value") for d in delta]
    assert "collections" in values and "abc" in values and "Iterable" in values
    assert server._hub_served[(bundle, tree_id)] is edited

    # And with nothing further edited, the same child is served a pure no-op — which is what the
    # assertions above would degrade into if _hub_served were advanced by the local visit.
    noop = server._hub_serve_child(bundle, tree_id, sft)
    assert {d["state"] for d in noop} == {"NO_CHANGE", "END_OF_OBJECT"}


def test_an_edit_java_fetched_from_the_facade_survives_the_next_refetch(monkeypatch, tmp_path):
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    cu = _parse_python("x = 1\n")
    tree_id, sft = str(cu.id), "org.openrewrite.python.tree.Py$CompilationUnit"

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", Facade(_FakeChildren(), local_visit=server._hub_local_visit,
                                                  is_local_visitor=server._hub_is_local_visitor))
    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "remote_objects", {tree_id: cu})  # Java holds this side's parse
    monkeypatch.setattr(server, "local_refs", ReferenceMap())
    monkeypatch.setattr(server, "remote_refs", {})
    monkeypatch.setattr(server, "_last_sent", [])
    # Java makes no edit of its own.
    monkeypatch.setattr(server, "send_request",
                        lambda method, params: [{"state": "NO_CHANGE"}, {"state": "END_OF_OBJECT"}])

    visit = {"treeId": tree_id, "sourceFileType": sft, "visitor": _ADD_IMPORT,
             "visitorOptions": {"module": "collections.abc", "name": "Iterable", "only_if_referenced": False}}
    assert server.handle_request("Visit", visit) == {"modified": True}
    edited = server._hub_tree[tree_id]
    server.handle_request("GetObject", {"id": tree_id, "sourceFileType": sft})

    server.handle_request("Visit", visit)

    assert server._hub_tree[tree_id] is edited


def test_a_built_in_visitor_that_deletes_the_file_releases_it_from_the_hub(monkeypatch):
    """A built-in visitor may delete the file outright. The facade drops the tree and forgets what
    each child was served, but leaves ref numbering alone: no Evict was broadcast, so each child
    still holds this file's refs and rewinding ours would strand the ones it goes on to cite.
    Nothing after the delete may run, and the child must be told DELETE, not served a resurrected
    tree."""
    import rewrite.rpc.server as server
    from rewrite.python.visitor import PythonVisitor

    ran_after = []

    class _Delete(PythonVisitor):
        def visit_compilation_unit(self, cu, p):
            return None

    class _Later(PythonVisitor):
        def visit_compilation_unit(self, cu, p):
            ran_after.append(cu)
            return cu

    cu = _parse_python("x = 1\n")
    tree_id, sft, bundle = str(cu.id), "org.openrewrite.python.tree.Py$CompilationUnit", "pkg"

    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "get_object_from_java",
                        lambda obj_id, source_file_type=None: cu if obj_id == tree_id else None)
    monkeypatch.setattr(server, "_VISITOR_REGISTRY",
                        {"Delete": lambda options: _Delete(), "Later": lambda options: _Later()})

    server._hub_acquire(tree_id, sft)
    server._hub_serve_child(bundle, tree_id, sft)      # child now holds this file and its refs
    assert server._hub_send_refs[bundle].snapshot() > 0

    results = server._hub_local_visit([{"visitor": "Delete"}, {"visitor": "Later"}],
                                      {"treeId": tree_id, "sourceFileType": sft})

    # The delete is reported, and it short-circuits the rest of the batch.
    assert results == [{"modified": True, "deleted": True,
                        "hasNewMessages": False, "searchResultIds": []}]
    assert ran_after == []

    # The facade no longer owns the file, while the child's ref numbering stands until its Evict.
    assert tree_id not in server._hub_tree
    assert (bundle, tree_id) not in server._hub_served
    assert (bundle, tree_id) in server._hub_send_checkpoint
    assert server._hub_send_refs[bundle].snapshot() > 0

    # So a child asking for it again is told the file is gone rather than served a stale tree.
    assert server._hub_serve_child(bundle, tree_id, sft) == [
        {"state": "DELETE"}, {"state": "END_OF_OBJECT"}]


def test_an_unknown_visitor_is_still_an_error():
    f = _local_facade(_EditingChildren(), [])
    try:
        f.visit({"visitor": "edit:nobody", "treeId": "T"})
        assert False, "expected a ValueError for a visitor no child owns"
    except ValueError as e:
        assert "No child owns visitor" in str(e)


class _HostingChildren(_FakeChildren):
    """``pkg`` runs in this process and ``other`` behind a child."""

    def __init__(self):
        super().__init__()
        self._owner = {"pkg.R": "pkg", "other.R": "other"}

    def hosts(self, bundle):
        return bundle == "pkg"

    def hosting(self):
        return True


def test_a_hosted_bundles_recipes_run_here_beside_a_childs():
    children = _HostingChildren()
    ran, generated = [], []
    f = Facade(children,
               local_visit=lambda items, params: [
                   ran.append(i["visitor"]) or {"modified": False} for i in items],
               # never registered with the facade, as when prepared before any child existed
               is_local_visitor=lambda name: name == "edit:here",
               local_prepare=lambda params: {"id": "here", "editVisitor": "edit:here"},
               local_generate=lambda params: generated.append(params["id"]) or {"ids": []})

    assert f.prepare_recipe({"id": "pkg.R"})["editVisitor"] == "edit:here"
    assert f.prepare_recipe({"id": "pkg.R.sub"})["editVisitor"] == "edit:here"
    f.prepare_recipe({"id": "other.R"})  # the child's prep-1

    f.batch_visit({"treeId": "T", "visitors": [{"visitor": "edit:here"}, {"visitor": "edit:prep-1"}]})
    f.generate({"id": "here"})
    f.generate({"id": "prep-1"})

    assert ran == ["edit:here"] and generated == ["here"]
    assert [c for c in children.calls if c[0] == "request"] == [
        ("request", "other", "PrepareRecipe"), ("request", "other", "BatchVisit"),
        ("request", "other", "Generate")]


def test_a_local_visit_reports_the_search_results_it_adds(monkeypatch):
    import rewrite.rpc.server as server
    from rewrite.markers import SearchResult
    from rewrite.python.visitor import PythonVisitor

    class _Mark(PythonVisitor):
        def visit_compilation_unit(self, cu, p):
            return SearchResult.found(cu)

    cu = _parse_python("x = 1\n")
    tree_id, sft = str(cu.id), "org.openrewrite.python.tree.Py$CompilationUnit"
    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "get_object_from_java",
                        lambda obj_id, source_file_type=None: cu if obj_id == tree_id else None)
    monkeypatch.setattr(server, "_VISITOR_REGISTRY", {"Mark": lambda options: _Mark()})

    results = server._hub_local_visit([{"visitor": "Mark"}, {"visitor": "Mark"}],
                                      {"treeId": tree_id, "sourceFileType": sft})

    marker = next(m for m in server._hub_tree[tree_id].markers.markers if isinstance(m, SearchResult))
    assert [r["searchResultIds"] for r in results] == [[str(marker.id)], []]


class _RefUsingChild:
    """A child bundle as a real RPC peer: one persistent send ref map toward the hub, so the second
    edit that reuses a type the first edit already sent cites it as a bare ref."""

    def __init__(self, edits):
        from rewrite.rpc.reference import ReferenceMap
        self._edits = edits                 # obj_id -> the tree this child's visitors produced
        self.refs = ReferenceMap()

    def request(self, bundle, method, params):
        import rewrite.rpc.server as server
        from rewrite.rpc.send_queue import RpcSendQueue

        obj_id = params["id"]
        before = server._hub_served[(bundle, obj_id)]
        return RpcSendQueue(params["sourceFileType"], self.refs).generate(self._edits[obj_id], before)


def test_the_hub_resolves_a_back_reference_a_childs_earlier_edit_assigned(monkeypatch):
    import rewrite.rpc.server as server

    sft, bundle = "org.openrewrite.python.tree.Py$CompilationUnit", "pkg"
    # Both edits add a statement whose literal carries the same primitive type, which is what the
    # child sends once and cites thereafter.
    files = {_parse_python("x = 1\n"): _parse_python("x = 1\ny = 2\n"),
             _parse_python("q = 3\n"): _parse_python("q = 3\nr = 4\n")}
    trees = {str(before.id): before for before in files}
    edits = {str(before.id): after for before, after in files.items()}

    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "get_object_from_java",
                        lambda obj_id, source_file_type=None: trees.get(obj_id))

    children = _RefUsingChild(edits)
    for tree_id in trees:
        server._hub_acquire(tree_id, sft)
        server._hub_serve_child(bundle, tree_id, sft)
        server._hub_pull_child_edit(children, bundle, tree_id, sft)

    assert [_print_python(server._hub_tree[tree_id]) for tree_id in trees] == [
        "x = 1\ny = 2\n", "q = 3\nr = 4\n"]


def test_facade_visit_checkpoints_its_own_ref_tables_so_evict_rolls_them_back(monkeypatch, tmp_path):
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    class _RefGrowingFacade:
        def routes_to_children(self): return True
        def get_marketplace(self, params): ...
        def install_recipes(self, params): ...
        def prepare_recipe(self, params): ...
        def set_data_table_store(self, params): ...
        def batch_visit(self, params): ...
        def generate(self, params): ...

        def evict(self, params):
            return True

        def visit(self, params):
            server.local_refs.create(object())  # what handle_get_object's response assigns
            return {"modified": True}

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _RefGrowingFacade())

    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "local_refs", ReferenceMap())
    monkeypatch.setattr(server, "remote_refs", {})

    # an earlier file's refs, which this file's eviction must leave alone
    kept = object()
    server.local_refs.create(kept)
    server.remote_refs[1] = object()

    def _fake_get_object_from_java(obj_id, source_file_type):
        server.remote_refs[2] = object()  # the tree Java sends for this file
        return object()

    monkeypatch.setattr(server, "get_object_from_java", _fake_get_object_from_java)

    server.handle_request("Visit", {"treeId": "T", "sourceFileType": "py", "visitor": "edit:1"})
    server.handle_request("Evict", {"id": "T"})

    assert server.local_refs.get(kept) == 1
    assert server.local_refs.snapshot() == 1
    assert sorted(server.remote_refs) == [1]


def test_reset_clears_the_hub_tables_too(monkeypatch):
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    _isolated_hub(monkeypatch, server)
    tree = object()
    server._hub_tree["T"] = tree
    server._hub_served[("A", "T")] = tree
    server._hub_send_refs["A"] = ReferenceMap()
    server._hub_send_refs["A"].create(object())
    server._hub_recv_refs["A"] = {1: object()}
    server._hub_send_checkpoint[("A", "T")] = 0
    server._hub_recv_checkpoint[("A", "T")] = -1
    server._hub_deleted.add("D")

    server.handle_reset({})

    assert not server._hub_deleted
    assert not server._hub_tree
    assert not server._hub_served
    assert not server._hub_send_refs
    assert not server._hub_recv_refs
    assert not server._hub_send_checkpoint
    assert not server._hub_recv_checkpoint


def test_reset_reaches_the_children(monkeypatch, tmp_path):
    import rewrite.rpc.server as server

    broadcast = []

    class _FakeChildren(_EditingChildren):
        def broadcast_reset(self, params):
            broadcast.append(params)

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", Facade(_FakeChildren()))
    _isolated_hub(monkeypatch, server)

    assert server.handle_request("Reset", {}) is True

    # The hub's per-bundle ref maps and the child's own are two ends of one table: dropping only
    # the hub's would leave the child citing ids the hub can no longer resolve.
    assert broadcast == [{}]


def test_reset_drops_a_half_drained_dependency_types_page(monkeypatch):
    import rewrite.rpc.server as server

    monkeypatch.setattr(server, "_dependency_types_pending", {("attrs", "23.1", (3, 12)): [{"a": 1}]})
    # In-flight call bookkeeping is owned by send_request's finally, and Reset is served from
    # inside that machinery, so clearing it here would strand an outer frame's response.
    monkeypatch.setattr(server, "_awaiting_ids", {7})
    monkeypatch.setattr(server, "_pending_responses", {7: {"id": 7}})

    server.handle_reset({})

    assert not server._dependency_types_pending
    assert server._awaiting_ids == {7}
    assert server._pending_responses == {7: {"id": 7}}


def test_a_childs_delete_is_forgotten_without_disturbing_ref_numbering(monkeypatch):
    """A child that deletes the file in a single Visit can only say so by answering the pull with
    DELETE. The facade has to let go of the tree — otherwise it serves the next bundle a file that
    no longer exists — but must leave both ref maps alone: no Evict has been broadcast, so the child
    still holds this file's refs."""
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    class _DeletingChild:
        def request(self, bundle, method, params):
            return [{"state": "DELETE"}, {"state": "END_OF_OBJECT"}]

    tree_id, sft, bundle = "T", "py", "pkg"
    _isolated_hub(monkeypatch, server)
    server._hub_tree[tree_id] = object()
    server._hub_served[(bundle, tree_id)] = object()
    server.local_objects[tree_id] = object()
    refs = server._hub_send_refs[bundle] = ReferenceMap()
    refs.create(object())
    server._hub_recv_refs[bundle] = {1: object()}

    server._hub_pull_child_edit(_DeletingChild(), bundle, tree_id, sft, may_delete=True)

    assert tree_id not in server._hub_tree
    assert (bundle, tree_id) not in server._hub_served
    assert tree_id not in server.local_objects          # so GetObject answers DELETE
    # The child was told nothing, so its refs and ours still agree.
    assert len(refs) == 1 and server._hub_recv_refs[bundle] == {1: server._hub_recv_refs[bundle][1]}


def test_a_batch_stops_after_a_bundle_deletes_the_file():
    """Once a bundle deletes the file there is nothing left for a later bundle to visit, and
    _hub_serve_child would answer it DELETE anyway."""
    ran = []

    class _DeletingChildren(_FakeChildren):
        def request(self, bundle, method, params):
            if method == "BatchVisit":
                vs = [v["visitor"] for v in params.get("visitors", [])]
                ran.append((bundle, vs))
                deleted = any(v.startswith("del:") for v in vs)
                return {"results": [{"visitor": v, "modified": True, "deleted": deleted} for v in vs]}
            return super().request(bundle, method, params)

    children = _DeletingChildren()
    f = Facade(children)
    f._bundle_by_visitor.update({"del:a": "A", "edit:b": "B"})

    resp = f.batch_visit({"treeId": "T", "sourceFileType": "py",
                          "visitors": [{"visitor": "del:a"}, {"visitor": "edit:b"}]})

    assert [r.get("visitor") for r in resp["results"]] == ["del:a"]
    assert ran == [("A", ["del:a"])]

    ran.clear()
    f = Facade(children, is_local_visitor=lambda name: name == "del:here",
               local_visit=lambda items, params: [{"modified": True, "deleted": True} for _ in items])
    f._bundle_by_visitor.update({"edit:b": "B"})

    resp = f.batch_visit({"treeId": "T", "sourceFileType": "py",
                          "visitors": [{"visitor": "del:here"}, {"visitor": "edit:b"}]})

    assert len(resp["results"]) == 1 and ran == []


def test_replacing_a_bundles_child_drops_the_ref_tables_that_mirrored_it():
    """A respawned child starts with empty ref maps. The hub tables are keyed by bundle name, not by
    child process, so they have to go with the child they were mirroring."""
    import rewrite.rpc.server as server
    from rewrite.rpc.bundle_children import BundleChildren
    from rewrite.rpc.reference import ReferenceMap

    class _Venvs:
        def __init__(self): self.usable = False
        def is_usable_venv(self, d): return self.usable
        def create_venv(self, *a, **k): ...
        def install_into_venv(self, *a, **k): ...
        def installed_version(self, *a, **k): return "1.0"
        def purge_non_venv_entries(self, *a, **k): return []

    class _Child:
        def close(self): ...
        def request(self, method, params): return []

    dropped = []
    children = BundleChildren("python", "/tmp/venvs", upstream=lambda *a: None,
                              spawn=lambda *a, **k: _Child(), venv_ops=_Venvs(),
                              on_child_replaced=dropped.append, activate=None)
    children.install("pkg", "pkg==1.0")
    children.install("pkg", "pkg==1.1")   # stale child closed, fresh one spawned

    assert dropped == ["pkg"]

    # and the server's hook is what clears the tables
    server._hub_send_refs["pkg"] = ReferenceMap()
    server._hub_recv_refs["pkg"] = {1: object()}
    server._hub_send_checkpoint[("pkg", "T")] = 0
    server._hub_recv_checkpoint[("pkg", "T")] = -1
    server._hub_served[("pkg", "T")] = object()

    server._hub_drop_bundle("pkg")

    assert "pkg" not in server._hub_send_refs
    assert "pkg" not in server._hub_recv_refs
    assert not [k for k in server._hub_send_checkpoint if k[0] == "pkg"]
    assert not [k for k in server._hub_recv_checkpoint if k[0] == "pkg"]
    assert not [k for k in server._hub_served if k[0] == "pkg"]


class _DeletingBatchChildren(_FakeChildren):
    """Every BatchVisit reports that its visitors deleted the file."""
    def request(self, bundle, method, params):
        if method == "BatchVisit":
            vs = [v["visitor"] for v in params.get("visitors", [])]
            self.calls.append(("batch", bundle, vs))
            return {"results": [{"visitor": v, "modified": True, "deleted": True} for v in vs]}
        return super().request(bundle, method, params)


def test_batch_visit_drops_a_deleted_file_instead_of_pulling_it():
    children = _DeletingBatchChildren()
    pulls, drops = [], []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)),
               hub_drop=lambda tid: drops.append(tid))
    f._bundle_by_visitor.update({"edit:a": "A", "edit:b": "B"})

    resp = f.batch_visit({"treeId": "T", "sourceFileType": "py",
                          "visitors": [{"visitor": "edit:a"}, {"visitor": "edit:b"}]})

    # The deletion is reported and ends the batch; nothing is pulled and B never runs.
    assert [r["deleted"] for r in resp["results"]] == [True]
    assert pulls == []
    assert drops == ["T"]
    assert [c for c in children.calls if c[0] == "batch"] == [("batch", "A", ["edit:a"])]


class _LostTreeChild:
    """A child that answers every GetObject with DELETE, as one does for an id it no longer holds."""
    def request(self, bundle, method, params):
        return [{"state": "DELETE"}, {"state": "END_OF_OBJECT"}]


def test_hub_pull_refuses_a_child_that_lost_the_tree(monkeypatch):
    """A batch reports its deletions in its results, so DELETE on the pull means the child lost the
    tree. The facade must keep the file it holds and fail the pull rather than let the host read the
    missing tree as a deletion."""
    import rewrite.rpc.server as server

    cu = _parse_python("x = 1\n")
    tree_id, sft, bundle = str(cu.id), "org.openrewrite.python.tree.Py$CompilationUnit", "pkg"

    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "get_object_from_java",
                        lambda obj_id, source_file_type=None: cu if obj_id == tree_id else None)
    server._hub_acquire(tree_id, sft)
    server._hub_serve_child(bundle, tree_id, sft)

    with pytest.raises(RuntimeError, match="no longer holds"):
        server._hub_pull_child_edit(_LostTreeChild(), bundle, tree_id, sft)
    assert server._hub_tree[tree_id] is cu
    assert server.local_objects[tree_id] is cu

    # A single Visit has no other way to report a deletion, so there the pull may let the file go.
    server._hub_pull_child_edit(_LostTreeChild(), bundle, tree_id, sft, may_delete=True)
    assert tree_id not in server._hub_tree
    assert tree_id not in server.local_objects


class _HostingFacade:
    """A facade whose only bundle runs in this process, so there is nothing to route to."""

    def routes_to_children(self): return False
    def install_recipes(self, params): ...
    def get_marketplace(self, params): ...
    def evict(self, params): ...
    def set_data_table_store(self, params): return True

    def prepare_recipe(self, params): raise AssertionError("routed with no child to route to")
    def visit(self, params): raise AssertionError("routed with no child to route to")
    def batch_visit(self, params): raise AssertionError("routed with no child to route to")
    def generate(self, params): raise AssertionError("routed with no child to route to")


def test_a_lone_bundle_is_served_by_the_servers_own_handlers(monkeypatch, tmp_path):
    import rewrite.rpc.server as server

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)   # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _HostingFacade())
    monkeypatch.setattr(server, "handle_batch_visit", lambda p: "local-batch")
    monkeypatch.setattr(server, "handle_visit", lambda p: "local-visit")
    monkeypatch.setattr(server, "handle_prepare_recipe", lambda p: "local-prepare")
    monkeypatch.setattr(server, "handle_print", lambda p: "local-print")

    acquired = []
    monkeypatch.setattr(server, "_hub_acquire", lambda oid, sft: acquired.append(oid))

    tree = {"treeId": "T", "sourceFileType": "py"}
    assert server.handle_request("PrepareRecipe", {"id": "pkg.R"}) == "local-prepare"
    assert server.handle_request("BatchVisit", tree) == "local-batch"
    assert server.handle_request("Visit", tree) == "local-visit"
    assert server.handle_request("Print", tree) == "local-print"
    assert acquired == []        # nothing is relayed, so the tree is not held a second time
    assert server._hub_tree == {}


def test_the_data_table_store_reaches_a_bundle_hosted_in_this_process(monkeypatch, tmp_path):
    import rewrite.rpc.server as server
    from rewrite.data_table import CsvDataTableStore

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _HostingFacade())
    monkeypatch.setattr(server, "_configured_data_table_store", None)

    assert server.handle_request(
        "SetDataTableStore", {"kind": "CSV", "outputDir": str(tmp_path / "tables")}) is True
    assert isinstance(server._configured_data_table_store, CsvDataTableStore)


class _DeletingVisitChild(_FakeChildren):
    def request(self, bundle, method, params):
        if method == "Visit":
            return {"modified": True}
        if method == "GetObject":
            return [{"state": "DELETE"}, {"state": "END_OF_OBJECT"}]
        return super().request(bundle, method, params)

    def broadcast_evict(self, params): ...


@pytest.mark.parametrize("visitor", ["edit:delete", "Delete"], ids=["child", "built-in"])
def test_a_single_visit_deletion_reaches_the_host_until_its_evict(monkeypatch, tmp_path, visitor):
    import rewrite.rpc.server as server
    from rewrite.python.visitor import PythonVisitor
    from rewrite.rpc.reference import ReferenceMap

    class _Delete(PythonVisitor):
        def visit_compilation_unit(self, cu, p):
            return None

    cu = _parse_python("x = 1\n")
    tree_id, sft = str(cu.id), "org.openrewrite.python.tree.Py$CompilationUnit"
    fetched = []

    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "remote_objects", {})
    monkeypatch.setattr(server, "remote_refs", {})
    monkeypatch.setattr(server, "local_refs", ReferenceMap())
    # Java goes on holding the undeleted file until its Evict.
    monkeypatch.setattr(server, "get_object_from_java",
                        lambda obj_id, source_file_type=None: fetched.append(obj_id) or cu)
    monkeypatch.setattr(server, "_VISITOR_REGISTRY", {"Delete": lambda options: _Delete()})
    facade = Facade(_DeletingVisitChild(), hub_pull=server._hub_pull_child_edit,
                    hub_drop=server._hub_forget, local_visit=server._hub_local_visit,
                    is_local_visitor=server._hub_is_local_visitor)
    facade._bundle_by_visitor["edit:delete"] = "pkg"
    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", facade)

    visit = {"treeId": tree_id, "sourceFileType": sft, "visitor": visitor}
    assert server.handle_request("Visit", visit) == {"modified": True}
    assert server.handle_request("GetObject", {"id": tree_id, "sourceFileType": sft}) == [
        {"state": "DELETE"}, {"state": "END_OF_OBJECT"}]

    # Once Java has evicted the file, an id the facade does not hold is a lost tree, not a deletion.
    server.handle_request("Evict", {"id": tree_id})
    fetched.clear()
    server.handle_request("GetObject", {"id": tree_id, "sourceFileType": sft})
    assert fetched == [tree_id]


class _GeneratingChildren(_FakeChildren):
    """A child whose scanning recipe generates one new source file."""

    def request(self, bundle, method, params):
        self.calls.append(("request", bundle, method))
        if method == "Generate":
            return {"ids": ["G1"], "sourceFileTypes": ["rewrite.python.tree.CompilationUnit"]}
        return {"ok": method}


def test_generated_files_are_pulled_into_the_hub_from_the_child_that_generated_them():
    children = _GeneratingChildren()
    pulls = []
    f = Facade(children, hub_pull=lambda ch, b, tid, sft, **kw: pulls.append((b, tid, sft)))
    f._bundle_by_recipe_id["prep-1"] = "pkg"

    assert f.generate({"id": "prep-1"}) == {"ids": ["G1"], "sourceFileTypes": ["rewrite.python.tree.CompilationUnit"]}

    # Java fetches each generated file from the facade next. Only the child holds it, and Java
    # has no copy for the facade to acquire, so the facade has to pull it from the child first.
    assert pulls == [("pkg", "G1", "rewrite.python.tree.CompilationUnit")]


def test_a_generate_that_makes_nothing_pulls_nothing():
    pulls = []
    f = Facade(_FakeChildren(), hub_pull=lambda *a, **kw: pulls.append(a))
    f._bundle_by_recipe_id["prep-1"] = "pkg"

    f.generate({"id": "prep-1"})

    assert pulls == []


def test_java_gets_the_file_a_childs_scanning_recipe_generated(monkeypatch, tmp_path):
    import rewrite.rpc.server as server
    from rewrite.rpc.receive_queue import RpcReceiveQueue
    from rewrite.rpc.reference import ReferenceMap
    from rewrite.rpc.send_queue import RpcSendQueue

    sft, bundle = "org.openrewrite.python.tree.Py$CompilationUnit", "pkg"
    generated = _parse_python("import requests\n\nSESSION = requests.Session()\n")
    gen_id = str(generated.id)

    class _ChildThatGenerates(_FakeChildren):
        def __init__(self):
            super().__init__()
            self.refs = ReferenceMap()

        def request(self, bundle, method, params):
            self.calls.append(("request", bundle, method))
            if method == "Generate":
                return {"ids": [gen_id], "sourceFileTypes": [sft]}
            if method == "GetObject":
                # The child sends what it generated whole, as nothing of it was ever served to it.
                return RpcSendQueue(params["sourceFileType"], self.refs).generate(generated, None)
            return {"ok": method}

    children = _ChildThatGenerates()
    facade = Facade(children, hub_pull=server._hub_pull_child_edit, hub_drop=server._hub_forget)
    facade._bundle_by_recipe_id["prep-1"] = bundle

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", facade)
    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "remote_objects", {})
    monkeypatch.setattr(server, "local_refs", ReferenceMap())
    monkeypatch.setattr(server, "remote_refs", {})
    monkeypatch.setattr(server, "_last_sent", [])

    def _java_has_no_such_file(obj_id, source_file_type=None):
        raise AssertionError(f"asked Java for {obj_id}, which only the child holds")

    monkeypatch.setattr(server, "get_object_from_java", _java_has_no_such_file)

    assert server.handle_request("Generate", {"id": "prep-1"}) == {"ids": [gen_id], "sourceFileTypes": [sft]}
    data = server.handle_request("GetObject", {"id": gen_id, "sourceFileType": sft})

    # Java receives the whole file, not a DELETE.
    batches = [[d for d in data if d.get("state") != "END_OF_OBJECT"]]
    received = RpcReceiveQueue({}, sft, lambda: batches.pop(0) if batches else []).receive(None, None)
    assert received is not None
    assert _print_python(received) == "import requests\n\nSESSION = requests.Session()\n"


def _child_server(generated_files):
    """A second, independent copy of the server module standing in for a child bundle process, with
    its own ref tables, and a prepared scanning recipe 'prep-1' that generates ``generated_files``."""
    import importlib.util
    from typing import Any
    from rewrite.recipe import ScanningRecipe
    from rewrite.visitor import TreeVisitor
    import rewrite.rpc.server as server

    spec = importlib.util.spec_from_file_location("_child_rewrite_rpc_server", server.__file__)
    child = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(child)

    class _Generates(ScanningRecipe[Any]):
        @property
        def name(self) -> str:
            return "test.Generates"

        @property
        def display_name(self) -> str:
            return "Generates"

        @property
        def description(self) -> str:
            return "Generates files."

        def initial_value(self, ctx):
            return None

        def scanner(self, acc):
            return TreeVisitor()

        def generate(self, acc, ctx):
            return list(generated_files)

    child._prepared_recipes["prep-1"] = _Generates()
    return child


def test_a_child_sends_another_file_after_java_evicts_the_one_it_generated(monkeypatch, tmp_path):
    """Evicting a generated file rolls back the refs it introduced on the hub's side. The child has to
    roll back the same refs, or the next file it sends cites a ref the hub no longer holds."""
    import rewrite.rpc.server as server
    from rewrite.rpc.reference import ReferenceMap

    sft, bundle = "org.openrewrite.python.tree.Py$CompilationUnit", "pkg"
    generated = _parse_python("import requests\n\nSESSION = requests.Session()\n")
    edited = _parse_python("import requests\n\nrequests.get('/')\n")
    gen_id, edited_id = str(generated.id), str(edited.id)
    child = _child_server([generated])
    child.local_objects[edited_id] = edited  # a file this child edits later, served nothing

    class _RealChild(_FakeChildren):
        def request(self, bundle, method, params):
            self.calls.append(("request", bundle, method))
            return child.handle_request(method, params)

        def broadcast_evict(self, params):
            child.handle_request("Evict", params)

    facade = Facade(_RealChild(), hub_pull=server._hub_pull_child_edit, hub_drop=server._hub_forget)
    facade._bundle_by_recipe_id["prep-1"] = bundle

    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", facade)
    _isolated_hub(monkeypatch, server)
    monkeypatch.setattr(server, "remote_objects", {})
    monkeypatch.setattr(server, "local_refs", ReferenceMap())
    monkeypatch.setattr(server, "remote_refs", {})
    monkeypatch.setattr(server, "_last_sent", [])

    server.handle_request("Generate", {"id": "prep-1"})
    assert server._hub_tree[gen_id] is not None
    server.handle_request("Evict", {"id": gen_id})

    # The child sends another file whole, citing whatever refs it still holds as sent.
    server._hub_pull_child_edit(facade._children, bundle, edited_id, sft)

    assert _print_python(server._hub_tree[edited_id]) == "import requests\n\nrequests.get('/')\n"
