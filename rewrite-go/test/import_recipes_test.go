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
	"testing"

	"github.com/google/uuid"

	"github.com/openrewrite/rewrite/rewrite-go/internal/testrecipes"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe"
	recipes "github.com/openrewrite/rewrite/rewrite-go/pkg/recipe/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/template"
	. "github.com/openrewrite/rewrite/rewrite-go/pkg/test"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/visitor"
)

func strPtr(s string) *string { return &s }

// stripQualifierAttribution rewrites `y.Hello()` into an equivalent call
// whose qualifier identifier and method type carry no attribution,
// mimicking a hand-built cross-package call node.
type stripQualifierAttribution struct {
	recipe.Base
}

func (r *stripQualifierAttribution) Name() string {
	return "org.openrewrite.golang.test.StripQualifierAttribution"
}
func (r *stripQualifierAttribution) DisplayName() string { return "Strip qualifier attribution" }
func (r *stripQualifierAttribution) Description() string {
	return "Replaces the qualifier of `y.Hello()` with an un-attributed identifier."
}

func (r *stripQualifierAttribution) Editor() recipe.TreeVisitor {
	return visitor.Init(&stripQualifierVisitor{})
}

type stripQualifierVisitor struct {
	visitor.GoVisitor
}

func (v *stripQualifierVisitor) VisitMethodInvocation(mi *java.MethodInvocation, p any) java.J {
	if mi.Name == nil || mi.Name.Name != "Hello" || mi.Select == nil {
		return v.GoVisitor.VisitMethodInvocation(mi, p)
	}
	qualifier, ok := mi.Select.Element.(*java.Identifier)
	if !ok {
		return v.GoVisitor.VisitMethodInvocation(mi, p)
	}
	c := *mi
	sel := *mi.Select
	sel.Element = &java.Identifier{ID: uuid.New(), Prefix: qualifier.Prefix, Name: qualifier.Name}
	c.Select = &sel
	c.MethodType = nil
	return v.GoVisitor.VisitMethodInvocation(&c, p)
}

type handBuiltCallThenRemoveUnused struct {
	recipe.Base
}

func (r *handBuiltCallThenRemoveUnused) Name() string {
	return "org.openrewrite.golang.test.HandBuiltCallThenRemoveUnused"
}
func (r *handBuiltCallThenRemoveUnused) DisplayName() string {
	return "Hand-built call then remove unused"
}
func (r *handBuiltCallThenRemoveUnused) Description() string {
	return "Strips qualifier attribution, then removes unused imports."
}
func (r *handBuiltCallThenRemoveUnused) RecipeList() []recipe.Recipe {
	return []recipe.Recipe{&stripQualifierAttribution{}, &recipes.RemoveUnusedImports{}}
}

func TestRemoveUnusedImports_KeepsImportReferencedByUnattributedQualifier(t *testing.T) {
	// given a file whose only use of `github.com/x/y` is a call whose
	// qualifier is stripped of attribution (as a hand-built node would be)
	// when RemoveUnusedImports runs after
	// then the import survives on the lexical qualifier match alone
	spec := NewRecipeSpec().WithRecipe(&handBuiltCallThenRemoveUnused{})
	// stripQualifierAttribution swaps in a fresh, un-attributed qualifier that
	// prints identically, so the tree legitimately differs from the parsed one.
	spec.CheckUnchangedTreeIdentity = false
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"fmt"
				"github.com/x/y"
			)

			func main() {
				fmt.Println("hi")
				_ = y.Hello()
			}
		`),
	)
}

func TestAddImport_NoOpWhenAlreadyImported(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "fmt"})
	spec.RewriteRun(t,
		Golang(`
			package main

			import "fmt"

			func main() { fmt.Println("hi") }
		`),
	)
}

func TestAddImport_AddsToExistingBlock(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"})
	before := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	after := `
		package main

		import (
			"fmt"
			"strings"
		)

		func main() { fmt.Println("hi") }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_AddsToFileWithNoImports(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "fmt"})
	before := `
		package main

		func main() {}
	`
	after := `
		package main

		import "fmt"

		func main() {}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_AddsAliasedImportToFileWithNoImports(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "net/http/pprof", Alias: strPtr("_")})
	before := `
		package main

		func main() {}
	`
	after := `
		package main

		import _ "net/http/pprof"

		func main() {}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_PromotesAliasedImportToGroupedBlock(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "fmt"})
	before := `
		package main

		import _ "net/http/pprof"

		func main() {}
	`
	after := `
		package main

		import (
			_ "net/http/pprof"
			"fmt"
		)

		func main() {}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_PromotesUngroupedLaterDeclaration(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"})
	before := `
		package main

		import "fmt"
		import "os"

		func main() { fmt.Println(os.Args) }
	`
	after := `
		package main

		import "fmt"
		import (
			"os"
			"strings"
		)

		func main() { fmt.Println(os.Args) }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_ClosesPromotedDeclarationBeforeTheNext(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "os"})
	before := `
		package main

		import "fmt"
		import "github.com/x/y"

		func main() {}
	`
	after := `
		package main

		import (
			"fmt"
			"os"
		)
		import "github.com/x/y"

		func main() {}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_OpensLaterDeclaration(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "os"})
	before := `
		package main

		import "github.com/a/b"

		import (
			"github.com/x/y"
		)

		func main() {}
	`
	after := `
		package main

		import "github.com/a/b"

		import (
			"os"

			"github.com/x/y"
		)

		func main() {}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_OnlyIfReferenced_NoOpWhenNotReferenced(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{
		PackagePath:      "github.com/x/y",
		OnlyIfReferenced: true,
	})
	spec.RewriteRun(t,
		Golang(`
			package main

			func main() {}
		`),
	)
}

