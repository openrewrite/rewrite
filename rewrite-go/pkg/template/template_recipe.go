/*
 * Copyright 2025 the original author or authors.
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

package template

import (
	goparser "go/parser"
	gotoken "go/token"
	"io/fs"
	"strings"
	"time"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/recipe"
	recipegolang "github.com/openrewrite/rewrite/rewrite-go/pkg/recipe/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/visitor"
)

type RecipeOption func(*templateRecipeConfig)

type BeforeOption func(*beforeSpec)

type beforeSpec struct {
	code          string
	imports       []string
	sourceImports []SourceImportSpec
	exportData    []fs.FS
	kind          *ScaffoldKind // nil = auto-detect
}

// SourceImportSpec describes an import that should be added to the source file
// when an after template is applied.
type SourceImportSpec struct {
	Path  string
	Alias *string
}

type templateRecipeConfig struct {
	name            string
	displayName     string
	description     string
	tags            []string
	befores         []beforeSpec
	afterCode       string
	afterImports    []string
	sourceImports   []SourceImportSpec
	afterExportData []fs.FS
	afterKind       *ScaffoldKind
	captures        []*Capture
	kind            *ScaffoldKind // global override
}

func RecipeName(name string) RecipeOption {
	return func(c *templateRecipeConfig) { c.name = name }
}

func WithDisplayName(name string) RecipeOption {
	return func(c *templateRecipeConfig) { c.displayName = name }
}

func WithDescription(desc string) RecipeOption {
	return func(c *templateRecipeConfig) { c.description = desc }
}

func WithTags(tags ...string) RecipeOption {
	return func(c *templateRecipeConfig) { c.tags = tags }
}

// WithBefore adds a before-pattern. Can be called multiple times for
// Refaster anyOf-style matching (first match wins).
func WithBefore(code string, opts ...BeforeOption) RecipeOption {
	return func(c *templateRecipeConfig) {
		spec := beforeSpec{code: code}
		for _, opt := range opts {
			opt(&spec)
		}
		c.befores = append(c.befores, spec)
	}
}

func WithAfter(code string, opts ...BeforeOption) RecipeOption {
	return func(c *templateRecipeConfig) {
		c.afterCode = code
		spec := beforeSpec{code: code}
		for _, opt := range opts {
			opt(&spec)
		}
		c.afterImports = spec.imports
		c.sourceImports = spec.sourceImports
		c.afterExportData = spec.exportData
		c.afterKind = spec.kind
	}
}

// WithCaptures declares the capture placeholders used in templates.
func WithCaptures(caps ...*Capture) RecipeOption {
	return func(c *templateRecipeConfig) { c.captures = caps }
}

// AsExpression forces all templates to be parsed as expressions.
func AsExpression() RecipeOption {
	return func(c *templateRecipeConfig) {
		k := ScaffoldExpression
		c.kind = &k
	}
}

// AsStatement forces all templates to be parsed as statements.
func AsStatement() RecipeOption {
	return func(c *templateRecipeConfig) {
		k := ScaffoldStatement
		c.kind = &k
	}
}

// Imports adds imports to the synthetic source used to parse a before or
// after template. It does not edit imports in the source file being rewritten.
func Imports(pkgs ...string) BeforeOption {
	return func(s *beforeSpec) { s.imports = append(s.imports, pkgs...) }
}

// ExportData attributes a template against compiler export data the recipe
// module carries. On WithAfter it decides the types the emitted code carries,
// which is what tells a superseded import from a live one; on WithBefore it
// bears only on the shape a generic instantiation takes.
// See doc/recipe-authoring.md: Shipped export data.
func ExportData(sets ...fs.FS) BeforeOption {
	return func(s *beforeSpec) { s.exportData = append(s.exportData, sets...) }
}

// SourceImports declares regular imports to add to the source file when an
// after template is applied. It is only meaningful on WithAfter, and cannot
// swap a package under a qualifier the file still uses for another path — see
// doc/recipe-authoring.md: Shipped export data.
func SourceImports(pkgs ...string) BeforeOption {
	return func(s *beforeSpec) {
		for _, pkg := range pkgs {
			s.sourceImports = append(s.sourceImports, SourceImportSpec{Path: pkg})
		}
	}
}

// SourceImport declares an import with optional alias to add to the source file
// when an after template is applied. Pass "_" for blank imports or "." for dot
// imports.
func SourceImport(path string, alias *string) BeforeOption {
	return func(s *beforeSpec) {
		s.sourceImports = append(s.sourceImports, SourceImportSpec{Path: path, Alias: alias})
	}
}

// Example:
//
//	s := template.Expr("s")
//	r := template.NewRecipe(
//	    template.RecipeName("org.openrewrite.golang.RemoveRedundantSprintf"),
//	    template.WithDisplayName("Remove redundant fmt.Sprintf"),
//	    template.WithBefore(fmt.Sprintf(`fmt.Sprintf("%%s", %s)`, s), template.Imports("fmt")),
//	    template.WithAfter(fmt.Sprintf(`%s`, s)),
//	    template.WithCaptures(s),
//	)
func NewRecipe(opts ...RecipeOption) recipe.Recipe {
	cfg := &templateRecipeConfig{}
	for _, opt := range opts {
		opt(cfg)
	}
	return buildRecipe(cfg)
}

func buildRecipe(cfg *templateRecipeConfig) recipe.Recipe {
	v := buildVisitor(cfg)

	return &builtTemplateRecipe{
		name:        cfg.name,
		displayName: cfg.displayName,
		description: cfg.description,
		tags:        cfg.tags,
		editor:      v,
	}
}

func buildVisitor(cfg *templateRecipeConfig) *templateRecipeVisitor {
	caps := cfg.captures

	var befores []*GoPattern
	for _, bs := range cfg.befores {
		kind := resolveKind(bs.kind, cfg.kind, bs.code)
		befores = append(befores, buildPattern(bs.code, caps, bs.imports, kind, bs.exportData))
	}

	afterKind := resolveKind(cfg.afterKind, cfg.kind, cfg.afterCode)
	after := buildTemplate(cfg.afterCode, caps, cfg.afterImports, afterKind, cfg.afterExportData)
	after.sourceImports = cfg.sourceImports

	return newTemplateRecipeVisitor(befores, after, cfg.sourceImports)
}

func resolveKind(specific *ScaffoldKind, global *ScaffoldKind, code string) ScaffoldKind {
	if specific != nil {
		return *specific
	}
	if global != nil {
		return *global
	}
	return detectScaffoldKind(code)
}

func buildPattern(code string, caps []*Capture, imports []string, kind ScaffoldKind, exportData []fs.FS) *GoPattern {
	switch kind {
	case ScaffoldStatement:
		return StatementPattern(code).Captures(caps...).Imports(imports...).ExportData(exportData...).Build()
	case ScaffoldTopLevel:
		return TopLevel(code).Captures(caps...).Imports(imports...).ExportData(exportData...).Build()
	default:
		return Expression(code).Captures(caps...).Imports(imports...).ExportData(exportData...).Build()
	}
}

func buildTemplate(code string, caps []*Capture, imports []string, kind ScaffoldKind, exportData []fs.FS) *GoTemplate {
	switch kind {
	case ScaffoldStatement:
		return StatementTemplate(code).Captures(caps...).Imports(imports...).ExportData(exportData...).Build()
	case ScaffoldTopLevel:
		return TopLevelTemplate(code).Captures(caps...).Imports(imports...).ExportData(exportData...).Build()
	default:
		return ExpressionTemplate(code).Captures(caps...).Imports(imports...).ExportData(exportData...).Build()
	}
}

// detectScaffoldKind infers whether code is an expression, statement, or
// top-level declaration based on leading keywords. Code no keyword names is an
// expression unless only a statement scaffold parses it, as for an assignment,
// a send, an increment or a bare return.
func detectScaffoldKind(code string) ScaffoldKind {
	trimmed := strings.TrimSpace(code)
	stmtKeywords := []string{"if ", "for ", "switch ", "select ", "go ", "defer ", "return "}
	for _, kw := range stmtKeywords {
		if strings.HasPrefix(trimmed, kw) {
			return ScaffoldStatement
		}
	}
	topKeywords := []string{"func ", "type ", "var ", "const "}
	for _, kw := range topKeywords {
		if strings.HasPrefix(trimmed, kw) {
			return ScaffoldTopLevel
		}
	}
	if !parsesAs(code, ScaffoldExpression) && parsesAs(code, ScaffoldStatement) {
		return ScaffoldStatement
	}
	return ScaffoldExpression
}

// parsesAs reports whether the scaffold of the given kind is syntactically Go.
func parsesAs(code string, kind ScaffoldKind) bool {
	source, _ := buildScaffold(code, nil, nil, nil, kind)
	_, err := goparser.ParseFile(gotoken.NewFileSet(), "__template__.go", source, goparser.SkipObjectResolution)
	return err == nil
}

// templateRecipeVisitor tries each before pattern in order; first match wins.
type templateRecipeVisitor struct {
	visitor.GoVisitor
	befores       []*GoPattern
	after         *GoTemplate
	sourceImports []SourceImportSpec
}

func newTemplateRecipeVisitor(befores []*GoPattern, after *GoTemplate, sourceImports []SourceImportSpec) *templateRecipeVisitor {
	v := &templateRecipeVisitor{befores: befores, after: after, sourceImports: sourceImports}
	v.Self = v
	return v
}

func (v *templateRecipeVisitor) Visit(t java.Tree, p any) java.Tree {
	result := v.GoVisitor.Visit(t, p)
	if result == nil {
		return nil
	}

	j, ok := result.(java.J)
	if !ok {
		return result
	}

	for _, before := range v.befores {
		match := before.Match(j, nil)
		if match == nil {
			continue
		}
		// See RewriteVisitor.Visit on why the cursor names t rather than j.
		replaced := v.after.applyInFile(visitor.NewCursor(v.Cursor(), t), match, before.imports...)
		if replaced != nil {
			if len(v.sourceImports) > 0 {
				for _, imp := range v.sourceImports {
					recipegolang.MaybeAddImport(v, imp.Path, imp.Alias, false)
				}
				v.DoAfterVisit(recipe.Service[*recipegolang.ImportService](nil).RemoveUnusedImportsVisitor())
			}
			// An import only the replaced code used is left unused, which
			// Go does not compile.
			for _, path := range importsReferencedBy(compilationUnitOf(v.Cursor()), j) {
				recipegolang.MaybeRemoveImport(v, path)
			}
			return replaced
		}
	}
	return result
}

// importsReferencedBy returns the paths of the imports of cu that code refers
// to, through the attribution it carries or the qualifier it names them by.
func importsReferencedBy(cu *golang.CompilationUnit, code java.J) []string {
	if cu == nil || cu.Imports == nil {
		return nil
	}
	fqns, quals := map[string]bool{}, map[string]bool{}
	noteType := func(t java.JavaType) {
		if fq, ok := t.(java.FullyQualified); ok && fq != nil {
			fqns[fq.GetFullyQualifiedName()] = true
		}
	}
	noteQualifier := func(e java.Expression) {
		if ident, ok := e.(*java.Identifier); ok {
			quals[ident.Name] = true
		}
	}
	visitor.Walk(code, func(t java.Tree) bool {
		switch n := t.(type) {
		case *java.Identifier:
			noteType(n.Type)
		case *java.FieldAccess:
			noteQualifier(n.Target)
		case *java.MethodInvocation:
			if n.Select != nil {
				noteQualifier(n.Select.Element)
			}
			if n.MethodType != nil && n.MethodType.DeclaringType != nil {
				noteType(n.MethodType.DeclaringType)
			}
		}
		return true
	})
	var paths []string
	for _, rp := range cu.Imports.Elements {
		imp := rp.Element
		if imp == nil {
			continue
		}
		path, name := imp.Path(), packageNameOf(imp.Path())
		if imp.Alias != nil && imp.Alias.Element != nil {
			name = imp.Alias.Element.Name
		}
		// The cgo pseudo-package carries the preamble above it, which removing
		// the import would take along.
		if name == "_" || name == "." || path == "C" {
			continue
		}
		referenced := quals[name]
		for fqn := range fqns {
			referenced = referenced || fqn == path || strings.HasPrefix(fqn, path+".")
		}
		if referenced {
			paths = append(paths, path)
		}
	}
	return paths
}

type builtTemplateRecipe struct {
	name        string
	displayName string
	description string
	tags        []string
	editor      recipe.TreeVisitor
}

func (r *builtTemplateRecipe) Name() string                                { return r.name }
func (r *builtTemplateRecipe) DisplayName() string                         { return r.displayName }
func (r *builtTemplateRecipe) Description() string                         { return r.description }
func (r *builtTemplateRecipe) Tags() []string                              { return r.tags }
func (r *builtTemplateRecipe) EstimatedEffortPerOccurrence() time.Duration { return 5 * time.Minute }
func (r *builtTemplateRecipe) Editor() recipe.TreeVisitor                  { return r.editor }
func (r *builtTemplateRecipe) RecipeList() []recipe.Recipe                 { return nil }
func (r *builtTemplateRecipe) Options() []recipe.OptionDescriptor          { return nil }
func (r *builtTemplateRecipe) DataTables() []recipe.DataTableDescriptor    { return nil }
func (r *builtTemplateRecipe) Maintainers() []recipe.Maintainer            { return nil }
func (r *builtTemplateRecipe) Contributors() []recipe.Contributor          { return nil }
func (r *builtTemplateRecipe) Examples() []recipe.Example                  { return nil }

// TemplateRecipe is an embeddable base type for struct-based template recipes.
// Embed it and call Init() to wire up the before/after patterns.
//
// Example:
//
//	type MyRecipe struct {
//	    template.TemplateRecipe
//	}
//
//	func NewMyRecipe() *MyRecipe {
//	    s := template.Expr("s")
//	    r := &MyRecipe{}
//	    r.InitTemplate(
//	        template.WithBefore(fmt.Sprintf(`old(%s)`, s)),
//	        template.WithAfter(fmt.Sprintf(`new(%s)`, s)),
//	        template.WithCaptures(s),
//	    )
//	    return r
//	}
type TemplateRecipe struct {
	recipe.Base
	editor recipe.TreeVisitor
}

// InitTemplate configures the template recipe with before/after patterns.
// Must be called before the recipe is used.
func (tr *TemplateRecipe) InitTemplate(opts ...RecipeOption) {
	cfg := &templateRecipeConfig{}
	for _, opt := range opts {
		opt(cfg)
	}
	tr.editor = buildVisitor(cfg)
}

func (tr *TemplateRecipe) Editor() recipe.TreeVisitor {
	return tr.editor
}
