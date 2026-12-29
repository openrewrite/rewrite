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

package parser

import (
	"os"
	"os/exec"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"

	"github.com/stretchr/testify/assert"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
)

func TestParseGoModListsEachRequiredModuleOnce(t *testing.T) {
	mrr, err := ParseGoMod("go.mod", `module example.com/app

go 1.21

require (
	example.com/a v1.2.0
	example.com/a v1.10.0
	example.com/b v1.0.0 // indirect
	example.com/c v1.0.0
	example.com/d v1.0.0
	example.com/excluded v1.0.0
)

exclude example.com/excluded v1.0.0

replace (
	example.com/b => example.com/b v1.1.0
	example.com/b v1.0.0 => example.com/fork v1.0.1
	example.com/c v0.9.0 => example.com/fork v1.0.1
	example.com/d => ../d
)
`)
	require.NoError(t, err)
	assert.Equal(t, []golang.GoResolvedDependency{
		{ModulePath: "example.com/a", Version: "v1.10.0"},
		{ModulePath: "example.com/b", Version: "v1.0.0", Indirect: true, ReplacePath: "example.com/fork", ReplaceVersion: "v1.0.1"},
		{ModulePath: "example.com/c", Version: "v1.0.0"},
		{ModulePath: "example.com/d", Version: "v1.0.0", ReplacePath: "../d"},
	}, mrr.ResolvedDependencies)
}

func TestAttachEdges(t *testing.T) {
	// given
	mods := []golang.GoResolvedDependency{
		{ModulePath: "example.com/main"},
		{ModulePath: "github.com/a/b", Version: "v1.0.0"},
	}
	edges := []moduleEdge{
		{fromPath: "example.com/main", toPath: "github.com/a/b", toVersion: "v1.0.0"},
		{fromPath: "github.com/gone", toPath: "github.com/x/y", toVersion: "v1"}, // unknown source: dropped
	}

	// when
	attachEdges(mods, edges)

	// then
	require.Falsef(t, len(mods[0].Deps) != 1 || mods[0].Deps[0].ModulePath != "github.com/a/b", "edge not attached to source node: %+v", mods[0].Deps)
	assert.Lenf(t, mods[1].Deps, 0, "node with no outgoing edges should have no Deps: %+v", mods[1].Deps)
}

func TestSplitModuleVersion(t *testing.T) {
	// given / when / then
	if p, v := splitModuleVersion("github.com/a/b@v1.2.3"); p != "github.com/a/b" || v != "v1.2.3" {
		t.Errorf("got %q %q", p, v)
	}
	if p, v := splitModuleVersion("example.com/main"); p != "example.com/main" || v != "" {
		t.Errorf("main module (no version) got %q %q", p, v)
	}
}

// TestResolveModuleGraphStdlibOnly exercises the real toolchain path offline:
// a module importing only the standard library resolves with no network access.
func TestResolveModuleGraphStdlibOnly(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	// given: a minimal, dependency-free module on disk
	dir := t.TempDir()
	writeFile(t, dir, "go.mod", "module example.com/testmod\n\ngo 1.21\n")
	writeFile(t, dir, "main.go", "package main\n\nimport \"fmt\"\n\nfunc main() { fmt.Println(\"hi\") }\n")

	// when
	mods, res, err := ResolveModuleGraph(dir)
	require.NoError(t, err, "resolve failed")
	assert.False(t, res.Incomplete, "stdlib-only module should resolve completely")
	assert.Empty(t, res.Unresolved, "stdlib-only module should have no unresolved imports")
	pkgs := res.Packages

	// then: the build list contains the main module
	var main *golang.GoResolvedDependency
	for i := range mods {
		if mods[i].ModulePath == "example.com/testmod" {
			main = &mods[i]
		}
	}
	require.NotNilf(t, main, "main module missing from build list: %+v", mods)
	assert.True(t, main.Main, "main module should have Main=true")

	// and: the package map classifies stdlib and the main package
	var sawStdlib, sawMain bool
	for _, p := range pkgs {
		if p.ImportPath == "fmt" && p.Standard {
			sawStdlib = true
		}
		if p.ImportPath == "example.com/testmod" && p.ModulePath == "example.com/testmod" {
			sawMain = true
		}
	}
	assert.Truef(t, sawStdlib, "expected stdlib package fmt with Standard=true in %+v", pkgs)
	assert.Truef(t, sawMain, "expected the main package mapped to its module in %+v", pkgs)
}

