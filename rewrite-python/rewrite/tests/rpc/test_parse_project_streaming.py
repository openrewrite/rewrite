# Copyright 2026 the original author or authors.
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
"""A project's trees pass through the server one at a time."""
import tracemalloc

import pytest

import rewrite.python.ty_client as ty_client_module
import rewrite.rpc.server as server
from rewrite.rpc.reference import ReferenceMap

FILES = 8
SOURCE = "".join(f"value{i} = [{i}, '{i}', ({i}, {i} + 1)]\n" for i in range(300))


class _NoTypes:
    def __init__(self, virtual_env=None, python_version=None):
        raise RuntimeError("no ty in this test")


@pytest.fixture
def no_types(monkeypatch):
    monkeypatch.setattr(ty_client_module, "TyTypesClient", _NoTypes)
    yield
    server.local_objects.clear()
    server.remote_objects.clear()
    server.local_refs.clear()


def _project(path, files):
    path.mkdir()
    for i in range(files):
        (path / f"mod{i}.py").write_text(SOURCE, encoding="utf-8")
    return str(path)


def _fetch(item):
    """What the Java client does with each item: take every page, then evict the tree."""
    while server.handle_get_object({'id': item['id'], 'sourceFileType': item['sourceFileType']})[-1]['state'] \
            != 'END_OF_OBJECT':
        pass
    server.handle_evict({'id': item['id']})


class _RecordingTypes:
    shut_down = 0

    def __init__(self, virtual_env=None, python_version=None):
        pass

    def initialize(self, project_root):
        return True

    def shutdown(self):
        _RecordingTypes.shut_down += 1


def test_evicting_a_file_nobody_fetched_ends_the_ty_session(monkeypatch, tmp_path):
    monkeypatch.setattr(ty_client_module, "TyTypesClient", _RecordingTypes)
    _RecordingTypes.shut_down = 0
    [item] = server.handle_parse_project({'projectPath': _project(tmp_path / "unfetched", 1)})

    server.handle_evict({'id': item['id']})

    assert _RecordingTypes.shut_down == 1


def test_the_server_holds_no_tree_between_the_files_it_hands_out(no_types, tmp_path):
    single = _project(tmp_path / "single", 1)
    # Untraced, so that the parser's first imports don't count as a tree
    [_fetch(item) for item in server.handle_parse_project({'projectPath': single})]
    tracemalloc.start()
    try:
        [item] = server.handle_parse_project({'projectPath': single})
        while server.handle_get_object({'id': item['id'], 'sourceFileType': item['sourceFileType']})[-1]['state'] \
                != 'END_OF_OBJECT':
            pass
        one_tree = tracemalloc.get_traced_memory()[0]
        server.handle_evict({'id': item['id']})

        project = _project(tmp_path / "project", FILES)
        tracemalloc.reset_peak()
        held = [tracemalloc.get_traced_memory()[0]]
        for item in server.handle_parse_project({'projectPath': project}):
            held.append(tracemalloc.get_traced_memory()[0])
            _fetch(item)
        held.append(tracemalloc.get_traced_memory()[0])
    finally:
        tracemalloc.stop()

    # Holding every tree at once would take about FILES trees. A tree that is not yet garbage
    # collected can still be counted beside the one being handed out.
    assert max(held) - held[0] < FILES // 2 * one_tree, \
        f"between the files of a {FILES}-file project the server held up to {max(held) - held[0]:,} " \
        f"bytes, one tree takes {one_tree:,}"


class _RoutingFacade:
    def routes_to_children(self): return True

    def evict(self, bundles, params): return True

    def pull_generated(self, obj_id, source_file_type): ...

    prepare_recipe = visit = batch_visit = generate = None


def test_a_host_evicting_each_parsed_file_keeps_the_refs_sent_with_it(no_types, monkeypatch, tmp_path):
    monkeypatch.setattr(server, "_recipe_install_dir", tmp_path)  # facade mode on
    monkeypatch.setattr(server, "_child_bundle", None)
    monkeypatch.setattr(server, "_facade", _RoutingFacade())
    for name in ("_hub_tree", "_ref_checkpoints", "_local_ref_checkpoints"):
        monkeypatch.setattr(server, name, {})
    monkeypatch.setattr(server, "local_refs", ReferenceMap())
    asked_host = []
    monkeypatch.setattr(server, "send_request",
                        lambda method, params: asked_host.append(method) or
                        [{'state': 'DELETE'}, {'state': 'END_OF_OBJECT'}])

    for item in server.handle_parse_project({'projectPath': _project(tmp_path / "project", 2)}):
        params = {'id': item['id'], 'sourceFileType': item['sourceFileType']}
        while server.handle_request('GetObject', params)[-1]['state'] != 'END_OF_OBJECT':
            pass
        sent = server.local_refs.snapshot()
        server.handle_request('Evict', {'id': item['id']})

        assert sent > 0
        assert server.local_refs.snapshot() == sent
    assert asked_host == []
