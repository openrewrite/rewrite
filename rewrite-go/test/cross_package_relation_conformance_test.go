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

package test

import (
	"bytes"
	"encoding/json"
	"go/ast"
	"go/build"
	"go/importer"
	goparser "go/parser"
	"go/token"
	"go/types"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// localImporter resolves a module's own packages to ones already type-checked, falling back to the
// standard library for anything else.
type localImporter map[string]*types.Package

func (l localImporter) Import(path string) (*types.Package, error) {
	if pkg, ok := l[path]; ok {
		return pkg, nil
	}
	return importer.Default().Import(path)
}

var modulePattern = regexp.MustCompile(`(?m)^module\s+(\S+)`)

// TestCrossPackageRelationConformanceCorpus records what Go says about the declarations of a
// module's root package when their types are declared in a sibling package.
//
// Several of Go's rules are package-scoped and cannot be stated in one file. A type outside the
// package declaring an interface cannot implement that interface's unexported method, however it
// names its own; and a type's identity carries the package that declared it, so two packages
// declaring one shape declare two types. A model that reads satisfaction from a method set alone,
// and names a type without the package it came from, has no way to answer either.
//
// Set UPDATE_GOLDENS=1 to write the goldens the Java suite reads.
func TestCrossPackageRelationConformanceCorpus(t *testing.T) {
	update := os.Getenv("UPDATE_GOLDENS") != ""
	root := filepath.Join("..", "src", "test", "resources", "testdata", "cross-package-conformance")
	entries, err := os.ReadDir(root)
	require.NoError(t, err, "read corpus dir")
	cases := 0
	for _, ent := range entries {
		if !ent.IsDir() {
			continue
		}
		cases++
		caseName := ent.Name()
		t.Run(caseName, func(t *testing.T) {
			dir := filepath.Join(root, caseName)
			goMod := mustRead(t, filepath.Join(dir, "go.mod"))
			match := modulePattern.FindStringSubmatch(goMod)
			require.Len(t, match, 2, "a module directive in %s/go.mod", caseName)
			modulePath := match[1]

			fset := token.NewFileSet()
			resolved := localImporter{}

			// Sibling packages are checked first, so the root package's imports of them resolve.
			children, err := os.ReadDir(dir)
			require.NoError(t, err, "read %s", caseName)
			for _, child := range children {
				if !child.IsDir() {
					continue
				}
				importPath := modulePath + "/" + child.Name()
				pkg, _, _ := checkPackage(t, fset, filepath.Join(dir, child.Name()), importPath, resolved)
				resolved[importPath] = pkg
			}

			// The root package is checked under its package clause, not the module path, because
			// that is the name the model gives a type of the package it is parsing. The model
			// names a type of an *imported* package by its import path instead, so the two
			// conventions differ within one model; the sibling above keeps its import path so each
			// side of a fact is named the way the model names it. That asymmetry is a finding of
			// its own — a matcher written against one form will not match the other — and it is
			// recorded here rather than left to surface as every cross-package fact diverging.
			rootName := rootPackageName(t, dir)
			pkg, files, info := checkPackage(t, fset, dir, rootName, resolved)

			goldenPath := filepath.Join(dir, "facts.json")
			feature := caseName
			if existing, readErr := os.ReadFile(goldenPath); readErr == nil {
				var prior relationFacts
				if json.Unmarshal(existing, &prior) == nil && prior.Feature != "" {
					feature = prior.Feature
				}
			}
			actual := factsFrom(pkg, files, info, feature)

			if update {
				var buf bytes.Buffer
				encoder := json.NewEncoder(&buf)
				encoder.SetEscapeHTML(false)
				encoder.SetIndent("", "  ")
				require.NoError(t, encoder.Encode(actual), "marshal")
				require.NoError(t, os.WriteFile(goldenPath, buf.Bytes(), 0o644), "write golden")
				return
			}

			goldenBytes, err := os.ReadFile(goldenPath)
			require.NoError(t, err, "read golden; run with UPDATE_GOLDENS=1 to write it")
			var expected relationFacts
			require.NoError(t, json.Unmarshal(goldenBytes, &expected), "unmarshal golden")

			assert.Equal(t, expected.Declarations, actual.Declarations, "declarations")
			assert.Equal(t, expected.Members, actual.Members, "members")
			assert.Equal(t, expected.Identical, actual.Identical, "identity facts")
			assert.Equal(t, expected.NilAssignable, actual.NilAssignable, "nil facts")
			assert.Equal(t, expected.Assignable, actual.Assignable, "assignability facts")
			assert.Equal(t, expected.Resolves, actual.Resolves, "resolution facts")
			assert.Equal(t, expected.Locals, actual.Locals, "local binding facts")
		})
	}
	require.NotEqual(t, 0, cases, "no cases found in corpus")
}

// rootPackageName is the package clause of the .go files directly in dir.
func rootPackageName(t *testing.T, dir string) string {
	t.Helper()
	entries, err := os.ReadDir(dir)
	require.NoError(t, err, "read %s", dir)
	fset := token.NewFileSet()
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".go") {
			continue
		}
		path := filepath.Join(dir, entry.Name())
		parsed, parseErr := goparser.ParseFile(fset, path, mustRead(t, path), goparser.PackageClauseOnly)
		require.NoError(t, parseErr, "parse the package clause of %s", path)
		return parsed.Name.Name
	}
	t.Fatalf("%s declares no package", dir)
	return ""
}

// checkPackage type-checks the .go files directly in dir as the package named importPath.
func checkPackage(t *testing.T, fset *token.FileSet, dir, importPath string,
	resolved localImporter) (*types.Package, []*ast.File, *types.Info) {
	t.Helper()
	entries, err := os.ReadDir(dir)
	require.NoError(t, err, "read %s", dir)
	var files []*ast.File
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".go") {
			continue
		}
		// A build constraint decides whether a file belongs to the package at all, so a source the
		// host configuration excludes is not type-checked and declares nothing. The model builds
		// its own context the same way, which is what a constrained case compares.
		switch included, matchErr := build.Default.MatchFile(dir, entry.Name()); {
		case matchErr != nil:
			require.NoError(t, matchErr, "apply build constraints to %s", entry.Name())
		case !included:
			continue
		}
		path := filepath.Join(dir, entry.Name())
		parsed, parseErr := goparser.ParseFile(fset, path, mustRead(t, path), 0)
		require.NoError(t, parseErr, "parse %s", path)
		files = append(files, parsed)
	}
	require.NotEmpty(t, files, "%s declares a package", dir)
	conf := types.Config{Importer: resolved}
	info := &types.Info{
		Defs:      map[*ast.Ident]types.Object{},
		Implicits: map[ast.Node]types.Object{},
	}
	pkg, err := conf.Check(importPath, fset, files, info)
	require.NoError(t, err, "type-check %s", importPath)
	return pkg, files, info
}