func TestAddImport_AliasedFormDoesNotMatchRegular(t *testing.T) {
	// `import yy "github.com/x/y"` is present; AddImport(github.com/x/y, alias=nil)
	// should treat it as MISSING the regular form because the alias differs.
	// (This mirrors the Java AddImport semantics for explicit alias asks.)
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{
		PackagePath: "github.com/x/y",
		Alias:       strPtr("yy"),
	})
	spec.RewriteRun(t,
		Golang(`
			package main

			import yy "github.com/x/y"

			func main() { _ = yy.Hello() }
		`),
	)
}

func TestRemoveImport_DeletesMatching(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings", Force: true})
	before := `
		package main

		import (
			"fmt"
			"strings"
		)

		func main() { fmt.Println(strings.ToUpper("hi")) }
	`
	after := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println(strings.ToUpper("hi")) }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveImport_KeepsStillReferenced(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings"})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"fmt"
				"strings"
			)

			func main() { fmt.Println(strings.ToUpper("hi")) }
		`),
	)
}

func TestRemoveImport_DeletesUnreferenced(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings"})
	before := `
		package main

		import (
			"fmt"
			"strings"
		)

		func main() { fmt.Println("hi") }
	`
	after := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveImport_DeletesUnreferencedAliased(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings"})
	before := `
		package main

		import (
			"fmt"
			s "strings"
		)

		func main() { fmt.Println("hi") }
	`
	after := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveImport_KeepsReferencedAliased(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings"})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"fmt"
				s "strings"
			)

			func main() { fmt.Println(s.ToUpper("hi")) }
		`),
	)
}

func TestRemoveImport_KeepsBlankImport(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "github.com/x/y"})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				_ "github.com/x/y"
				"fmt"
			)

			func main() { fmt.Println("hi") }
		`),
	)
}

func TestRemoveImport_ForceDeletesBlankImport(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "github.com/x/y", Force: true})
	before := `
		package main

		import (
			_ "github.com/x/y"
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	after := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveImport_KeepsDotImport(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "github.com/x/y"})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				. "github.com/x/y"
				"fmt"
			)

			func main() { fmt.Println("hi") }
		`),
	)
}

func TestRemoveImport_NoOpWhenAbsent(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings"})
	spec.RewriteRun(t,
		Golang(`
			package main

			import "fmt"

			func main() { fmt.Println("hi") }
		`),
	)
}

func TestRemoveUnusedImports_DropsUnreferenced(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	before := `
		package main

		import (
			"fmt"
			"strings"
		)

		func main() { fmt.Println("hi") }
	`
	after := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveUnusedImports_DropsUnreferencedAliased(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	before := `
		package main

		import (
			"fmt"
			s "strings"
		)

		func main() { fmt.Println("hi") }
	`
	after := `
		package main

		import (
			"fmt"
		)

		func main() { fmt.Println("hi") }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveUnusedImports_DistinguishesAliasesOfSamePackage(t *testing.T) {
	for _, tc := range []struct{ unused, used, qualifier string }{
		{"f ", "g ", "g"},
		{"", "g ", "g"},
		{"f ", "", "fmt"},
	} {
		t.Run(tc.unused+tc.used, func(t *testing.T) {
			NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t,
				Golang(fmt.Sprintf(`
					package main

					import (
						%s"fmt"
						%s"fmt"
					)

					var print = %s.Sprint
				`, tc.unused, tc.used, tc.qualifier), fmt.Sprintf(`
					package main

					import (
						%s"fmt"
					)

					var print = %s.Sprint
				`, tc.used, tc.qualifier)),
			)
		})
	}
}

