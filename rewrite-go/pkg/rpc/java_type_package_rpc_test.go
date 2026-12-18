/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://docs.moderne.io/licensing/moderne-source-available-license
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package rpc

import (
	"testing"

	"github.com/google/uuid"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

func TestJavaTypePackageRoundTrip(t *testing.T) {
	// NullMarked's own package is marked with it, so the type graph is cyclic.
	jspecify := &java.JavaTypePackage{FullyQualifiedName: "org.jspecify.annotations"}
	nullMarked := &java.JavaTypeClass{Kind: "Annotation", FullyQualifiedName: "org.jspecify.annotations.NullMarked", Package: jspecify}
	jspecify.Annotations = []java.FullyQualified{&java.JavaTypeAnnotation{Type: nullMarked}}

	cls := &java.JavaTypeClass{Kind: "Class", FullyQualifiedName: "com.example.Foo",
		Package: &java.JavaTypePackage{FullyQualifiedName: "com.example",
			Annotations: []java.FullyQualified{&java.JavaTypeAnnotation{Type: nullMarked}}}}
	id := uuid.MustParse("12345678-1111-2222-3333-123456789abd")

	got := roundTripNode(t, &java.Identifier{ID: id, Name: "x", Type: cls}, &java.Identifier{ID: id}).(*java.Identifier)

	received, ok := got.Type.(*java.JavaTypeClass)
	require.Truef(t, ok, "Type: got %T, want *JavaTypeClass", got.Type)
	require.NotNil(t, received.Package)
	assert.Equal(t, "com.example", received.Package.FullyQualifiedName)
	require.Len(t, received.Package.Annotations, 1)
	receivedNullMarked := received.Package.Annotations[0].(*java.JavaTypeAnnotation).Type.(*java.JavaTypeClass)
	assert.Equal(t, "org.jspecify.annotations.NullMarked", receivedNullMarked.FullyQualifiedName)
	require.NotNil(t, receivedNullMarked.Package)
	assert.Same(t, receivedNullMarked, receivedNullMarked.Package.Annotations[0].(*java.JavaTypeAnnotation).Type)
}
