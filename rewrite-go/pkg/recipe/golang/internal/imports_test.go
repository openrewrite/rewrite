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

package internal

import (
	"go/token"
	"go/types"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/parser"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/printer"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/visitor"
)

func TestPackageNameForPath(t *testing.T) {
	for path, want := range map[string]string{
		"strings":                             "strings",
		"encoding/json":                       "json",
		"github.com/pkg/errors":               "errors",
		"encoding/json/v2":                    "json",
		"encoding/json/jsontext":              "jsontext",
		"github.com/x/y/v2":                   "y",
		"github.com/x/y/v10":                  "y",
		"gopkg.in/yaml.v3":                    "yaml",
		"gopkg.in/check.v1":                   "check",
		"example.com/shipped/mathx":           "mathx",
		"v2":                                  "v2",
		"github.com/x/version":                "version",
		"github.com/x/v2x":                    "v2x",
		"github.com/pelletier/go-toml/v2":     "toml",
		"github.com/goccy/go-yaml":            "yaml",
		"github.com/dustin/go-humanize":       "humanize",
		"github.com/mattn/go-isatty":          "isatty",
		"github.com/nats-io/nats.go":          "nats",
		"k8s.io/client-go":                    "client",
		"github.com/go-viper/mapstructure/v2": "mapstructure",
		"go.uber.org/zap":                     "zap",
		"github.com/x/go":                     "go",
	} {
		assert.Equal(t, want, packageNameForPath(path), "path %q", path)
	}
}

func TestPkgPathOf(t *testing.T) {
	for fqn, want := range map[string]string{
		"gopkg.in/yaml.v3":         "gopkg.in/yaml.v3",
		"gopkg.in/check.v1":        "gopkg.in/check.v1",
		"gopkg.in/yaml.v3.Node":    "gopkg.in/yaml.v3",
		"example.com/pkg.TypeName": "example.com/pkg",
		"example.com/pkg.V2":       "example.com/pkg",
		"github.com/x/y/v2":        "github.com/x/y/v2",
		"encoding/json/v2":         "encoding/json/v2",
		"fmt.Println":              "fmt",
		"fmt":                      "fmt",
		"":                         "",
	} {
		assert.Equal(t, want, pkgPathOf(fqn), "fqn %q", fqn)
	}
}

func TestIsIdentifier(t *testing.T) {
	for s, want := range map[string]bool{
		"toml": true, "x9": true, "_x": true, "": false,
		"go-toml": false, "nats.go": false, "9x": false,
	} {
		assert.Equal(t, want, isIdentifier(s), "%q", s)
	}
}

func TestImportUsesReferenced(t *testing.T) {
	blank := "_"
	rand1 := NewImport("math/rand", nil)
	rand2 := NewImport("math/rand/v2", nil)
	fmtImp := NewImport("fmt", nil)
	pprof := NewImport("net/http/pprof", &blank)

	attributed := ImportUses{
		refs:          map[string]bool{"math/rand/v2": true},
		quals:         map[string]bool{"rand": true},
		resolvedQuals: map[string]bool{"rand": true},
		qualified:     map[string]map[string]bool{"rand": {"math/rand/v2": true}},
	}
	assert.True(t, attributed.Referenced(rand2), "attribution names the path")
	assert.False(t, attributed.Referenced(rand1),
		"the qualifier is spoken for, so refs passing over this import is an answer")

	lexical := ImportUses{
		refs:          map[string]bool{},
		quals:         map[string]bool{"rand": true},
		resolvedQuals: map[string]bool{},
	}
	assert.True(t, lexical.Referenced(rand1), "the qualifier stands in for attribution")
	assert.False(t, lexical.Referenced(fmtImp))
	assert.False(t, lexical.Referenced(pprof), "a blank import binds no qualifier")
	assert.True(t, lexical.Referenced(NewImport("github.com/x/foo-bar", nil)),
		"no qualifier can spell this name, so its absence says nothing")
}

