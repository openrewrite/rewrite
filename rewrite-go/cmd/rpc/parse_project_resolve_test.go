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

package main

import (
	"encoding/json"
	"io"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"

	"github.com/stretchr/testify/assert"

	"golang.org/x/mod/sumdb/dirhash"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

// TestParseProjectResolvesModuleGraph pins the parse-time resolution wiring:
// handleParseProject must run the go toolchain against the module dir and land
// the resolved build list + package->module map on the GoResolutionResult
// marker. Uses a stdlib-only module so resolution needs no network.
func TestParseProjectResolvesModuleGraph(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}

	// given: a dependency-free module on disk
	s, _ := newTestServer(t)
	projectDir := t.TempDir()
	writeFile(t, filepath.Join(projectDir, "go.mod"), "module example.com/foo\n\ngo 1.21\n")
	writeFile(t, filepath.Join(projectDir, "main.go"),
		"package main\n\nimport \"fmt\"\n\nfunc main() { fmt.Println(\"hi\") }\n")

	relativeTo := projectDir
	params, err := json.Marshal(parseProjectRequest{ProjectPath: projectDir, RelativeTo: &relativeTo})
	require.NoError(t, err, "marshal params")

	// when
	if _, rpcErr := s.handleParseProject(params); rpcErr != nil {
		t.Fatalf("handleParseProject: %v", rpcErr.Message)
	}

	// then: the GoResolutionResult marker carries toolchain-resolved data
	mrr := findGoResolutionResult(t, s)

	var main *golang.GoResolvedDependency
	for i := range mrr.ResolvedDependencies {
		if mrr.ResolvedDependencies[i].ModulePath == "example.com/foo" {
			main = &mrr.ResolvedDependencies[i]
		}
	}
	require.NotNilf(t, main, "main module missing from resolved build list: %+v", mrr.ResolvedDependencies)
	assert.True(t, main.Main, "main module should have Main=true")

	var sawStdlib, sawMainPkg bool
	for _, p := range mrr.PackageModules {
		if p.ImportPath == "fmt" && p.Standard {
			sawStdlib = true
		}
		if p.ImportPath == "example.com/foo" && p.ModulePath == "example.com/foo" {
			sawMainPkg = true
		}
	}
	assert.Truef(t, sawStdlib, "expected stdlib package fmt (Standard) in PackageModules: %+v", mrr.PackageModules)
	assert.Truef(t, sawMainPkg, "expected the main package mapped to its module in PackageModules: %+v", mrr.PackageModules)
}

func TestParseProjectResolvesTestOnlyDependency(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}

	// given: a module whose only use of example.com/bar is from a _test.go file
	s, _ := newTestServer(t)
	projectDir := t.TempDir()
	writeFile(t, filepath.Join(projectDir, "go.mod"),
		"module example.com/foo\n\ngo 1.21\n\nrequire example.com/bar v0.0.0\n\nreplace example.com/bar => ./bar\n")
	writeFile(t, filepath.Join(projectDir, "main.go"),
		"package main\n\nimport \"fmt\"\n\nfunc main() { fmt.Println(\"hi\") }\n")
	writeFile(t, filepath.Join(projectDir, "main_test.go"),
		"package main\n\nimport (\n\t\"testing\"\n\n\t\"example.com/bar\"\n)\n\nfunc TestBar(t *testing.T) { _ = bar.Hello() }\n")
	writeFile(t, filepath.Join(projectDir, "bar", "go.mod"), "module example.com/bar\n\ngo 1.21\n")
	writeFile(t, filepath.Join(projectDir, "bar", "bar.go"),
		"package bar\n\nfunc Hello() string { return \"hi\" }\n")

	relativeTo := projectDir
	params, err := json.Marshal(parseProjectRequest{ProjectPath: projectDir, RelativeTo: &relativeTo})
	require.NoError(t, err, "marshal params")

	// when
	if _, rpcErr := s.handleParseProject(params); rpcErr != nil {
		t.Fatalf("handleParseProject: %v", rpcErr.Message)
	}

	// then: the test-only dependency is mapped to its providing module
	mrr := findGoResolutionResult(t, s)

	var sawTestDep bool
	for _, p := range mrr.PackageModules {
		if p.ImportPath == "example.com/bar" && p.ModulePath == "example.com/bar" {
			sawTestDep = true
		}
	}
	assert.Truef(t, sawTestDep, "expected test-only dependency example.com/bar in PackageModules: %+v", mrr.PackageModules)
}

