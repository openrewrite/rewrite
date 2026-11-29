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
	"fmt"
	"bytes"
	"encoding/json"
	"go/ast"
	"go/importer"
	goparser "go/parser"
	"go/token"
	"go/types"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// absentMember is asked of every declaration so that every source carries a selector the compiler
// refuses, and a model that resolves everything cannot pass by resolving only what is asked for.
const absentMember = "AbsentMember"

// relationFacts is every answer Go's type system gives about one source: which of its declarations
// name the same type, which are assignable to which, and what each selector on each of them
// resolves to. A case states no question of its own, so no question can be the only one asked, and
// a model insensitive to a distinction the source contains cannot agree by coincidence.
//
// Keys are flat strings so a golden reads in a diff and neither language's shape leaks into it:
// "a|b" for identity, canonical in sorted order; "a->b" for assignability, which is directional;
// "a.Member" for resolution, whose value is the type declaring what resolved, empty when nothing
// did.
type relationFacts struct {
	Feature      string          `json:"feature"`
	Declarations []string        `json:"declarations"`
	Members      []string        `json:"members"`
	Identical    map[string]bool `json:"identical"`
	// NilAssignable is whether Go admits nil as a value of each declaration's type. Go admits it
	// for a pointer, slice, map, channel, function and interface and refuses it everywhere else,
	// where Java's null type is below every reference type, so the two rules cover different sets.
	NilAssignable map[string]bool   `json:"nilAssignable"`
	Assignable    map[string]bool   `json:"assignable"`
	Resolves      map[string]string `json:"resolves"`
	// Locals is the type of each named binding inside a function body, which is where a type
	// switch or an assertion narrows one. A table over package-scope declarations cannot reach
	// them, and narrowing is the only place a name's type depends on where in the code it is read.
	Locals map[string]string `json:"locals"`

	// Shapes is each declaration's kind in Go's own vocabulary, so that a stored type the model
	// recorded as something else is separable from a rule the model applied wrongly to a type it
	// recorded correctly. Stated in Go's terms rather than pre-mapped to the model's, since a kind
	// the model has no node for must register as a difference rather than be flattened into one.
	Shapes map[string]string `json:"shapes"`

	// Names is the fully qualified name go/types gives each declaration's type, which is the name a
	// recipe author writes into a TypeMatcher after reading the source rather than the model.
	Names map[string]string `json:"names"`

	// Components is what each declaration's type holds — a slice's element, a map's key and value,
	// a type argument — named by a declaration identical to it rather than written out, so the
	// comparison stays off the notation each side writes types in. A shape says a type's kind and
	// arity and nothing about its contents, so without this a []int stored as a []string agrees.
	Components map[string][]string `json:"components"`
}

// corpusDirs are the directories of sources the relation is computed over. Each is a label only:
// every source gets every relation, so a source written to probe one question answers the others
// too.
var corpusDirs = []string{
	"assignability-conformance",
	"identity-conformance",
	"method-resolution-conformance",
}

