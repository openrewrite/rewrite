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
import subprocess
import sys

import pytest

from rewrite.rpc.child_connection import ChildConnection


def test_a_child_that_exits_marks_its_connection_broken():
    # given
    proc = subprocess.Popen([sys.executable, "-c", "import sys; sys.stdin.readline()"],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    child = ChildConnection(proc)

    # when
    with pytest.raises(RuntimeError, match="child closed the connection during GetMarketplace"):
        child.request("GetMarketplace", {})

    # then
    assert child.broken
    child.close()
