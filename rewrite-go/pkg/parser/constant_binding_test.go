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

package parser_test

import (
	"testing"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/parser"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/printer"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/visitor"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

type constantIdentifiers struct {
	visitor.GoVisitor
	byName map[string][]*java.Identifier
}

func (v *constantIdentifiers) VisitIdentifier(id *java.Identifier, p any) java.J {
	v.byName[id.Name] = append(v.byName[id.Name], id)
	return v.GoVisitor.VisitIdentifier(id, p)
}

func identifiersIn(cu *golang.CompilationUnit) map[string][]*java.Identifier {
	v := visitor.Init(&constantIdentifiers{byName: make(map[string][]*java.Identifier)})
	v.Visit(cu, nil)
	return v.byName
}

func TestPredeclaredReferencesRetainTheirBinding(t *testing.T) {
	const src = "package p\nconst count = iota\nvar _ = []any{true, false, nil, int(1), len(\"x\")}\n"
	cu := parseWith(t, nil, src)
	ids := identifiersIn(cu)
	for _, name := range []string{"true", "false", "iota", "nil", "int", "len"} {
		require.NotEmpty(t, ids[name], name)
		for _, id := range ids[name] {
			assert.NotNil(t, java.FindMarker[golang.Builtin](id.Markers), name)
		}
	}
	for _, name := range []string{"true", "false", "iota"} {
		binding := ids[name][0].FieldType
		require.NotNil(t, binding, name)
		assert.Equal(t, name, binding.Name)
		assert.NotZero(t, binding.FlagsBitMap&16, "constants are final")
		owner, ok := binding.Owner.(java.FullyQualified)
		require.True(t, ok, name)
		assert.Equal(t, "builtin", owner.GetFullyQualifiedName())
	}
	assert.Equal(t, src, printer.Print(cu))
}

func TestShadowedPredeclaredNamesAreNotBuiltin(t *testing.T) {
	const src = `package p
const true = 1 == 0
const false = 1 == 1
func f(len func(string) int) int { if true { return 0 }; return len("x") }
var _ = false
`
	ids := identifiersIn(parseWith(t, nil, src))
	for _, name := range []string{"true", "false", "len"} {
		require.NotEmpty(t, ids[name], name)
		for _, id := range ids[name] {
			assert.Nil(t, java.FindMarker[golang.Builtin](id.Markers), name)
			require.NotNil(t, id.FieldType, name)
		}
	}
}

func TestPackageConstantBindingIsSharedAcrossFiles(t *testing.T) {
	gp := parser.NewGoParser()
	cus, err := gp.ParsePackage([]parser.FileInput{
		{Path: "defs.go", Content: "package p\nconst Answer = 42\n"},
		{Path: "use.go", Content: "package p\nfunc f() int { return Answer }\n"},
	})
	require.NoError(t, err)
	require.Len(t, cus, 2)
	declared := identifiersIn(cus[0])["Answer"]
	used := identifiersIn(cus[1])["Answer"]
	require.Len(t, declared, 1)
	require.Len(t, used, 1)
	require.NotNil(t, declared[0].FieldType)
	assert.Same(t, declared[0].FieldType, used[0].FieldType)
	assert.Equal(t, "Answer", declared[0].FieldType.Name)
	assert.NotZero(t, declared[0].FieldType.FlagsBitMap&16)
}

func TestParseOnlyDoesNotGuessBuiltinBindings(t *testing.T) {
	gp := parser.NewGoParser()
	gp.ParseOnly = true
	cu, err := gp.Parse("p.go", "package p\nvar _ = true\n")
	require.NoError(t, err)
	ids := identifiersIn(cu)["true"]
	require.Len(t, ids, 1)
	for _, id := range ids {
		assert.Nil(t, java.FindMarker[golang.Builtin](id.Markers))
		assert.Nil(t, id.FieldType)
	}
}
