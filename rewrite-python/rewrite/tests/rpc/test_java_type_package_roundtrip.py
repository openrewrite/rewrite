# Copyright 2025 the original author or authors.
#
# Licensed under the Moderne Source Available License (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://docs.moderne.io/licensing/moderne-source-available-license
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""A class's package and the annotations its package-info declares survive the RPC round trip."""
from rewrite.java.support_types import JavaType as JT

from .test_cyclic_java_type_roundtrip import _round_trip_type


def test_package_round_trip():
    # NullMarked's own package is marked with it, so the graph is cyclic
    jspecify = JT.Package('org.jspecify.annotations')
    null_marked = JT.Class(_fully_qualified_name='org.jspecify.annotations.NullMarked',
                           _kind=JT.FullyQualified.Kind.Annotation, _package=jspecify)
    jspecify._annotations = [JT.Annotation(null_marked)]
    cls = JT.Class(_fully_qualified_name='com.example.Foo',
                   _package=JT.Package('com.example', [JT.Annotation(null_marked)]))

    received = _round_trip_type(cls)

    assert received.package is not None
    assert received.package.fully_qualified_name == 'com.example'
    received_null_marked = received.package.annotations[0].type
    assert received_null_marked.fully_qualified_name == 'org.jspecify.annotations.NullMarked'
    assert received_null_marked.package.annotations[0].type is received_null_marked


def test_class_without_package_round_trip():
    received = _round_trip_type(JT.Class(_fully_qualified_name='com.example.Foo'))
    assert received.fully_qualified_name == 'com.example.Foo'
    assert received.package is None