// TestResolveModuleGraphAttachesGoSumHashes resolves a module this package's own tests
// depend on, so it is already in the module cache.
func TestResolveModuleGraphAttachesGoSumHashes(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	t.Setenv("GOWORK", "off")
	dir := t.TempDir()
	writeFile(t, dir, "go.mod", "module example.com/app\n\ngo 1.21\n\nrequire github.com/davecgh/go-spew v1.1.1\n")
	writeFile(t, dir, "go.sum", `github.com/davecgh/go-spew v1.1.1 h1:vj9j/u1bqnvCEfJOwUhtlOARqs3+rkHYY13jYWTU97c=
github.com/davecgh/go-spew v1.1.1/go.mod h1:J7Y8YcW2NihsgmVo/mv3lAwl/skON4iLHjSsI+c5H38=
`)
	writeFile(t, dir, "app.go", "package app\n\nimport _ \"github.com/davecgh/go-spew/spew\"\n")

	mods, _, err := ResolveModuleGraph(dir)

	require.NoError(t, err)
	assert.Contains(t, mods, golang.GoResolvedDependency{
		ModulePath: "github.com/davecgh/go-spew",
		Version:    "v1.1.1",
		ModuleHash: "h1:vj9j/u1bqnvCEfJOwUhtlOARqs3+rkHYY13jYWTU97c=",
		GoModHash:  "h1:J7Y8YcW2NihsgmVo/mv3lAwl/skON4iLHjSsI+c5H38=",
	})
}

// TestResolveModuleGraphOutsideWorkspace: a module below a go.work that doesn't
// use it resolves to its own build list, not the workspace's.
func TestResolveModuleGraphOutsideWorkspace(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	t.Setenv("GOWORK", "")
	// given: a workspace using ./app, with ./tools left out of it
	root := t.TempDir()
	writeFile(t, root, "go.work", "go 1.22\n\nuse ./app\n")
	app, tools := filepath.Join(root, "app"), filepath.Join(root, "tools")
	require.NoError(t, os.Mkdir(app, 0o755))
	require.NoError(t, os.Mkdir(tools, 0o755))
	writeFile(t, app, "go.mod", "module example.com/app\n\ngo 1.22\n")
	writeFile(t, app, "app.go", "package app\n")
	writeFile(t, tools, "go.mod", "module example.com/tools\n\ngo 1.22\n")
	writeFile(t, tools, "tools.go", "package tools\n")

	// when
	mods, res, err := ResolveModuleGraph(tools)

	// then: the build list and package map are the module's own
	require.NoError(t, err, "resolve failed")
	assert.False(t, res.Incomplete, "module outside the workspace should resolve completely")
	assert.Empty(t, res.Unresolved)
	require.Lenf(t, mods, 1, "expected only the tools module in %+v", mods)
	assert.Equal(t, "example.com/tools", mods[0].ModulePath)
	assert.True(t, mods[0].Main)
	require.Len(t, res.Packages, 1)
	assert.Equal(t, "example.com/tools", res.Packages[0].ImportPath)
}

// TestResolveModuleGraphInWorkspace: a module the go.work uses (here via a use
// block) is still resolved in workspace mode.
func TestResolveModuleGraphInWorkspace(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	t.Setenv("GOWORK", "")
	// given
	root := t.TempDir()
	writeFile(t, root, "go.work", "go 1.22\n\nuse (\n\t./app\n\t./lib\n)\n")
	app, lib := filepath.Join(root, "app"), filepath.Join(root, "lib")
	require.NoError(t, os.Mkdir(app, 0o755))
	require.NoError(t, os.Mkdir(lib, 0o755))
	writeFile(t, app, "go.mod", "module example.com/app\n\ngo 1.22\n")
	writeFile(t, app, "app.go", "package app\n")
	writeFile(t, lib, "go.mod", "module example.com/lib\n\ngo 1.22\n")
	writeFile(t, lib, "lib.go", "package lib\n")

	// when
	mods, res, err := ResolveModuleGraph(app)

	// then: the workspace's build list includes both used modules
	require.NoError(t, err, "resolve failed")
	assert.False(t, res.Incomplete)
	var paths []string
	for _, m := range mods {
		paths = append(paths, m.ModulePath)
	}
	assert.ElementsMatch(t, []string{"example.com/app", "example.com/lib"}, paths)
}