func TestRemoveUnusedImports_KeepsAttributedDottedPath(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t,
		Golang(`
			package main

			import n "example.com/nats.go"

			func f() { n.Connect() }
		`),
	)
}

func TestRemoveUnusedImports_KeepsUnresolvedEmbeddedType(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t,
		Golang(`
			package main

			import "github.com/opencontainers/image-spec/specs-go"

			type Manifest struct {
				specs.Versioned
			}
		`),
	)
}

func TestRemoveUnusedImports_IgnoresInferredTypes(t *testing.T) {
	for _, use := range []string{"value := makeStringer(); _ = value", "_ = makeStringer().String()"} {
		t.Run(use, func(t *testing.T) {
			NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t,
				Golang(
					fmt.Sprintf(`
						package main

						import "fmt"

						func f() { %s }
					`, use),
					fmt.Sprintf(`
						package main

						func f() { %s }
					`, use),
				).WithPath("main.go"),
				Golang(`
					package main

					import "fmt"

					type text string
					func (t text) String() string { return string(t) }
					func makeStringer() fmt.Stringer { return text("x") }
				`).WithPath("helper.go"),
			)
		})
	}
}

func TestRemoveUnusedImports_IgnoresLocalQualifier(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t,
		Golang(`
			package main

			import "fmt"

			func f() {
				fmt := struct{ Println func() }{func(){}}
				fmt.Println()
			}
		`, `
			package main

			func f() {
				fmt := struct{ Println func() }{func(){}}
				fmt.Println()
			}
		`),
	)
}

func TestRemoveUnusedImports_KeepsReferencedAliased(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"fmt"
				s "strings"
			)

			func main() { fmt.Println(s.ToUpper("hi")) }
		`),
	)
}

func TestRemoveUnusedImports_PreservesBlankImports(t *testing.T) {
	// Blank imports stay — they exist for init() side-effects.
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				_ "github.com/x/y"
				"fmt"
			)

			func main() { fmt.Println("hi") }
		`),
	)
}

func TestRemoveUnusedImports_NoOpWhenAllUsed(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"fmt"
				"strings"
			)

			func main() { fmt.Println(strings.ToUpper("hi")) }
		`),
	)
}

func TestOrderImports_IdempotentOnAlreadyOrdered(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"fmt"

				"github.com/x/y"
			)

			func main() {
				fmt.Println("hi")
				_ = y.Hello()
			}
		`),
	)
}

func TestOrderImports_ReorderJumbledBlock(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	before := `
		package main

		import (
			"github.com/x/y"
			"fmt"
		)

		func main() {
			fmt.Println("hi")
			_ = y.Hello()
		}
	`
	after := `
		package main

		import (
			"fmt"

			"github.com/x/y"
		)

		func main() {
			fmt.Println("hi")
			_ = y.Hello()
		}
	`
	spec.RewriteRun(t, Golang(before, after))
}

// goimports orders within each group alphabetically and inserts a blank
// line between groups. Run on a 3-import block that needs both: cross-group
// reorder of "github.com/x/y" → tail, and within-stdlib reorder of
// "strings" before "fmt".
func TestOrderImports_AlphabeticalWithinGroupAndBlankLineBetween(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	before := `
		package main

		import (
			"github.com/x/y"
			"strings"
			"fmt"
		)

		func main() {
			fmt.Println(strings.ToUpper("hi"))
			_ = y.Hello()
		}
	`
	after := `
		package main

		import (
			"fmt"
			"strings"

			"github.com/x/y"
		)

		func main() {
			fmt.Println(strings.ToUpper("hi"))
			_ = y.Hello()
		}
	`
	spec.RewriteRun(t, Golang(before, after))
}