// TestRelationConformanceCorpus records every answer go/types gives about each corpus source. Set
// UPDATE_GOLDENS=1 to write the goldens the Java suite reads; without it, a golden that no longer
// matches what the compiler says fails here, so neither side can drift from the other.
func TestRelationConformanceCorpus(t *testing.T) {
	update := os.Getenv("UPDATE_GOLDENS") != ""
	cases := 0
	for _, dir := range corpusDirs {
		corpusDir := filepath.Join("..", "src", "test", "resources", "testdata", dir)
		entries, err := os.ReadDir(corpusDir)
		require.NoError(t, err, "read %s", dir)
		for _, ent := range entries {
			if ent.IsDir() || !strings.HasSuffix(ent.Name(), ".go") {
				continue
			}
			cases++
			caseName := strings.TrimSuffix(ent.Name(), ".go")
			t.Run(dir+"/"+caseName, func(t *testing.T) {
				source := mustRead(t, filepath.Join(corpusDir, ent.Name()))
				goldenPath := filepath.Join(corpusDir, caseName+".json")

				feature := caseName
				if existing, err := os.ReadFile(goldenPath); err == nil {
					var prior relationFacts
					if json.Unmarshal(existing, &prior) == nil && prior.Feature != "" {
						feature = prior.Feature
					}
				}

				actual := factsOf(t, ent.Name(), source, feature)

				if update {
					// The directional key "a->b" would be escaped to "a->b" by the default
					// encoder, and a golden is read in a diff too often to accept that.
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
				assert.Equal(t, expected.Shapes, actual.Shapes, "shape facts")
				assert.Equal(t, expected.Names, actual.Names, "name facts")
				assert.Equal(t, expected.Components, actual.Components, "component facts")
			})
		}
	}
	require.NotEqual(t, 0, cases, "no cases found in corpus")
}

// ownerOf names the type declaring what a selector resolved to, as "package.Type", or the empty
// string when nothing resolved. A method's owner is its receiver's type, with a pointer receiver
// reported as the type it points to, since promotion does not distinguish the two.
func ownerOf(receiver types.Type, obj types.Object, index []int) string {
	switch member := obj.(type) {
	case *types.Func:
		recv := member.Type().(*types.Signature).Recv()
		if recv == nil {
			return ""
		}
		return namedNameOf(recv.Type())
	case *types.Var:
		// A field carries no owner of its own, so the type declaring it is found by following the
		// embedded fields the lookup went through, all but the last step of which name a type.
		current := receiver
		for _, step := range index[:max(0, len(index)-1)] {
			embedded := structUnder(current)
			if embedded == nil || step >= embedded.NumFields() {
				return ""
			}
			current = embedded.Field(step).Type()
		}
		return namedNameOf(current)
	default:
		return ""
	}
}

// shapesOf is each declaration's kind and, where it has one, its arity. A pointer, a map and a
// channel are named as themselves: the model has no node for any of them, and a comparison that
// pre-mapped them to a class would report agreement where the kind was lost.
// namesOf is the name go/types gives each declaration's type, qualified by its package's import
// path, which is how a reader of the source names it. A type with no name of its own — a slice, a
// map, a func — is omitted, since there is nothing for a pattern to spell.
// componentsOf is what each declaration's type holds, in order, each named by a declaration whose
// type is identical to it. A component no declaration names is recorded as the empty string: the
// consumer skips it rather than guessing, since there is nothing to compare it against.
func componentsOf(declared map[string]types.Type) map[string][]string {
	components := map[string][]string{}
	for name, t := range declared {
		parts := partsOf(types.Unalias(t))
		if len(parts) == 0 {
			continue
		}
		named := make([]string, 0, len(parts))
		for _, part := range parts {
			named = append(named, declarationIdenticalTo(part, declared))
		}
		components[name] = named
	}
	return components
}

func partsOf(t types.Type) []types.Type {
	switch u := t.(type) {
	case *types.Named:
		args := u.TypeArgs()
		if args == nil {
			return nil
		}
		parts := make([]types.Type, 0, args.Len())
		for i := 0; i < args.Len(); i++ {
			parts = append(parts, args.At(i))
		}
		return parts
	case *types.Slice:
		return []types.Type{u.Elem()}
	case *types.Array:
		return []types.Type{u.Elem()}
	case *types.Pointer:
		return []types.Type{u.Elem()}
	case *types.Chan:
		return []types.Type{u.Elem()}
	case *types.Map:
		return []types.Type{u.Key(), u.Elem()}
	default:
		return nil
	}
}

func declarationIdenticalTo(t types.Type, declared map[string]types.Type) string {
	for _, name := range sortedKeys(declared) {
		if types.Identical(t, declared[name]) {
			return name
		}
	}
	return ""
}

func namesOf(declared map[string]types.Type) map[string]string {
	names := map[string]string{}
	for name, t := range declared {
		qualified := namedNameOf(t)
		if qualified == "" {
			// A basic type is predeclared rather than declared in a package, so it has no
			// qualified name — but it has the name a reader writes, which is the thing under test.
			// A struct, slice, map, channel or func literal has no name at all, and is left out
			// because there is nothing a pattern could spell.
			if basic, ok := types.Unalias(t).(*types.Basic); ok {
				qualified = basic.Name()
			}
		}
		if qualified != "" {
			names[name] = qualified
		}
	}
	return names
}

func shapesOf(declared map[string]types.Type) map[string]string {
	shapes := map[string]string{}
	for name, t := range declared {
		shapes[name] = shapeOf(t)
	}
	return shapes
}

func shapeOf(t types.Type) string {
	switch u := types.Unalias(t).(type) {
	case *types.Named:
		if args := u.TypeArgs(); args != nil && args.Len() > 0 {
			return fmt.Sprintf("parameterized/%d", args.Len())
		}
		// A defined type's kind is its own, not its underlying's: the model stores a class for it
		// either way, and a defined type over a slice is the case that distinguishes them.
		return "named"
	case *types.Pointer:
		return "pointer"
	case *types.Slice:
		return "slice"
	case *types.Array:
		return "array"
	case *types.Map:
		return "map"
	case *types.Chan:
		return "chan"
	case *types.Signature:
		return "func"
	case *types.Interface:
		return "interface"
	case *types.Struct:
		return "struct"
	case *types.Basic:
		return "basic"
	case *types.TypeParam:
		return "type-parameter"
	default:
		return "other"
	}
}

// localsOf is the type of every named binding declared inside a function body, by name. A type
// switch binds its own object per clause, which go/types records as an implicit rather than a
// definition. Names are assumed distinct across a source, since a model reached by name has no
// other way to tell two bindings apart.
func localsOf(pkg *types.Package, info *types.Info, declared map[string]types.Type) map[string]string {
	bound := map[string]types.Type{}
	repeated := map[string]bool{}
	record := func(name string, t types.Type) {
		if name == "_" {
			return
		}
		if _, seen := bound[name]; seen {
			repeated[name] = true
			return
		}
		bound[name] = t
	}
	for _, obj := range info.Defs {
		if v, ok := obj.(*types.Var); ok && v.Parent() != nil && v.Parent() != pkg.Scope() {
			record(v.Name(), v.Type())
		}
	}
	for node, obj := range info.Implicits {
		if _, isClause := node.(*ast.CaseClause); isClause && obj != nil {
			record(obj.Name(), obj.Type())
		}
	}

	// A binding's type is named by a declaration it is identical to rather than written out, so
	// the fact compares types rather than the notation each language writes them in. A name bound
	// in more than one function is dropped: a model reached by name cannot tell those apart.
	locals := map[string]string{}
	for name, t := range bound {
		if repeated[name] {
			continue
		}
		for _, declaration := range sortedKeys(declared) {
			if types.Identical(t, declared[declaration]) {
				locals[name] = declaration
				break
			}
		}
	}
	return locals
}

func sortedKeys(m map[string]types.Type) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

// structUnder is the struct a type is, or the struct its pointer points to, or nil.
func structUnder(t types.Type) *types.Struct {
	if ptr, ok := t.Underlying().(*types.Pointer); ok {
		t = ptr.Elem()
	}
	st, _ := t.Underlying().(*types.Struct)
	return st
}

// namedNameOf is a type's "package.Type", following a pointer to what it points to, or the empty
// string for a type no declaration names. An alias is resolved to what it names, which is the same
// type and the name the declaration of the member actually carries.
func namedNameOf(t types.Type) string {
	t = types.Unalias(t)
	if ptr, ok := t.(*types.Pointer); ok {
		t = types.Unalias(ptr.Elem())
	}
	named, ok := t.(*types.Named)
	if !ok || named.Obj().Pkg() == nil {
		return ""
	}
	// The import path, not the package name, since that is what the model's fully qualified name
	// carries. For a lone source checked as "conformance" the two coincide.
	return named.Obj().Pkg().Path() + "." + named.Obj().Name()
}

// factsOf type-checks one source and answers every question the relation covers about it.
func factsOf(t *testing.T, filename, source, feature string) relationFacts {
	t.Helper()
	fset := token.NewFileSet()
	file, err := goparser.ParseFile(fset, filename, source, 0)
	require.NoError(t, err, "parse %s", filename)
	conf := types.Config{Importer: importer.Default()}
	info := &types.Info{
		Defs:      map[*ast.Ident]types.Object{},
		Implicits: map[ast.Node]types.Object{},
	}
	pkg, err := conf.Check("conformance", fset, []*ast.File{file}, info)
	require.NoError(t, err, "type-check %s", filename)
	return factsFrom(pkg, []*ast.File{file}, info, feature)
}

// factsFrom answers every question the relation covers about the declarations of one package. A
// declaration's type may come from another package, which is what a cross-package case is for.
func factsFrom(pkg *types.Package, files []*ast.File, info *types.Info, feature string) relationFacts {
	scope := pkg.Scope()
	var names []string
	declared := map[string]types.Type{}
	for _, name := range scope.Names() {
		switch obj := scope.Lookup(name).(type) {
		// A constant carries a type of its own, untyped until it is used, which has no counterpart
		// in a model whose constants are typed where they are written. A function belongs to no
		// type, which a model that reaches a method through its owner has nowhere to put.
		case *types.Var, *types.TypeName, *types.Const, *types.Func:
			names = append(names, name)
			declared[name] = obj.Type()
		}
	}
	sort.Strings(names)

	// Every name the file declares as a member of anything, so a selector on any declaration is
	// asked about every one of them. A struct embeds mainly to promote fields, so a method set
	// alone would leave Go's commonest composition unasked.
	members := map[string]bool{absentMember: true}
	inspect := func(n ast.Node) bool {
		switch node := n.(type) {
		case *ast.FuncDecl:
			if node.Recv != nil {
				members[node.Name.Name] = true
			}
		case *ast.StructType:
			for _, field := range node.Fields.List {
				for _, fieldName := range field.Names {
					members[fieldName.Name] = true
				}
			}
		case *ast.InterfaceType:
			for _, method := range node.Methods.List {
				for _, methodName := range method.Names {
					members[methodName.Name] = true
				}
			}
		}
		return true
	}
	for _, file := range files {
		ast.Inspect(file, inspect)
	}
	var memberNames []string
	for member := range members {
		memberNames = append(memberNames, member)
	}
	sort.Strings(memberNames)

	facts := relationFacts{
		Feature:       feature,
		Declarations:  names,
		Members:       memberNames,
		Identical:     map[string]bool{},
		NilAssignable: map[string]bool{},
		Assignable:    map[string]bool{},
		Resolves:      map[string]string{},
		Locals:        localsOf(pkg, info, declared),
		Shapes:        shapesOf(declared),
		Names:         namesOf(declared),
		Components:    componentsOf(declared),
	}
	for i, left := range names {
		for j, right := range names {
			if i < j {
				facts.Identical[left+"|"+right] = types.Identical(declared[left], declared[right])
			}
			if i != j {
				facts.Assignable[left+"->"+right] = types.AssignableTo(declared[left], declared[right])
			}
		}
		facts.NilAssignable[left] = types.AssignableTo(types.Typ[types.UntypedNil], declared[left])
		for _, member := range memberNames {
			// A declared variable is addressable, so a pointer receiver's method is in reach of it.
			obj, index, _ := types.LookupFieldOrMethod(declared[left], true, pkg, member)
			facts.Resolves[left+"."+member] = ownerOf(declared[left], obj, index)
		}
	}
	return facts
}