// TestParseProjectListsReplacedModuleOnce pins that a replaced module is one
// dependency naming its replacement, whatever versions of it go.sum hashes.
func TestParseProjectListsReplacedModuleOnce(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	// given: a proxy serving only the replacement
	proxy := t.TempDir()
	versions := filepath.Join(proxy, "example.com", "bar", "@v")
	writeFile(t, filepath.Join(versions, "v1.2.0.mod"), "module example.com/bar\n\ngo 1.21\n")
	writeFile(t, filepath.Join(versions, "v1.2.0.info"), `{"Version":"v1.2.0"}`)
	t.Setenv("GOPROXY", "file:///"+strings.TrimPrefix(filepath.ToSlash(proxy), "/"))
	t.Setenv("GONOPROXY", "none")
	t.Setenv("GOMODCACHE", t.TempDir())
	hash, err := dirhash.Hash1([]string{"go.mod"}, func(string) (io.ReadCloser, error) {
		return io.NopCloser(strings.NewReader("module example.com/bar\n\ngo 1.21\n")), nil
	})
	require.NoError(t, err)

	// when: go.sum also hashes a version the build does not use
	mrr := parseGoProject(t, map[string]string{
		"go.mod":  "module example.com/foo\n\ngo 1.21\n\nrequire example.com/bar v1.0.0\n\nreplace example.com/bar => example.com/bar v1.2.0\n",
		"go.sum":  "example.com/bar v1.1.0/go.mod " + hash + "\nexample.com/bar v1.2.0/go.mod " + hash + "\n",
		"main.go": "package main\n\nfunc main() {}\n",
	})

	// then
	require.Equal(t, golang.GoResolutionResolved, mrr.ResolutionStatus, mrr.ResolutionError)
	assert.Equal(t, []golang.GoResolvedDependency{{
		ModulePath: "example.com/bar", Version: "v1.0.0",
		ReplacePath: "example.com/bar", ReplaceVersion: "v1.2.0", ModuleGoVersion: "1.21",
	}}, dependenciesOf(mrr))
}

// TestParseProjectFallsBackToGoMod pins that go.mod names the versions when the
// toolchain cannot, and that go.sum adds only their hashes.
func TestParseProjectFallsBackToGoMod(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	t.Setenv("GOPROXY", "off")
	mrr := parseGoProject(t, map[string]string{
		"go.mod": "module example.com/foo\n\ngo 1.21\n\nrequire (\n" +
			"\texample.com/none/a v1.2.3\n" +
			"\texample.com/none/b v1.0.0 // indirect\n" +
			"\texample.com/none/unhashed v0.1.0\n)\n\n" +
			"replace example.com/none/b => example.com/none/fork v1.0.1\n",
		"go.sum": "example.com/none/a v1.1.0/go.mod h1:old=\n" +
			"example.com/none/a v1.2.3 h1:a=\n" +
			"example.com/none/a v1.2.3/go.mod h1:amod=\n" +
			"example.com/none/fork v1.0.1 h1:fork=\n",
		"main.go": "package main\n\nfunc main() {}\n",
	})

	require.Equal(t, golang.GoResolutionGoSumOnly, mrr.ResolutionStatus)
	assert.Equal(t, []golang.GoResolvedDependency{
		{ModulePath: "example.com/none/a", Version: "v1.2.3", ModuleHash: "h1:a=", GoModHash: "h1:amod="},
		{ModulePath: "example.com/none/b", Version: "v1.0.0", Indirect: true, ReplacePath: "example.com/none/fork", ReplaceVersion: "v1.0.1"},
		{ModulePath: "example.com/none/unhashed", Version: "v0.1.0"},
	}, dependenciesOf(mrr))
}

// TestParseProjectDoesNotTrustAnImportedExcludedRequire pins that a require Go
// ignores because its version is excluded does not look unused: recipes that
// remove requires missing from the build list act only on a RESOLVED result.
func TestParseProjectDoesNotTrustAnImportedExcludedRequire(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	t.Setenv("GOPROXY", "off")
	mrr := parseGoProject(t, map[string]string{
		"go.mod":  "module example.com/foo\n\ngo 1.21\n\nrequire example.com/bar v1.0.0\n\nexclude example.com/bar v1.0.0\n",
		"go.sum":  "example.com/bar v1.0.0 h1:a=\nexample.com/bar v1.0.0/go.mod h1:amod=\n",
		"main.go": "package main\n\nimport \"example.com/bar\"\n\nfunc main() { bar.Hello() }\n",
	})

	assert.NotEqual(t, golang.GoResolutionResolved, mrr.ResolutionStatus)
	assert.Empty(t, dependenciesOf(mrr))
}