func TestUnboundQualifierKeepsOnlyImportsThatMayBindIt(t *testing.T) {
	alias := "aliased"
	uses := ImportUses{
		quals:         map[string]bool{"widget": true, "yaml": true},
		resolvedQuals: map[string]bool{"yaml": true},
		qualified:     map[string]map[string]bool{"yaml": {"gopkg.in/yaml.v3": true}},
		unboundQual:   true,
	}
	assert.True(t, uses.Referenced(NewImport("github.com/acme/widgets", nil)))
	assert.False(t, uses.Referenced(NewImport("gopkg.in/yaml.v2", nil)),
		"another import took over its qualifier")
	assert.False(t, uses.Referenced(NewImport("github.com/acme/gadgets", &alias)),
		"an alias states the name")
	assert.False(t, uses.Referenced(NewImport("strings", nil)))
}

func TestUsesOfReadsAttributionAndQualifiers(t *testing.T) {
	cu, err := parser.NewGoParser().Parse("f.go", `package main

import (
	"fmt"
	"strings"

	"github.com/x/y"
)

func f() {
	fmt.Println(y.Hello())
}
`)
	require.NoError(t, err)

	uses := UsesOf(cu)
	assert.Equal(t, map[string]bool{"fmt": true, "y": true}, uses.quals)
	assert.Equal(t, map[string]bool{"fmt": true, "y": true}, uses.resolvedQuals,
		"a qualifier binding under the name its path spells resolves to that path")
	assert.False(t, uses.refs["strings"], "an import the body never names")

	imports := ImportsOf(cu)
	require.Len(t, imports, 3)
	assert.True(t, uses.Referenced(imports[0]), "fmt")
	assert.False(t, uses.Referenced(imports[1]), "strings")
	assert.True(t, uses.Referenced(imports[2]), "github.com/x/y")
}

func TestUsesOfMemberAttribution(t *testing.T) {
	for _, qualifierType := range []java.JavaType{nil, java.UnknownType, &java.JavaTypeClass{}} {
		for _, use := range []string{
			"func f() { renamed.F() }",
			"var f = renamed.F",
			"var t renamed.T",
			"type A struct { renamed.T }",
			"type A struct { *renamed.T }",
			"var value = renamed.Value",
			"var v = renamed.V",
		} {
			t.Run(use, func(t *testing.T) {
				p := parser.NewGoParser()
				p.Importer = renamedPackageImporter{}
				source := "package main\n\nimport \"example.com/lib\"\n\n" + use + "\n"
				cu, err := p.Parse("f.go", source)
				require.NoError(t, err)
				assert.Equal(t, source, printer.Print(cu))
				visitor.Init(&stripPackageType{qualifierType: qualifierType}).Visit(cu, nil)
				assert.True(t, UsesOf(cu).Referenced(ImportsOf(cu)[0]))
				assert.True(t, ReferencedPackages(cu)["example.com/lib"])
			})
		}
	}
}

type renamedPackageImporter struct{}

func (renamedPackageImporter) Import(path string) (*types.Package, error) {
	pkg := types.NewPackage(path, "renamed")
	pkg.Scope().Insert(types.NewFunc(token.NoPos, pkg, "F", types.NewSignatureType(nil, nil, nil, nil, nil, false)))
	name := types.NewTypeName(token.NoPos, pkg, "T", nil)
	types.NewNamed(name, types.NewStruct(nil, nil), nil)
	pkg.Scope().Insert(name)
	pkg.Scope().Insert(types.NewVar(token.NoPos, pkg, "V", types.Typ[types.Int]))
	foreign := types.NewPackage("example.com/foreign", "foreign")
	valueType := types.NewNamed(types.NewTypeName(token.NoPos, foreign, "Value", nil), types.NewStruct(nil, nil), nil)
	pkg.Scope().Insert(types.NewVar(token.NoPos, pkg, "Value", valueType))
	pkg.MarkComplete()
	return pkg, nil
}

type stripPackageType struct {
	visitor.GoVisitor
	qualifierType java.JavaType
}

func (v *stripPackageType) VisitIdentifier(id *java.Identifier, p any) java.J {
	if id.Name == "renamed" {
		id.Type = v.qualifierType
	}
	return id
}