// Go allows several import declarations; gofmt sorts each on its own, so
// imports never move between them.
func TestOrderImports_GroupedDeclarationThenSingle(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	before := `
		package mocks

		import (
			"github.com/x/y"
			"fmt"
		)

		import mock "github.com/stretchr/testify/mock"

		var _ = fmt.Sprint(y.Hello, mock.Anything)
	`
	after := `
		package mocks

		import (
			"fmt"

			"github.com/x/y"
		)

		import mock "github.com/stretchr/testify/mock"

		var _ = fmt.Sprint(y.Hello, mock.Anything)
	`
	spec.RewriteRun(t, Golang(before, after))
	spec.RewriteRun(t, Golang(after))
}

func TestOrderImports_SingleThenGroupedDeclaration(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	before := `
		package mocks

		import "fmt"

		import (
			"github.com/x/y"
			"context"
		)

		var _ = fmt.Sprint(y.Hello, context.TODO)
	`
	after := `
		package mocks

		import "fmt"

		import (
			"context"

			"github.com/x/y"
		)

		var _ = fmt.Sprint(y.Hello, context.TODO)
	`
	spec.RewriteRun(t, Golang(before, after))
	spec.RewriteRun(t, Golang(after))
}

func TestOrderImports_TwoGroupedDeclarations(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	before := `
		package main

		import (
			"strings"
			"fmt"
		)

		import (
			"github.com/x/y"
			"context"
		)

		var _ = fmt.Sprint(strings.ToUpper, y.Hello, context.TODO)
	`
	after := `
		package main

		import (
			"fmt"
			"strings"
		)

		import (
			"context"

			"github.com/x/y"
		)

		var _ = fmt.Sprint(strings.ToUpper, y.Hello, context.TODO)
	`
	spec.RewriteRun(t, Golang(before, after))
	spec.RewriteRun(t, Golang(after))
}

func TestOrderImports_DeclarationsSortedButNotAcross(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.OrderImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import "os"

			import "fmt"

			var _ = fmt.Sprint(os.Args)
		`),
	)
}

func TestRemoveUnusedImports_DropsFirstOfGroupedBlock(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	before := `
		package main

		import (
			"io/ioutil"

			"github.com/x/y"
		)

		func main() { y.Hello() }
	`
	after := `
		package main

		import (
			"github.com/x/y"
		)

		func main() { y.Hello() }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveUnusedImports_KeepsGroupSeparatorWhenDroppingMiddle(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	before := `
		package main

		import (
			"fmt"
			"io/ioutil"

			"github.com/x/y"
		)

		func main() { fmt.Println(y.Hello()) }
	`
	after := `
		package main

		import (
			"fmt"

			"github.com/x/y"
		)

		func main() { fmt.Println(y.Hello()) }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_OpensNewLeadingGroup(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "fmt"})
	before := `
		package main

		import (
			"github.com/x/y"
		)

		func main() { y.Hello() }
	`
	after := `
		package main

		import (
			"fmt"

			"github.com/x/y"
		)

		func main() { y.Hello() }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_JoinsExistingLeadingGroup(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "os"})
	before := `
		package main

		import (
			"fmt"

			"github.com/x/y"
		)

		func main() { fmt.Println(y.Hello()) }
	`
	after := `
		package main

		import (
			"fmt"
			"os"

			"github.com/x/y"
		)

		func main() { fmt.Println(y.Hello()) }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_JoinsExistingTrailingGroup(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "example.com/plainpkg"})
	before := `
		package main

		import (
			"os"

			"github.com/x/y"
		)

		func main() { os.Exit(0); y.Hello() }
	`
	after := `
		package main

		import (
			"os"

			"github.com/x/y"
			"example.com/plainpkg"
		)

		func main() { os.Exit(0); y.Hello() }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestAddImport_OpensNewTrailingGroup(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "github.com/x/y"})
	before := `
		package main

		import (
			"fmt"
			"os"
		)

		func main() { fmt.Println(os.Args) }
	`
	after := `
		package main

		import (
			"fmt"
			"os"

			"github.com/x/y"
		)

		func main() { fmt.Println(os.Args) }
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveUnusedImports_KeepsVersionedPathImportUsedByQualifier(t *testing.T) {
	// Attribution cannot resolve these paths, so the lexical qualifier is
	// the only signal keeping the imports.
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"github.com/x/y/v2"
				"gopkg.in/yaml.v3"
			)

			func f(b []byte, out any) error {
				y.Hello()
				return yaml.Unmarshal(b, out)
			}
		`),
	)
}

