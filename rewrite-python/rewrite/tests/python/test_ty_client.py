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
"""TyTypesClient protocol tests against a fake `ty-types --serve`.

The fake server answers per the requested file's name: "slow-<seconds>" delays
the response and "big" pads it to ~64KB. It rejects a project root containing
"reject" or a relative one, which the real binary panics on, and reports the
VIRTUAL_ENV it was started with. Every request also writes to stderr,
so an undrained stderr pipe would wedge it just like the real binary can.
"""
import os
import stat
import textwrap

import pytest

from rewrite.python.ty_client import TyTypesClient

FAKE_SERVER = textwrap.dedent('''\
    #!/usr/bin/env python3
    import json
    import os
    import re
    import sys
    import time

    for line in sys.stdin:
        req = json.loads(line)
        params = req.get("params") or {}
        print("handled " + req["method"] + " " * 512, file=sys.stderr, flush=True)
        if req["method"] == "shutdown":
            break
        if req["method"] == "initialize":
            root = params.get("projectRoot", "")
            result = {"ok": "reject" not in root and os.path.isabs(root)}
        else:
            name = params.get("file", "")
            slow = re.search(r"slow-(\\d+(?:\\.\\d+)?)", name)
            if slow:
                time.sleep(float(slow.group(1)))
            padding = "x" * 65536 if "big" in name else ""
            types = {"1": {"kind": "class", "name": "str"}}
            if "classes" in name:
                types = {"7": {"kind": "classLiteral", "className": "Widget", "moduleName": "pkg.widgets"},
                         "8": {"kind": "classLiteral", "className": "Widget", "moduleName": "pkg.other"}}
            result = {"types": types, "pad": padding, "virtualEnv": os.environ.get("VIRTUAL_ENV")}
            if "symbols" in name:
                result["symbols"] = {"3": {"definedIn": "m", "name": "x", "qualifiedName": "m.x"}}
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": result}) + "\\n")
        sys.stdout.flush()
''')


WEDGED_SERVER = textwrap.dedent('''\
    #!/usr/bin/env python3
    import json
    import sys

    for line in sys.stdin:
        req = json.loads(line)
        if req["method"] == "initialize":
            sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {"ok": True}}) + "\\n")
            sys.stdout.flush()
''')


def _install_server(tmp_path, monkeypatch, source):
    server = tmp_path / "fake-ty-types"
    server.write_text(source)
    server.chmod(server.stat().st_mode | stat.S_IEXEC)
    if os.name == 'nt':
        pytest.skip("fake server uses a shebang launcher")
    monkeypatch.setattr(TyTypesClient, '_find_binary', staticmethod(lambda: server))


@pytest.fixture
def client(tmp_path, monkeypatch):
    _install_server(tmp_path, monkeypatch, FAKE_SERVER)
    c = TyTypesClient()
    yield c
    c.shutdown()


@pytest.fixture
def wedged_client(tmp_path, monkeypatch):
    _install_server(tmp_path, monkeypatch, WEDGED_SERVER)
    c = TyTypesClient()
    yield c
    c._kill()


def test_round_trip(client):
    assert client.initialize("/some/project")
    result = client.get_types("/some/project/app.py")
    assert result is not None
    assert result["types"]["1"]["name"] == "str"


def test_a_relative_root_is_resolved_against_the_working_directory(client, tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    (tmp_path / "project").mkdir()

    assert client.initialize("project")
    assert client.get_types(str(tmp_path / "project" / "app.py")) is not None


def test_failed_initialize_restarts_for_another_roots_venv(client, tmp_path, monkeypatch):
    monkeypatch.setenv("VIRTUAL_ENV", "/inherited/.venv")
    venv = tmp_path / "project" / ".venv"
    venv.mkdir(parents=True)
    (venv / "pyvenv.cfg").write_text("home = /usr/bin\n")

    assert not client.initialize(str(tmp_path / "reject"))
    assert client.initialize(str(venv.parent))
    assert client.get_types(str(venv.parent / "app.py"))["virtualEnv"] == str(venv)


def test_restarted_session_drops_the_previous_sessions_types(client):
    assert client.initialize("/some/project")
    assert client.get_types("/some/project/classes.py") is not None
    client._kill()

    assert client.initialize("/some/project")
    assert client.session_types == {}
    assert client.session_class_literals == {}
    assert client.session_classes_by_module == {}


def test_session_indexes_class_literals_as_they_arrive(client):
    assert client.initialize("/some/project")
    assert client.get_types("/some/project/classes.py") is not None

    # A class name resolves to the first id the session saw under it.
    assert client.session_class_literals == {"Widget": 7}
    assert client.session_classes_by_module == {"pkg.widgets": [7], "pkg.other": [8]}


def test_timeout_returns_none_then_recovers(client):
    assert client.initialize("/some/project")
    assert client.get_types("/some/project/slow-1.py", timeout=0.05) is None
    # The abandoned request's late response must be discarded, not returned here.
    result = client.get_types("/some/project/ok.py", timeout=10)
    assert result is not None
    assert result["types"]["1"]["name"] == "str"


def test_an_abandoned_responses_symbols_join_the_session(client):
    assert client.initialize("/some/project")
    assert client.get_types("/some/project/symbols-slow-0.5.py", timeout=0.05) is None
    assert client.get_types("/some/project/ok.py", timeout=10) is not None
    # ty describes a symbol only in the first response naming it.
    assert client.session_symbols[3]["qualifiedName"] == "m.x"


def test_unread_big_responses_do_not_deadlock(client):
    # Interleaved successes reset the breaker, so a failure here means the undrained pipe.
    assert client.initialize("/some/project")
    for i in range(20):
        assert client.get_types(f"/some/project/big-slow-0.2-{i}.py", timeout=0.01) is None
        result = client.get_types("/some/project/ok.py", timeout=30)
        assert result is not None, f"client wedged after {i + 1} abandoned responses"


def test_consecutive_timeouts_shut_the_process_down(client):
    assert client.initialize("/some/project")
    for i in range(3):
        assert client.get_types(f"/some/project/slow-5-{i}.py", timeout=0.05) is None
    assert not client.is_available
    assert client.get_types("/some/project/ok.py", timeout=5) is None


def test_shutdown_when_its_own_request_trips_the_breaker(wedged_client):
    assert wedged_client.initialize("/some/project")
    # One short of the breaker, so the "shutdown" request supplies the last strike.
    for i in range(TyTypesClient._MAX_CONSECUTIVE_TIMEOUTS - 1):
        assert wedged_client.get_types(f"/some/project/f{i}.py", timeout=0.05) is None

    wedged_client.shutdown()
    assert not wedged_client.is_available