func parseGoProject(t *testing.T, files map[string]string) golang.GoResolutionResult {
	t.Helper()
	s, _ := newTestServer(t)
	projectDir := t.TempDir()
	for name, content := range files {
		writeFile(t, filepath.Join(projectDir, name), content)
	}
	params, err := json.Marshal(parseProjectRequest{ProjectPath: projectDir, RelativeTo: &projectDir})
	require.NoError(t, err, "marshal params")
	if _, rpcErr := s.handleParseProject(params); rpcErr != nil {
		t.Fatalf("handleParseProject: %v", rpcErr.Message)
	}
	return findGoResolutionResult(t, s)
}

// dependenciesOf is the resolved list without the main module or graph edges.
func dependenciesOf(mrr golang.GoResolutionResult) []golang.GoResolvedDependency {
	var deps []golang.GoResolvedDependency
	for _, d := range mrr.ResolvedDependencies {
		if !d.Main {
			d.Deps = nil
			deps = append(deps, d)
		}
	}
	return deps
}

// TestParseProjectDegradesToGoSumOnlyWhenModuleUnresolvable pins Defect 2 from
// moderneinc/customer-requests#3150: when the toolchain cannot resolve the build
// list (here forced with GOPROXY=off, mimicking a worker behind an unreachable
// proxy), the parser must fall back to go.mod but say so — set ResolutionStatus
// to GO_SUM_ONLY and attach a warning — rather than silently emitting a partial,
// stale dependency set that looks like a successful resolution.
func TestParseProjectDegradesToGoSumOnlyWhenModuleUnresolvable(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	// given: every module fetch fails (no network, no cache entry for this module)
	t.Setenv("GOPROXY", "off")
	s, _ := newTestServer(t)
	projectDir := t.TempDir()
	writeFile(t, filepath.Join(projectDir, "go.mod"),
		"module example.com/foo\n\ngo 1.21\n\nrequire example.com/does/not/exist/xyz v1.2.3\n")
	writeFile(t, filepath.Join(projectDir, "main.go"), "package main\n\nfunc main() {}\n")
	writeFile(t, filepath.Join(projectDir, "go.sum"),
		"example.com/does/not/exist/xyz v1.2.3 h1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=\n"+
			"example.com/does/not/exist/xyz v1.2.3/go.mod h1:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\n")

	relativeTo := projectDir
	params, err := json.Marshal(parseProjectRequest{ProjectPath: projectDir, RelativeTo: &relativeTo})
	require.NoError(t, err, "marshal params")

	// when
	if _, rpcErr := s.handleParseProject(params); rpcErr != nil {
		t.Fatalf("handleParseProject: %v", rpcErr.Message)
	}

	// then: the marker reports the degradation instead of a false-clean resolution
	mrr := findGoResolutionResult(t, s)
	assert.Equalf(t, golang.GoResolutionGoSumOnly, mrr.ResolutionStatus,
		"expected the go.mod fallback, got %q", mrr.ResolutionStatus)
	// go.mod still supplies the dependency (with its go.sum hashes), but this is
	// what the module requires, not the toolchain-selected build list
	require.NotNilf(t, mrr.FindResolved("example.com/does/not/exist/xyz"),
		"go.mod-derived dependency missing: %+v", mrr.ResolvedDependencies)

	// and the degradation is visible as a warning, not just a server log line
	gm := findGoMod(t, s)
	assert.Truef(t, hasGoSumOnlyWarning(gm),
		"expected a Markup.Warn about the go.mod fallback: %+v", gm.Markers.Entries())
}