func TestParseGoListPackagesComplete(t *testing.T) {
	// given: `go list -e -deps -json ./...` output where everything resolved
	stream := `
{"ImportPath":"fmt","Standard":true}
{"ImportPath":"github.com/cof-primary/otter-actuation/app","Module":{"Path":"github.com/cof-primary/otter-actuation"}}
{"ImportPath":"github.com/cof-primary/go-shared-libraries/gotel","Module":{"Path":"github.com/cof-primary/go-shared-libraries","Version":"v1.2.0"}}
`

	// when
	res := parseGoListPackages([]byte(stream))

	// then
	assert.False(t, res.Incomplete, "no package errored, so resolution is complete")
	assert.Empty(t, res.Unresolved)
	assert.Len(t, res.Packages, 3)
	var sawShared bool
	for _, p := range res.Packages {
		if p.ImportPath == "github.com/cof-primary/go-shared-libraries/gotel" {
			sawShared = p.ModulePath == "github.com/cof-primary/go-shared-libraries" && p.Version == "v1.2.0"
		}
	}
	assert.True(t, sawShared, "used import should map to its providing module")
}

func TestParseGoListPackagesIncomplete(t *testing.T) {
	// given: the used module (go-shared-libraries) failed to resolve
	stream := `
{"ImportPath":"fmt","Standard":true}
{"ImportPath":"github.com/cof-primary/otter-actuation/app","Module":{"Path":"github.com/cof-primary/otter-actuation"},"Incomplete":true,"Error":{"Err":"no required module provides package github.com/cof-primary/go-shared-libraries/cof/cofsecrets"}}
{"ImportPath":"github.com/cof-primary/go-shared-libraries/cof/cofsecrets","Error":{"Err":"no required module provides package github.com/cof-primary/go-shared-libraries/cof/cofsecrets"},"Incomplete":true}
`

	// when
	res := parseGoListPackages([]byte(stream))

	// then: the map cannot be trusted for require removal, and the culprit import is reported
	assert.True(t, res.Incomplete, "an unresolvable imported package must flag the map incomplete")
	assert.Contains(t, res.Unresolved, "github.com/cof-primary/go-shared-libraries/cof/cofsecrets",
		"the import that resolved to no module should be reported for diagnostics")
}

func writeFile(t *testing.T, dir, name, content string) {
	t.Helper()
	require.NoError(t, os.WriteFile(filepath.Join(dir, name), []byte(content), 0o644), "write")
}

func TestParseGoListModulesUnresolvedIncludesErrorText(t *testing.T) {
	// given: `go list -e -m -json all` output where two modules failed lookup with the same error
	stream := `
{"Path":"example.com/m","Main":true,"GoVersion":"1.22"}
{"Path":"github.com/tidwall/redcon","Version":"v1.9.9","Error":{"Err":"module lookup disabled by GOPROXY=off"}}
{"Path":"gonum.org/v1/plot","Version":"v0.99.0","Error":{"Err":"module lookup disabled by GOPROXY=off"}}
`

	// when
	mods, err := parseGoListModules([]byte(stream))

	// then
	assert.Nil(t, mods)
	require.Error(t, err)
	assert.Equal(t, "go list -m: 2 module(s) unresolved (build list unreliable): "+
		"github.com/tidwall/redcon, gonum.org/v1/plot: module lookup disabled by GOPROXY=off", err.Error())
}

func TestParseGoListModulesUnresolvedListsDistinctErrors(t *testing.T) {
	// given: unresolved modules failing for different reasons
	stream := `
{"Path":"example.com/m","Main":true}
{"Path":"github.com/a/cached","Version":"v1.0.0","Error":{"Err":"module lookup disabled by GOPROXY=off"}}
{"Path":"github.com/b/gone","Version":"v0.1.0","Error":{"Err":"reading https://proxy.golang.org/github.com/b/gone/@v/v0.1.0.mod: 404 Not Found"}}
{"Path":"github.com/c/cached","Version":"v2.0.0","Error":{"Err":"module lookup disabled by GOPROXY=off"}}
`

	// when
	_, err := parseGoListModules([]byte(stream))

	// then
	require.Error(t, err)
	assert.Equal(t, "go list -m: 3 module(s) unresolved (build list unreliable): "+
		"github.com/a/cached, github.com/b/gone, github.com/c/cached: "+
		"module lookup disabled by GOPROXY=off; "+
		"reading https://proxy.golang.org/github.com/b/gone/@v/v0.1.0.mod: 404 Not Found", err.Error())
}