func TestRemoveUnusedImports_DropsImportSupersededOnSharedQualifier(t *testing.T) {
	// The rewrite binds `rand` twice mid-tree, which is what makes the
	// superseded import contend for the new one's qualifier. Driving the
	// recipe from compilable source is what puts it in that state — a
	// hand-written post-rewrite file is invalid Go and binds `rand`
	// arbitrarily.
	n := template.Expr("n")
	r := template.NewRecipe(
		template.RecipeName("test.RandIntnToIntN"),
		template.WithDisplayName("Use math/rand/v2"),
		template.WithBefore(fmt.Sprintf(`rand.Intn(%s)`, n), template.Imports("math/rand")),
		template.WithAfter(fmt.Sprintf(`rand.IntN(%s)`, n), template.Imports("math/rand/v2"), template.SourceImports("math/rand/v2")),
		template.WithCaptures(n),
	)

	spec := NewRecipeSpec().WithRecipe(r)
	spec.RewriteRun(t,
		Golang(`
			package main

			import "math/rand"

			func pick() int {
				return rand.Intn(10)
			}
		`, `
			package main

			import (
				"math/rand/v2"
			)

			func pick() int {
				return rand.IntN(10)
			}
		`),
	)
}

func TestRemoveUnusedImports_KeepsEveryImportWhenNothingIsAttributed(t *testing.T) {
	// Attribution names none of these paths, so refs is empty, no qualifier
	// is resolved, and the lexical fallback keeps every import.
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"github.com/x/y/v2"
				"gopkg.in/check.v1"
				"gopkg.in/yaml.v3"
			)

			func f(b []byte, out any) error {
				check.Assert(y.Hello())
				return yaml.Unmarshal(b, out)
			}
		`),
	)
}

func TestRemoveUnusedImports_KeepsUnresolvedImportNamedUnlikeItsPath(t *testing.T) {
	// `widget` is bound by no import's inferred name, so it can only come from
	// the third-party import whose inferred name goes unused.
	NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t,
		Golang(`
			package main

			import (
				"strings"

				"github.com/acme/widgets"
			)

			func main() { widget.Do() }
		`, `
			package main

			import (
				"github.com/acme/widgets"
			)

			func main() { widget.Do() }
		`))
}

func TestRemoveUnusedImports_DropsUnreferencedRepoPrefixedPath(t *testing.T) {
	// `go-yaml` binds `yaml`, which nothing here uses.
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	before := `
		package main

		import (
			"github.com/goccy/go-yaml"
			"github.com/x/y"
		)

		func f() {
			y.Hello()
		}
	`
	after := `
		package main

		import (
			"github.com/x/y"
		)

		func f() {
			y.Hello()
		}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestRemoveUnusedImports_KeepsImportUnderRepoPrefixedPath(t *testing.T) {
	// `github.com/pelletier/go-toml/v2` declares `package toml`.
	spec := NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{})
	spec.RewriteRun(t,
		Golang(`
			package main

			import (
				"github.com/pelletier/go-toml/v2"
			)

			func Encode(v map[string]any) ([]byte, error) {
				return toml.Marshal(v)
			}
		`),
	)
}

type wrapThenRemoveUnused struct {
	recipe.Base
}

func (r *wrapThenRemoveUnused) Name() string {
	return "org.openrewrite.golang.test.WrapThenRemoveUnused"
}
func (r *wrapThenRemoveUnused) DisplayName() string { return "Wrap then remove unused" }
func (r *wrapThenRemoveUnused) Description() string {
	return "Wraps errors with context, then removes unused imports."
}
func (r *wrapThenRemoveUnused) RecipeList() []recipe.Recipe {
	return []recipe.Recipe{&testrecipes.WrapErrorWithContext{}, &recipes.RemoveUnusedImports{}}
}

func TestRemoveUnusedImports_KeepsImportAddedByEarlierRecipe(t *testing.T) {
	spec := NewRecipeSpec().WithRecipe(&wrapThenRemoveUnused{})
	before := `
		package main

		import (
			"errors"
		)

		func doWork() error {
			if err := errors.New("boom"); err != nil {
				return err
			}
			return nil
		}
	`
	after := `
		package main

		import (
			"errors"
			"fmt"
		)

		func doWork() error {
			if err := errors.New("boom"); err != nil {
				return fmt.Errorf("doWork: %w", err)
			}
			return nil
		}
	`
	spec.RewriteRun(t, Golang(before, after))
}