// TestParseProjectRecordsUnresolvedImportsWhenIncomplete pins that an INCOMPLETE
// resolution (build list resolves, but an import maps to no module) names the
// offending import paths on the marker, so a recipe skipping graph-dependent work
// can report exactly what blocked it rather than a bare "no changes". A self-import
// of a non-existent package reproduces this with no network.
func TestParseProjectRecordsUnresolvedImportsWhenIncomplete(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	// given: the build list resolves (no external requires), but main.go imports a
	// package that does not exist, so the package->module map is incomplete
	t.Setenv("GOPROXY", "off")
	s, _ := newTestServer(t)
	projectDir := t.TempDir()
	writeFile(t, filepath.Join(projectDir, "go.mod"), "module example.com/foo\n\ngo 1.21\n")
	writeFile(t, filepath.Join(projectDir, "main.go"),
		"package main\n\nimport \"example.com/foo/nonexistent\"\n\nfunc main() { _ = nonexistent.X }\n")

	relativeTo := projectDir
	params, err := json.Marshal(parseProjectRequest{ProjectPath: projectDir, RelativeTo: &relativeTo})
	require.NoError(t, err, "marshal params")

	// when
	if _, rpcErr := s.handleParseProject(params); rpcErr != nil {
		t.Fatalf("handleParseProject: %v", rpcErr.Message)
	}

	// then
	mrr := findGoResolutionResult(t, s)
	require.Equalf(t, golang.GoResolutionIncomplete, mrr.ResolutionStatus,
		"expected INCOMPLETE resolution, got %q", mrr.ResolutionStatus)
	assert.Containsf(t, mrr.UnresolvedImports, "example.com/foo/nonexistent",
		"unresolved import must be recorded on the marker: %+v", mrr.UnresolvedImports)
}

// TestParseProjectRecordsResolutionErrorWhenGoSumOnly pins that a GO_SUM_ONLY
// fallback records the toolchain failure reason on the marker (not only in a
// server log line), so a recipe can surface why the module could not be tidied.
func TestParseProjectRecordsResolutionErrorWhenGoSumOnly(t *testing.T) {
	if _, err := exec.LookPath("go"); err != nil {
		t.Skip("go toolchain not on PATH")
	}
	// given: every module fetch fails (no network, no cache entry for this module)
	t.Setenv("GOPROXY", "off")
	s, _ := newTestServer(t)
	projectDir := t.TempDir()
	writeFile(t, filepath.Join(projectDir, "go.mod"),
		"module example.com/foo\n\ngo 1.21\n\nrequire example.com/does/not/exist/xyz v1.2.3\n")
	writeFile(t, filepath.Join(projectDir, "main.go"), "package main\n\nfunc main() {}\n")
	writeFile(t, filepath.Join(projectDir, "go.sum"),
		"example.com/does/not/exist/xyz v1.2.3 h1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=\n"+
			"example.com/does/not/exist/xyz v1.2.3/go.mod h1:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\n")

	relativeTo := projectDir
	params, err := json.Marshal(parseProjectRequest{ProjectPath: projectDir, RelativeTo: &relativeTo})
	require.NoError(t, err, "marshal params")

	// when
	if _, rpcErr := s.handleParseProject(params); rpcErr != nil {
		t.Fatalf("handleParseProject: %v", rpcErr.Message)
	}

	// then
	mrr := findGoResolutionResult(t, s)
	require.Equalf(t, golang.GoResolutionGoSumOnly, mrr.ResolutionStatus,
		"expected GO_SUM_ONLY fallback, got %q", mrr.ResolutionStatus)
	assert.NotEmpty(t, mrr.ResolutionError, "the toolchain failure reason must be recorded on the marker")
}

func findGoMod(t *testing.T, s *server) *golang.GoMod {
	t.Helper()
	for _, obj := range s.localObjects {
		if gm, ok := obj.(*golang.GoMod); ok {
			return gm
		}
	}
	t.Fatal("no GoMod produced")
	return nil
}

func hasGoSumOnlyWarning(gm *golang.GoMod) bool {
	for _, m := range gm.Markers.Entries() {
		if warn, ok := m.(java.Markup); ok && warn.Level == java.MarkupWarnLevel &&
			strings.Contains(warn.Message, "read from go.mod") {
			return true
		}
	}
	return false
}

func findGoResolutionResult(t *testing.T, s *server) golang.GoResolutionResult {
	t.Helper()
	for _, obj := range s.localObjects {
		gm, ok := obj.(*golang.GoMod)
		if !ok {
			continue
		}
		for _, m := range gm.Markers.Entries() {
			if mrr, ok := m.(golang.GoResolutionResult); ok {
				return mrr
			}
		}
	}
	t.Fatal("no GoResolutionResult marker found on any produced GoMod")
	return golang.GoResolutionResult{}
}