func TestImportEditing_RemoveFirstSingle(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "fmt", Force: true}).RewriteRun(t, Golang(`package main

import "fmt"
import "os"
`, `package main

import "os"
`))
}

func TestImportEditing_RemoveFirstGrouped(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "fmt", Force: true}).RewriteRun(t, Golang(`package main

import (
 "fmt"
)
import "os"
`, `package main

import "os"
`))
}

func TestImportEditing_RemoveLaterHead(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "fmt", Force: true}).RewriteRun(t, Golang(`package main

import "os"
import (
 "fmt"
 "strings"
)
`, `package main

import "os"
import (
 "strings"
)
`))
}

func TestImportEditing_RemoveGroupTail(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "fmt", Force: true}).RewriteRun(t, Golang(`package main

import (
 "os"
 "fmt"
)
import "strings"
`, `package main

import (
 "os"
)
import "strings"
`))
}

func TestImportEditing_RemoveLastSingle(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "fmt", Force: true}).RewriteRun(t, Golang(`package main

import "os"
import "fmt"
`, `package main

import "os"
`))
}

func TestImportEditing_RemoveMiddle(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "fmt", Force: true}).RewriteRun(t, Golang(`package main

import (
 "os"
)
import "fmt"
import "strings"
`, `package main

import (
 "os"
)
import "strings"
`))
}

func TestImportEditing_Cgo(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "fmt"}).RewriteRun(t, Golang(`package main

/*
#include <stdlib.h>
*/
import "C"
`, `package main

/*
#include <stdlib.h>
*/
import "C"

import "fmt"
`))
}

func TestImportEditing_OrderComments(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.OrderImports{}).RewriteRun(t, Golang(`package main

import (
 "strings" // strings comment
 "fmt" // fmt comment
)
`, `package main

import (
 "fmt" // fmt comment
 "strings" // strings comment
)
`))
}

func TestImportEditing_AddComments(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"}).RewriteRun(t, Golang(`package main

import (
 "fmt" // fmt comment
)
`, `package main

import (
 "fmt" // fmt comment
 "strings"
)
`))
}

func TestImportEditing_RemoveUnusedDeclarations(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveUnusedImports{}).RewriteRun(t, Golang(`package main

import (
 "fmt"
)
import (
 "os"
 "strings"
)

var _ = strings.TrimSpace
`, `package main

import (
 "strings"
)

var _ = strings.TrimSpace
`))
}

func TestImportEditing_RemoveComments(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.RemoveImport{PackagePath: "strings", Force: true}).RewriteRun(t, Golang(`package main

import (
 "fmt" // fmt comment
 "strings" // strings comment
)
`, `package main

import (
 "fmt" // fmt comment
)
`))
}

func TestImportEditing_AddWithCgoLast(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"}).RewriteRun(t, Golang(`package main

import "fmt"

/* cgo preamble */
import "C"
`, `package main

import (
	"fmt"
	"strings"
)

/* cgo preamble */
import "C"
`))
}

func TestImportEditing_AddWithCgoFirst(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"}).RewriteRun(t, Golang(`package main

/* cgo preamble */
import "C"

import "fmt"
`, `package main

/* cgo preamble */
import "C"

import (
	"fmt"
	"strings"
)
`))
}

func TestImportEditing_OrderLeadingAndTrailingComments(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.OrderImports{}).RewriteRun(t, Golang(`package main

import (
 // strings docs
 "strings" // strings comment
 // fmt docs
 "fmt" // fmt comment
)
`, `package main

import (
 // fmt docs
 "fmt" // fmt comment
 // strings docs
 "strings" // strings comment
)
`))
}

func TestImportEditing_ClosingComment(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"}).RewriteRun(t, Golang(`package main

import (
 "fmt" // fmt comment
 // closing comment
)
`, `package main

import (
 "fmt" // fmt comment
 "strings"
 // closing comment
)
`))
}

func TestImportEditing_PromoteComment(t *testing.T) {
	NewRecipeSpec().WithRecipe(&recipes.AddImport{PackagePath: "strings"}).RewriteRun(t, Golang(`package main

import "fmt" // fmt comment
`, `package main

import (
	"fmt" // fmt comment
	"strings"
)
`))
}
