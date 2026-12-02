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

package parser

import (
	"bytes"
	"fmt"
	"go/ast"
	"go/build"
	"go/importer"
	"go/parser"
	"go/token"
	"go/types"
	"math"
	"math/big"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"

	"github.com/google/uuid"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

type GoParser struct {
	// Importer resolves imported packages for type checking.
	// Defaults to importer.Default() which resolves stdlib packages.
	Importer types.Importer

	// BuildContext drives `//go:build` and filename-suffix constraint
	// evaluation in ParsePackage. Defaults to build.Default (the host's
	// GOOS/GOARCH). Recipe authors that need cross-platform analysis can
	// set this explicitly via NewGoParserWithBuildContext.
	BuildContext build.Context

	// ParseOnly produces trees without type attribution, for callers that read
	// only layout off the result. Some expressions map to a different shape
	// without types — `Map[int]` becomes an index expression rather than a
	// generic instantiation — so a caller that compares shapes must tolerate
	// that. Mirrors JavaScriptParser.parseOnly() in rewrite-javascript.
	ParseOnly bool

	// mapper spans every ParsePackage call, so a type the importer resolves once for
	// many packages maps to one instance rather than one per package.
	mapper *typeMapper
}

func NewGoParser() *GoParser {
	return &GoParser{
		Importer:     importer.Default(),
		BuildContext: build.Default,
	}
}

// NewGoParserWithBuildContext returns a parser that filters input files
// against the given build context. Useful for recipes that need to
// analyze code as it would compile under a specific GOOS/GOARCH/cgo
// configuration. To switch contexts, build a new parser — A3 keeps
// BuildContext immutable per parser to avoid cache-key complexity.
func NewGoParserWithBuildContext(buildCtx build.Context) *GoParser {
	return &GoParser{
		Importer:     importer.Default(),
		BuildContext: buildCtx,
	}
}

// FileInput is one file given to ParsePackage.
type FileInput struct {
	Path    string
	Content string
}

// Convenience wrapper around ParsePackage for the common one-file case;
// type attribution that depends on sibling files in the same package
// won't resolve here. Use ParsePackage when sibling files matter.
func (gp *GoParser) Parse(sourcePath string, source string) (*golang.CompilationUnit, error) {
	cus, err := gp.ParsePackage([]FileInput{{Path: sourcePath, Content: source}})
	if err != nil {
		return nil, err
	}
	if len(cus) == 0 {
		return nil, fmt.Errorf("no compilation unit produced")
	}
	return cus[0], nil
}

// PackageParseError names the file whose syntax error stopped a package from
// parsing, so callers reporting per-file can tell the offender from its siblings.
type PackageParseError struct {
	Path string
	Err  error
}

func (e *PackageParseError) Error() string { return fmt.Sprintf("parse %s: %v", e.Path, e.Err) }

func (e *PackageParseError) Unwrap() error { return e.Err }

// ParsePackage parses every file in a single Go package together so
// type-checking sees them as one unit. File A's reference to file B's
// symbol resolves; the resulting CompilationUnits share a single
// types.Info populated by one types.Config.Check call.
//
// All files MUST belong to the same package (same `package` clause).
// Order in the returned slice matches the input order.
func (gp *GoParser) ParsePackage(files []FileInput) ([]*golang.CompilationUnit, error) {
	if len(files) == 0 {
		return nil, nil
	}

	fset := token.NewFileSet()
	asts := make([]*ast.File, 0, len(files))
	for _, f := range files {
		a, err := parser.ParseFile(fset, f.Path, f.Content, parser.ParseComments)
		if err != nil {
			return nil, &PackageParseError{Path: f.Path, Err: err}
		}
		asts = append(asts, a)
	}

	// Every file is mapped to a CompilationUnit, but only the files matching
	// the build context form the set type-checking sees. Two files selected
	// by mutually exclusive constraints (foo_linux.go / foo_windows.go) both
	// declare the package's symbols; feeding both to go/types would report
	// them as redeclared. Files outside the primary context keep their syntax
	// and carry a BuildConstraint marker, but their identifiers stay
	// unattributed.
	primary := make([]bool, len(files))
	primaryAsts := make([]*ast.File, 0, len(files))
	for i, f := range files {
		if MatchBuildContext(gp.BuildContext, filepath.Base(f.Path), f.Content) {
			primary[i] = true
			primaryAsts = append(primaryAsts, asts[i])
		}
	}

	typeInfo := &types.Info{
		Types:      make(map[ast.Expr]types.TypeAndValue),
		Defs:       make(map[*ast.Ident]types.Object),
		Uses:       make(map[*ast.Ident]types.Object),
		Selections: make(map[*ast.SelectorExpr]*types.Selection),
		// Instances records identifiers denoting generic functions/types that are
		// instantiated with explicit type arguments, e.g. the `Map` in `Map[int]`.
		// Used to distinguish generic instantiation from ordinary indexing.
		Instances: make(map[*ast.Ident]types.Instance),
		// the package an import without an alias names
		Implicits: make(map[ast.Node]types.Object),
	}
	// Reasons the package lost part of its type attribution.
	var partial []string
	var checked *types.Package
	if !gp.ParseOnly && len(primaryAsts) > 0 {
		// types.Config reads a nil Importer as resolving nothing. Wrapping one
		// would hand it an interface holding a nil pointer, which reads as set.
		imp := gp.Importer
		var resilient *resilientImporter
		if imp != nil {
			resilient = newResilientImporter(imp)
			imp = resilient
		}
		conf := types.Config{
			Importer: imp,
			// Don't fail on type errors — we want partial type info even when
			// some imports can't be resolved.
			Error: func(error) {},
		}

		// Use the first primary file's package name as the type-checker hint;
		// types.Config.Check validates that all files agree.
		pkgName := "main"
		if primaryAsts[0].Name != nil {
			pkgName = primaryAsts[0].Name.Name
		}
		var recovered any
		checked, recovered = checkTypes(&conf, pkgName, fset, primaryAsts, typeInfo)
		if resilient != nil {
			partial = append(partial, resilient.failures...)
		}
		partial = append(partial, degradedImports(gp.Importer, primaryAsts)...)
		if recovered != nil {
			partial = append(partial, fmt.Sprintf("type check ended early: %v", recovered))
		}
	}

	// Every compilation unit of the package shares one string: they say the
	// same thing, and each holds it for as long as the tree lives.
	reason := strings.Join(partial, "; ")
	// Files outside the primary context are not type-checked at all; the marker
	// tells a recipe an absent type there means "not resolved" rather than
	// "no such type".
	excludedReason := fmt.Sprintf("file excluded from the %s/%s build context; not type-checked",
		gp.BuildContext.GOOS, gp.BuildContext.GOARCH)

	if gp.mapper == nil {
		gp.mapper = newTypeMapper()
	}
	mapper := gp.mapper
	if checked != nil {
		mapper.visible = mapper.interfacesVisibleFrom(checked, gp.inModule)
		defer func() { mapper.visible = nil }()
	}
	cus := make([]*golang.CompilationUnit, 0, len(files))
	for i, f := range files {
		ctx := &parseContext{
			src:      []byte(f.Content),
			fset:     fset,
			file:     fset.File(asts[i].Pos()),
			astFile:  asts[i],
			cursor:   0,
			typeInfo: typeInfo,
			mapper:   mapper,
		}
		cu := ctx.mapFile(asts[i], f.Path)
		if bc := FileBuildConstraints(filepath.Base(f.Path), f.Content); !bc.IsEmpty() {
			cu.Markers = java.AddMarker(cu.Markers, golang.NewBuildConstraint(bc.Constraint, bc.GOOS, bc.GOARCH))
		}
		if !gp.ParseOnly {
			if primary[i] {
				if reason != "" {
					cu.Markers = java.AddMarker(cu.Markers, golang.NewPartialTypeAttribution(reason))
				}
			} else {
				cu.Markers = java.AddMarker(cu.Markers, golang.NewPartialTypeAttribution(excludedReason))
			}
		}
		cus = append(cus, cu)
	}
	return cus, nil
}

// compactCause reduces an importer's error to its first line, less the phrase
// that introduces the directories it searched. Those directories name the
// host's GOROOT, GOPATH and user, and a reason travels in the LST, so two
// machines have to derive the same one from the same sources.
func compactCause(err error) string {
	cause := err.Error()
	if end := strings.IndexByte(cause, '\n'); end >= 0 {
		cause = cause[:end]
	}
	return strings.TrimSuffix(strings.TrimSpace(cause), " in any of:")
}

// degradeReporter is implemented by importers that can name the degraded
// packages an import path reaches.
type degradeReporter interface {
	DegradedReachableFrom(importPath string) []DegradedImport
}

// degradedImports names what the files import for their symbols that lost
// something; a blank import asks for none. Asking per file,
// rather than reading a running total off the importer, keeps one package's
// loss off a sibling that shares the importer and its cache.
func degradedImports(imp types.Importer, asts []*ast.File) []string {
	reporter, ok := imp.(degradeReporter)
	if !ok {
		return nil
	}
	var reasons []string
	seen := make(map[string]bool)
	for _, f := range asts {
		for _, spec := range f.Imports {
			if spec.Name != nil && spec.Name.Name == "_" {
				continue
			}
			importPath, err := strconv.Unquote(spec.Path.Value)
			if err != nil || seen[importPath] {
				continue
			}
			seen[importPath] = true
			for _, d := range reporter.DegradedReachableFrom(importPath) {
				if d.Path == importPath {
					reasons = append(reasons, fmt.Sprintf("import %q: %s", d.Path, d.Reason))
					continue
				}
				reasons = append(reasons, fmt.Sprintf("import %q reaches %q: %s", importPath, d.Path, d.Reason))
			}
		}
	}
	return reasons
}

// resilientImporter keeps one import's failure from costing the whole package.
// A types.Importer that panics — which is how internal/pkgbits reports export
// data it is too old to decode — would end conf.Check wherever it had got to,
// leaving every later declaration unattributed.
type resilientImporter struct {
	delegate types.Importer
	failures []string
	seen     map[string]bool
}

func newResilientImporter(delegate types.Importer) *resilientImporter {
	return &resilientImporter{delegate: delegate, seen: make(map[string]bool)}
}

func (r *resilientImporter) Import(path string) (*types.Package, error) {
	return r.guard(path, func() (*types.Package, error) { return r.delegate.Import(path) })
}

// ImportFrom carries srcDir through to a delegate that reads it — go/types
// passes the importing file's directory, which is what resolves vendored and
// relative imports.
func (r *resilientImporter) ImportFrom(path, srcDir string, mode types.ImportMode) (*types.Package, error) {
	from, ok := r.delegate.(types.ImporterFrom)
	if !ok {
		return r.Import(path)
	}
	return r.guard(path, func() (*types.Package, error) { return from.ImportFrom(path, srcDir, mode) })
}

func (r *resilientImporter) guard(path string, imp func() (*types.Package, error)) (pkg *types.Package, err error) {
	defer func() {
		if rec := recover(); rec != nil {
			pkg, err = nil, fmt.Errorf("%v", rec)
		}
		if err == nil || r.seen[path] {
			return
		}
		r.seen[path] = true
		r.failures = append(r.failures, fmt.Sprintf("could not resolve import %q: %s", path, compactCause(err)))
	}()
	return imp()
}

// inModule reports whether an import path is of the module whose packages the parser's importer reads from source.
func (gp *GoParser) inModule(path string) bool {
	pi, ok := gp.Importer.(*ProjectImporter)
	return ok && pi.modulePath != "" && (path == pi.modulePath || strings.HasPrefix(path, pi.modulePath+"/"))
}

// checkTypes populates typeInfo as far as the type checker gets, returning the
// package it checked and what ended the check early, or nil if it ran to
// completion. Some malformed-but-parseable inputs — a type cycle routed through
// an alias, for one — make go/types panic rather than report an error, and the
// LST does not depend on type information being complete.
func checkTypes(conf *types.Config, pkgName string, fset *token.FileSet, asts []*ast.File, typeInfo *types.Info) (pkg *types.Package, recovered any) {
	// What conf.Check does, with the package made first so that a panic leaves it to the caller.
	pkg = types.NewPackage(pkgName, "")
	defer func() { recovered = recover() }()
	_ = types.NewChecker(conf, fset, pkg, typeInfo).Files(asts)
	return pkg, nil
}

// PackageNameOf returns the package clause name of a Go source file, or ""
// if it can't be parsed. A single directory can hold two packages — `foo`
// (production code plus in-package `_test.go` files) and `foo_test` (the
// black-box external test package) — which must be type-checked separately.
// Callers use this to group files by their actual package, not just by dir.
func PackageNameOf(path, content string) string {
	f, err := parser.ParseFile(token.NewFileSet(), path, content, parser.PackageClauseOnly)
	if err != nil || f.Name == nil {
		return ""
	}
	return f.Name.Name
}

type parseContext struct {
	src      []byte
	fset     *token.FileSet
	file     *token.File
	astFile  *ast.File
	cursor   int // current byte offset into src, tracks consumed positions
	typeInfo *types.Info
	mapper   *typeMapper
	// enclosingMethod owns the locals and parameters being mapped. It is
	// an interface so that an absent one is a nil interface rather than a
	// nil pointer boxed in one, which would read as present.
	enclosingMethod java.JavaType
}

// enterMethod scopes enclosingMethod to m until the returned func runs.
func (ctx *parseContext) enterMethod(m *java.JavaTypeMethod) func() {
	previous := ctx.enclosingMethod
	if m == nil {
		ctx.enclosingMethod = nil
	} else {
		ctx.enclosingMethod = m
	}
	return func() { ctx.enclosingMethod = previous }
}

// prefix extracts the whitespace and comments between the current cursor
// position and the given token position.
func (ctx *parseContext) prefix(pos token.Pos) java.Space {
	if !pos.IsValid() {
		return java.EmptySpace
	}
	targetOffset := ctx.file.Offset(pos)
	if targetOffset <= ctx.cursor || targetOffset > len(ctx.src) {
		return java.EmptySpace
	}
	raw := string(ctx.src[ctx.cursor:targetOffset])
	ctx.cursor = targetOffset
	return java.ParseSpace(raw)
}

// skip advances the cursor past n bytes (for consuming keywords, operators, etc.)
func (ctx *parseContext) skip(n int) {
	ctx.cursor += n
}

// skipTo advances the cursor to the given position.
func (ctx *parseContext) skipTo(pos token.Pos) {
	if pos.IsValid() {
		off := ctx.file.Offset(pos)
		if off <= len(ctx.src) {
			ctx.cursor = off
		}
	}
}

// prefixAndSkip extracts the prefix before pos and advances past length bytes.
func (ctx *parseContext) prefixAndSkip(pos token.Pos, length int) java.Space {
	space := ctx.prefix(pos)
	ctx.skip(length)
	return space
}

// mapFile maps an ast.File to a CompilationUnit.
const utf8BOM = "\ufeff"

func (ctx *parseContext) mapFile(file *ast.File, sourcePath string) *golang.CompilationUnit {
	bomMarked := strings.HasPrefix(string(ctx.src), utf8BOM)
	if bomMarked {
		ctx.skip(len(utf8BOM))
	}

	// "package" keyword
	prefix := ctx.prefixAndSkip(file.Package, len("package"))

	// Package name identifier
	pkgName := ctx.mapIdent(file.Name)
	paddedPkgName := java.RightPadded[*java.Identifier]{Element: pkgName}
	var imports *java.Container[*java.Import]
	imports = ctx.mapImports(file)

	// Top-level declarations (functions, types, vars, consts - excluding imports)
	var stmts []java.RightPadded[java.Statement]
	for i, decl := range file.Decls {
		if gd, ok := decl.(*ast.GenDecl); ok && gd.Tok == token.IMPORT {
			continue
		}
		stmt := ctx.mapDecl(decl)
		if stmt == nil {
			continue
		}
		rp := java.RightPadded[java.Statement]{Element: stmt}
		boundary := len(ctx.src)
		if i+1 < len(file.Decls) {
			boundary = ctx.file.Offset(file.Decls[i+1].Pos())
		}
		takeSemicolon(ctx, &rp, boundary)
		stmts = append(stmts, rp)
	}
	eof := java.EmptySpace
	if ctx.cursor < len(ctx.src) {
		eof = java.ParseSpace(string(ctx.src[ctx.cursor:]))
	}

	return &golang.CompilationUnit{
		ID:               uuid.New(),
		Prefix:           prefix,
		SourcePath:       sourcePath,
		CharsetBomMarked: bomMarked,
		PackageDecl:      &paddedPkgName,
		Imports:          imports,
		Statements:       stmts,
		EOF:              eof,
	}
}

// mapImports maps all import declarations in the file into a single Container.
// Go allows multiple import blocks; subsequent blocks are tracked via ImportBlock markers.
func (ctx *parseContext) mapImports(file *ast.File) *java.Container[*java.Import] {
	// Collect all import GenDecls in order.
	var importDecls []*ast.GenDecl
	for _, decl := range file.Decls {
		if gd, ok := decl.(*ast.GenDecl); ok && gd.Tok == token.IMPORT {
			importDecls = append(importDecls, gd)
		}
	}
	if len(importDecls) == 0 {
		return nil
	}

	var elements []java.RightPadded[*java.Import]
	var containerMarkers java.Markers
	prevGrouped := false

	// First import block: captured into Container.Before and Container.Markers
	first := importDecls[0]
	before := ctx.prefixAndSkip(first.Pos(), len("import"))

	if first.Lparen.IsValid() {
		prevGrouped = true
		openParenPrefix := ctx.prefix(first.Lparen)
		ctx.skip(1) // skip "("
		containerMarkers = java.MakeMarkers(uuid.New(), []java.Marker{
			golang.GroupedImport{Ident: uuid.New(), Before: openParenPrefix},
		})
	}

	for i, spec := range first.Specs {
		is := spec.(*ast.ImportSpec)
		rp := java.RightPadded[*java.Import]{Element: ctx.mapImportSpec(is)}
		takeSemicolon(ctx, &rp, importSpecBoundary(ctx, first, i))
		takeImportComment(ctx, &rp, is)
		elements = append(elements, rp)
	}

	if first.Lparen.IsValid() {
		elements = closeImportGroup(elements, ctx.prefix(first.Rparen))
		ctx.skip(1) // skip ")"
	}

	// Subsequent import blocks: attach ImportBlock marker to first import of each
	for _, importDecl := range importDecls[1:] {
		blockBefore := ctx.prefixAndSkip(importDecl.Pos(), len("import"))
		grouped := importDecl.Lparen.IsValid()
		var groupedBefore java.Space
		if grouped {
			groupedBefore = ctx.prefix(importDecl.Lparen)
			ctx.skip(1) // skip "("
		}

		importBlockMarker := golang.ImportBlock{
			Ident:         uuid.New(),
			ClosePrevious: prevGrouped,
			Before:        blockBefore,
			Grouped:       grouped,
			GroupedBefore: groupedBefore,
		}
		ctx.mapImportBlockSpecs(importDecl, &elements, importBlockMarker)

		if grouped {
			closeParen := ctx.prefix(importDecl.Rparen)
			ctx.skip(1) // skip ")"
			if len(importDecl.Specs) == 0 {
				imp := &java.Import{ID: uuid.New(), Qualid: importQualid(java.EmptySpace, "", nil)}
				imp.Markers = java.MakeMarkers(uuid.New(), []java.Marker{importBlockMarker})
				elements = append(elements, java.RightPadded[*java.Import]{Element: imp, After: closeParen})
			} else {
				elements = closeImportGroup(elements, closeParen)
			}
		}
		prevGrouped = grouped
	}

	container := java.Container[*java.Import]{Before: before, Elements: elements, Markers: containerMarkers}
	return &container
}

// mapImportBlockSpecs maps the specs of a subsequent import block, attaching
// the ImportBlock marker to the first spec's Import node.
func (ctx *parseContext) mapImportBlockSpecs(decl *ast.GenDecl, elements *[]java.RightPadded[*java.Import], marker golang.ImportBlock) {
	for j, spec := range decl.Specs {
		is := spec.(*ast.ImportSpec)
		imp := ctx.mapImportSpec(is)
		if j == 0 {
			imp.Markers = java.MakeMarkers(uuid.New(), []java.Marker{marker})
		}
		rp := java.RightPadded[*java.Import]{Element: imp}
		takeSemicolon(ctx, &rp, importSpecBoundary(ctx, decl, j))
		takeImportComment(ctx, &rp, is)
		*elements = append(*elements, rp)
	}
}

// importSpecBoundary is where spec i of an import declaration ends: the
// next spec, or the `)` of a grouped block. An ungrouped `import "x";`
// has neither, and relies on takeSemicolon's line cap.
func importSpecBoundary(ctx *parseContext, decl *ast.GenDecl, i int) int {
	if i+1 < len(decl.Specs) {
		return ctx.file.Offset(decl.Specs[i+1].Pos())
	}
	if decl.Rparen.IsValid() {
		return ctx.file.Offset(decl.Rparen)
	}
	return 0
}

// closeImportGroup parks the space before a grouped import's `)`, the
// way closeSpecGroup does for a declaration group.
func closeImportGroup(elements []java.RightPadded[*java.Import], closeParen java.Space) []java.RightPadded[*java.Import] {
	if n := len(elements); n > 0 && java.FindMarker[golang.Semicolon](elements[n-1].Markers) == nil {
		elements[n-1].After = appendImportSpace(elements[n-1].After, closeParen)
		return elements
	}
	if len(elements) == 0 && len(closeParen.Comments()) == 0 && closeParen.Whitespace() == "" {
		return elements
	}
	return append(elements, java.RightPadded[*java.Import]{
		Element: &java.Import{ID: uuid.New(), Qualid: importQualid(java.EmptySpace, "", nil)},
		After:   closeParen,
	})
}

func appendImportSpace(before, after java.Space) java.Space {
	comments := append([]java.Comment(nil), before.Comments()...)
	if len(comments) == 0 {
		return after
	}
	comments[len(comments)-1].Suffix += after.Whitespace()
	comments = append(comments, after.Comments()...)
	return java.MakeSpace(comments, before.Whitespace())
}

func takeImportComment(ctx *parseContext, rp *java.RightPadded[*java.Import], spec *ast.ImportSpec) {
	if spec.Comment == nil || java.FindMarker[golang.Semicolon](rp.Markers) != nil {
		return
	}
	end := ctx.file.Offset(spec.Comment.End())
	last := spec.Comment.List[len(spec.Comment.List)-1]
	if strings.HasPrefix(last.Text, "/*") {
		start := ctx.file.Offset(last.Pos())
		if close := bytes.Index(ctx.src[start:], []byte("*/")); close >= 0 {
			end = start + close + 2
		}
	}
	if end > ctx.cursor {
		rp.After = java.ParseSpace(string(ctx.src[ctx.cursor:end]))
		ctx.cursor = end
	}
}

// mapImportSpec maps a single import spec.
func (ctx *parseContext) mapImportSpec(spec *ast.ImportSpec) *java.Import {
	prefix := ctx.prefix(spec.Pos())

	var alias *java.LeftPadded[*java.Identifier]
	if spec.Name != nil {
		ident := ctx.mapIdent(spec.Name)
		lp := java.LeftPadded[*java.Identifier]{Element: ident}
		alias = &lp
	}

	pathPrefix := ctx.prefix(spec.Path.Pos())
	// as mapStructTag does, since a raw string's carriage returns are absent from Path.Value
	src := ctx.literalSource(spec.Path.Pos())
	ctx.skip(len(src))

	// The imported package, as the alias and every qualifier naming it carry.
	var pkg java.JavaType
	if obj := ctx.typeInfo.Implicits[spec]; obj != nil {
		pkg = ctx.mapper.mapObject(obj)
	} else if spec.Name != nil {
		if obj := ctx.typeInfo.Defs[spec.Name]; obj != nil {
			pkg = ctx.mapper.mapObject(obj)
		}
	}

	// an interpreted string is held without its quotes, a raw one as written
	if len(src) >= 2 && src[0] == '"' {
		src = src[1 : len(src)-1]
	}
	return &java.Import{ID: uuid.New(), Prefix: prefix, Qualid: importQualid(pathPrefix, src, pkg), Alias: alias}
}

// importQualid builds the field access J.Import holds its path as. An import
// that only carries the space of an empty group has an empty name.
func importQualid(prefix java.Space, name string, pkg java.JavaType) *java.FieldAccess {
	return &java.FieldAccess{
		ID:     uuid.New(),
		Prefix: prefix,
		Target: &java.Empty{ID: uuid.New()},
		Name:   java.LeftPadded[*java.Identifier]{Element: &java.Identifier{ID: uuid.New(), Name: name, Type: pkg}},
		Type:   pkg,
	}
}

// mapDecl maps a top-level declaration.
func (ctx *parseContext) mapDecl(decl ast.Decl) java.Statement {
	switch d := decl.(type) {
	case *ast.FuncDecl:
		return ctx.mapFuncDecl(d)
	case *ast.GenDecl:
		return ctx.mapGenDecl(d)
	default:
		return nil
	}
}

// mapGenDecl maps a general declaration (var, const, type).
func (ctx *parseContext) mapGenDecl(decl *ast.GenDecl) java.Statement {
	switch decl.Tok {
	case token.VAR, token.CONST:
		return ctx.mapVarConstDecl(decl)
	case token.TYPE:
		return ctx.mapTypeDecl(decl)
	default:
		return nil
	}
}

// mapVarConstDecl maps `var x int`, `var x = 5`, `const x = 5`, etc.
func (ctx *parseContext) mapVarConstDecl(decl *ast.GenDecl) java.Statement {
	prefix := ctx.prefix(decl.Pos())
	leadingAnns, prefix := extractDirectives(prefix)
	keyword := decl.Tok.String()
	ctx.skip(len(keyword))

	if len(decl.Specs) == 1 && !decl.Lparen.IsValid() {
		// Single declaration: var x int = 5
		spec := decl.Specs[0].(*ast.ValueSpec)
		vd := ctx.mapValueSpec(spec, prefix, keyword)
		vd.LeadingAnnotations = leadingAnns
		return vd
	}

	// Grouped declaration: var ( ... ) or const ( ... )
	lparenPrefix := ctx.prefix(decl.Lparen)
	ctx.skip(1) // "("

	var elements []java.RightPadded[java.Statement]
	for i, s := range decl.Specs {
		spec := s.(*ast.ValueSpec)
		innerPrefix := ctx.prefix(spec.Pos())
		vd := ctx.mapValueSpec(spec, innerPrefix, keyword)
		vd.Markers = java.AddMarker(vd.Markers, golang.GroupedSpec{Ident: uuid.New()})
		elements = append(elements, ctx.terminateSpec(vd, decl, i))
	}

	rparenPrefix := ctx.prefix(decl.Rparen)
	ctx.skip(1) // ")"

	elements = closeSpecGroup(elements, rparenPrefix)

	kind := golang.DeclVar
	if keyword == "const" {
		kind = golang.DeclConst
	}

	specs := &java.Container[java.Statement]{Before: lparenPrefix, Elements: elements}
	return &golang.DeclarationBlock{
		ID:                 uuid.New(),
		Prefix:             prefix,
		Markers:            java.EmptyMarkers,
		LeadingAnnotations: leadingAnns,
		Kind:               kind,
		Specs:              specs,
	}
}

// mapValueSpec maps a single var/const spec.
func (ctx *parseContext) mapValueSpec(spec *ast.ValueSpec, prefix java.Space, keyword string) *java.VariableDeclarations {
	// Source order: keyword name[, name]... [type] [= value]
	// Map names first (they appear first in source after keyword)
	// Handle commas between multiple names
	var nameIdents []*java.Identifier
	var nameAfters []java.Space
	for i, name := range spec.Names {
		nameIdents = append(nameIdents, ctx.mapIdent(name))
		if i < len(spec.Names)-1 {
			// Capture space before comma and skip comma
			commaOff := ctx.findNext(',')
			var after java.Space
			if commaOff >= 0 {
				after = ctx.prefix(ctx.file.Pos(commaOff))
				ctx.skip(1) // ","
			}
			nameAfters = append(nameAfters, after)
		} else {
			nameAfters = append(nameAfters, java.EmptySpace)
		}
	}

	// Then type (appears after name in source)
	var typeExpr java.Expression
	if spec.Type != nil {
		typeExpr = ctx.mapTypeExpr(spec.Type)
	}

	// Then initializers (after type and `=` in source)
	// In Go, multi-value declarations use a single `=` followed by comma-separated values:
	//   var a, b = val1, val2
	var variables []java.RightPadded[*java.VariableDeclarator]
	for i, nameIdent := range nameIdents {
		var init *java.LeftPadded[java.Expression]
		if i < len(spec.Values) {
			var sepPrefix java.Space
			if i == 0 {
				eqOff := ctx.findNext('=')
				if eqOff >= 0 {
					sepPrefix = ctx.prefix(ctx.file.Pos(eqOff))
					ctx.skip(1) // "="
				}
			} else {
				commaOff := ctx.findNext(',')
				if commaOff >= 0 {
					sepPrefix = ctx.prefix(ctx.file.Pos(commaOff))
					ctx.skip(1) // ","
				}
			}
			val := ctx.mapExpr(spec.Values[i])
			lp := java.LeftPadded[java.Expression]{Before: sepPrefix, Element: val}
			init = &lp
		}

		vd := &java.VariableDeclarator{
			ID:          uuid.New(),
			Name:        nameIdent,
			Initializer: init,
		}
		variables = append(variables, java.RightPadded[*java.VariableDeclarator]{Element: vd, After: nameAfters[i]})
	}

	var markerEntries []java.Marker
	if keyword == "var" {
		markerEntries = append(markerEntries, golang.VarKeyword{Ident: uuid.New()})
	} else if keyword == "const" {
		markerEntries = append(markerEntries, golang.ConstDecl{Ident: uuid.New()})
	}
	var markers java.Markers
	if len(markerEntries) > 0 {
		markers = java.MakeMarkers(uuid.New(), markerEntries)
	}

	return &java.VariableDeclarations{
		ID:        uuid.New(),
		Prefix:    prefix,
		Markers:   markers,
		TypeExpr:  typeExpr,
		Variables: variables,
	}
}

// mapTypeDecl maps a `type Name ...` declaration.
func (ctx *parseContext) mapTypeDecl(decl *ast.GenDecl) java.Statement {
	prefix := ctx.prefixAndSkip(decl.Pos(), len("type"))
	leadingAnns, prefix := extractDirectives(prefix)

	if len(decl.Specs) == 1 && !decl.Lparen.IsValid() {
		spec := decl.Specs[0].(*ast.TypeSpec)
		td := ctx.mapTypeSpec(spec, prefix)
		td.LeadingAnnotations = leadingAnns
		return td
	}

	// Grouped type declaration: type ( ... )
	lparenPrefix := ctx.prefix(decl.Lparen)
	ctx.skip(1) // "("

	var elements []java.RightPadded[java.Statement]
	for i, s := range decl.Specs {
		spec := s.(*ast.TypeSpec)
		innerPrefix := ctx.prefix(spec.Pos())
		td := ctx.mapTypeSpec(spec, innerPrefix)
		td.Markers = java.AddMarker(td.Markers, golang.GroupedSpec{Ident: uuid.New()})
		elements = append(elements, ctx.terminateSpec(td, decl, i))
	}

	rparenPrefix := ctx.prefix(decl.Rparen)
	ctx.skip(1) // ")"

	elements = closeSpecGroup(elements, rparenPrefix)

	specs := &java.Container[java.Statement]{Before: lparenPrefix, Elements: elements}
	return &golang.TypeDecl{
		ID:                 uuid.New(),
		Prefix:             prefix,
		LeadingAnnotations: leadingAnns,
		Specs:              specs,
	}
}

// mapTypeSpec maps a single type spec: `type Name Type` or `type Name = Type`.
func (ctx *parseContext) mapTypeSpec(spec *ast.TypeSpec, prefix java.Space) *golang.TypeDecl {
	name := ctx.mapIdent(spec.Name)
	typeParams := ctx.mapTypeParams(spec.TypeParams)

	var assign *java.LeftPadded[java.Space]
	if spec.Assign.IsValid() {
		eqPrefix := ctx.prefix(spec.Assign)
		ctx.skip(1) // "="
		lp := java.LeftPadded[java.Space]{Before: eqPrefix}
		assign = &lp
	}

	def := ctx.mapTypeExpr(spec.Type)

	return &golang.TypeDecl{
		ID:             uuid.New(),
		Prefix:         prefix,
		Name:           name,
		TypeParameters: typeParams,
		Assign:         assign,
		Definition:     def,
	}
}

// mapFuncDecl maps a function declaration. Free functions map to a bare
// java.MethodDeclaration (mirroring J.MethodDeclaration); methods carrying a
// receiver (`func (s *Service) Run()`) wrap that declaration in a
// golang.MethodDeclaration, since J.MethodDeclaration has no receiver slot.
func (ctx *parseContext) mapFuncDecl(decl *ast.FuncDecl) java.Statement {
	prefix := ctx.prefixAndSkip(decl.Pos(), len("func"))
	leadingAnns, prefix := extractDirectives(prefix)

	var methodType *java.JavaTypeMethod
	if obj, ok := ctx.typeInfo.Defs[decl.Name]; ok && obj != nil {
		if fn, ok := obj.(*types.Func); ok {
			methodType = ctx.mapper.mapMethodObject(fn)
		}
	}
	defer ctx.enterMethod(methodType)()

	var receiver *java.Container[java.Statement]
	if decl.Recv != nil && len(decl.Recv.List) > 0 {
		recv := ctx.mapFieldListAsParams(decl.Recv)
		receiver = &recv
	}

	name := ctx.mapIdent(decl.Name)
	typeParams := ctx.mapTypeParams(decl.Type.TypeParams)
	params := ctx.mapFieldListAsParams(decl.Type.Params)
	returnType := ctx.mapReturnType(decl.Type.Results)

	var body *java.Block
	if decl.Body != nil {
		body = ctx.mapBlockStmt(decl.Body)
	}

	md := &java.MethodDeclaration{
		ID:                 uuid.New(),
		Prefix:             prefix,
		LeadingAnnotations: leadingAnns,
		Name:               name,
		TypeParameters:     typeParams,
		Parameters:         params,
		ReturnType:         returnType,
		Body:               body,
	}

	md.MethodType = methodType

	if receiver != nil {
		// The prefix (whitespace before `func`, after any `//go:` directives)
		// belongs on the outermost node, so it moves to the wrapper; the inner
		// declaration keeps its leading directives but is otherwise prefix-less.
		declPrefix := md.Prefix
		md.Prefix = java.EmptySpace
		return &golang.MethodDeclaration{
			ID:          uuid.New(),
			Prefix:      declPrefix,
			Receiver:    *receiver,
			Declaration: md,
		}
	}

	return md
}

// mapTypeParams maps a declaration-site type parameter list `[...]` (Go 1.18+
// generics) to a J.TypeParameters. Returns nil when there are no type
// parameters. Go groups names sharing a constraint into one field, e.g.
// `[T, U any]`; each name becomes its own J.TypeParameter and only the last
// name in a group carries the shared constraint as its single bound.
func (ctx *parseContext) mapTypeParams(fl *ast.FieldList) *java.TypeParameters {
	if fl == nil || len(fl.List) == 0 {
		return nil
	}
	before := ctx.prefix(fl.Opening)
	ctx.skip(1) // "["

	type unit struct {
		name     *ast.Ident
		field    *ast.Field
		hasBound bool
	}
	var units []unit
	for _, field := range fl.List {
		for j := range field.Names {
			units = append(units, unit{name: field.Names[j], field: field, hasBound: j == len(field.Names)-1})
		}
	}

	var elements []java.RightPadded[java.J]
	for i, u := range units {
		tpPrefix, name := hoistLeftPrefix(ctx.mapIdent(u.name))
		tp := &java.TypeParameter{ID: uuid.New(), Prefix: tpPrefix, Name: name}
		if u.hasBound {
			constraint := ctx.mapTypeExpr(u.field.Type)
			tp.Bounds = &java.Container[java.Expression]{
				Elements: []java.RightPadded[java.Expression]{{Element: constraint}},
			}
		}
		var after java.Space
		if i < len(units)-1 {
			commaOffset := ctx.findNext(',')
			if commaOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(commaOffset))
				ctx.skip(1) // ","
			}
		}
		elements = append(elements, java.RightPadded[java.J]{Element: tp, After: after})
	}

	var markers java.Markers
	if trailingCommaOff := ctx.findNextBefore(',', ctx.boundaryAt(fl.Closing)); len(elements) > 0 && trailingCommaOff >= 0 {
		commaBefore := ctx.prefix(ctx.file.Pos(trailingCommaOff))
		ctx.skip(1) // ","
		commaAfter := ctx.prefix(fl.Closing)
		ctx.skip(1) // "]"
		markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
			Ident:  uuid.New(),
			Before: commaBefore,
			After:  commaAfter,
		}})
	} else {
		closePrefix := ctx.prefix(fl.Closing)
		ctx.skip(1) // "]"
		if len(elements) > 0 {
			elements[len(elements)-1].After = closePrefix
		}
	}

	return &java.TypeParameters{
		ID:             uuid.New(),
		Prefix:         before,
		Markers:        markers,
		TypeParameters: elements,
	}
}

// mapReturnType maps function return types.
// Returns nil for no return, a single Expression for one type, or a TypeList for multiple.
// Handles both unnamed `(int, error)` and named `(n int, err error)` returns.
func (ctx *parseContext) mapReturnType(results *ast.FieldList) java.Expression {
	if results == nil || len(results.List) == 0 {
		return nil
	}

	// Check if return types are parenthesized
	if results.Opening.IsValid() {
		// Parenthesized: `(int, error)`, `(int)`, or `(n int, err error)`
		before := ctx.prefix(results.Opening)
		ctx.skip(1) // "("

		var elements []java.RightPadded[java.Statement]
		for i, field := range results.List {
			if len(field.Names) == 0 {
				// Unnamed return: just a type expression
				typeExpr := ctx.mapTypeExpr(field.Type)
				// The type prints first and reads the leading whitespace; hoist
				// it onto the VariableDeclarations (the outermost element).
				prefix, typeExpr := hoistLeftPrefix(typeExpr)
				vd := &java.VariableDeclarations{
					ID:       uuid.New(),
					Prefix:   prefix,
					TypeExpr: typeExpr,
					Variables: []java.RightPadded[*java.VariableDeclarator]{
						{Element: &java.VariableDeclarator{ID: uuid.New(), Name: &java.Identifier{ID: uuid.New()}}},
					},
				}
				var after java.Space
				if i < len(results.List)-1 {
					commaOffset := ctx.findNext(',')
					if commaOffset >= 0 {
						after = ctx.prefix(ctx.file.Pos(commaOffset))
						ctx.skip(1) // ","
					}
				}
				elements = append(elements, java.RightPadded[java.Statement]{Element: vd, After: after})
			} else {
				// Named return(s): `n int` or `x, y int`
				var vars []java.RightPadded[*java.VariableDeclarator]
				var vdPrefix java.Space
				for j, fieldName := range field.Names {
					nameIdent := ctx.mapIdent(fieldName)
					if j == 0 {
						// The first name reads the leading whitespace; hoist it
						// onto the VariableDeclarations (the outermost element).
						vdPrefix, nameIdent = hoistLeftPrefix(nameIdent)
					}
					var nameAfter java.Space
					if j < len(field.Names)-1 {
						commaOffset := ctx.findNext(',')
						if commaOffset >= 0 {
							nameAfter = ctx.prefix(ctx.file.Pos(commaOffset))
							ctx.skip(1) // ","
						}
					}
					vars = append(vars, java.RightPadded[*java.VariableDeclarator]{
						Element: &java.VariableDeclarator{ID: uuid.New(), Name: nameIdent},
						After:   nameAfter,
					})
				}
				typeExpr := ctx.mapTypeExpr(field.Type)
				vd := &java.VariableDeclarations{
					ID:        uuid.New(),
					Prefix:    vdPrefix,
					TypeExpr:  typeExpr,
					Variables: vars,
				}
				var after java.Space
				if i < len(results.List)-1 {
					commaOffset := ctx.findNext(',')
					if commaOffset >= 0 {
						after = ctx.prefix(ctx.file.Pos(commaOffset))
						ctx.skip(1) // ","
					}
				}
				elements = append(elements, java.RightPadded[java.Statement]{Element: vd, After: after})
			}
		}

		var markers java.Markers
		if trailingCommaOff := ctx.findNextBefore(',', ctx.boundaryAt(results.Closing)); len(elements) > 0 && trailingCommaOff >= 0 {
			commaBefore := ctx.prefix(ctx.file.Pos(trailingCommaOff))
			ctx.skip(1) // ","
			commaAfter := ctx.prefix(results.Closing)
			ctx.skip(1) // ")"
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
				Ident:  uuid.New(),
				Before: commaBefore,
				After:  commaAfter,
			}})
		} else {
			closePrefix := ctx.prefix(results.Closing)
			ctx.skip(1) // ")"
			if len(elements) > 0 {
				elements[len(elements)-1].After = closePrefix
			}
		}

		return &golang.TypeList{
			ID:    uuid.New(),
			Types: java.Container[java.Statement]{Before: before, Elements: elements, Markers: markers},
			Type:  ctx.resultsType(results),
		}
	}

	// Single non-parenthesized return type
	return ctx.mapTypeExpr(results.List[0].Type)
}

// mapFieldListAsParams maps function parameters.
// Handles named (x int), unnamed (int), and grouped (a, b int) parameters.
// Each ast.Field becomes one VariableDeclarations (possibly with multiple names).
func (ctx *parseContext) mapFieldListAsParams(fl *ast.FieldList) java.Container[java.Statement] {
	before := ctx.prefix(fl.Opening)
	ctx.skip(1) // "("

	var elements []java.RightPadded[java.Statement]
	for i, field := range fl.List {
		if len(field.Names) == 0 {
			// Unnamed parameter: just a type expression (e.g., `int` in `func(int)`)
			typeExpr := ctx.mapTypeExpr(field.Type)
			var varargs *java.Space
			if vrd, ok := typeExpr.(*golang.Variadic); ok && !vrd.Postfix {
				varargs = &vrd.Prefix
				typeExpr = vrd.Element
			}
			// The type prints first and reads the leading whitespace; hoist
			// it onto the VariableDeclarations (the outermost element). When
			// variadic, the `...` prints before the type, so there's nothing
			// to hoist.
			var prefix java.Space
			if varargs == nil {
				prefix, typeExpr = hoistLeftPrefix(typeExpr)
			}
			vd := &java.VariableDeclarations{
				ID:       uuid.New(),
				Prefix:   prefix,
				TypeExpr: typeExpr,
				Varargs:  varargs,
				Variables: []java.RightPadded[*java.VariableDeclarator]{
					{Element: &java.VariableDeclarator{ID: uuid.New(), Name: &java.Identifier{ID: uuid.New()}}},
				},
			}
			var after java.Space
			if i < len(fl.List)-1 {
				commaOffset := ctx.findNext(',')
				if commaOffset >= 0 {
					after = ctx.prefix(ctx.file.Pos(commaOffset))
					ctx.skip(1) // ","
				}
			}
			elements = append(elements, java.RightPadded[java.Statement]{Element: vd, After: after})
		} else {
			// Named parameter(s): `a int` or `a, b int` (grouped names sharing a type)
			// Map all names first (source order), then the shared type
			var vars []java.RightPadded[*java.VariableDeclarator]
			var vdPrefix java.Space
			for j, fieldName := range field.Names {
				nameIdent := ctx.mapIdent(fieldName)
				if j == 0 {
					// The first name reads the leading whitespace; hoist it
					// onto the VariableDeclarations (the outermost element).
					vdPrefix, nameIdent = hoistLeftPrefix(nameIdent)
				}
				var nameAfter java.Space
				if j < len(field.Names)-1 {
					commaOffset := ctx.findNext(',')
					if commaOffset >= 0 {
						nameAfter = ctx.prefix(ctx.file.Pos(commaOffset))
						ctx.skip(1) // ","
					}
				}
				vars = append(vars, java.RightPadded[*java.VariableDeclarator]{
					Element: &java.VariableDeclarator{ID: uuid.New(), Name: nameIdent},
					After:   nameAfter,
				})
			}

			typeExpr := ctx.mapTypeExpr(field.Type)
			var varargs *java.Space
			if vrd, ok := typeExpr.(*golang.Variadic); ok && !vrd.Postfix {
				varargs = &vrd.Prefix
				typeExpr = vrd.Element
			}
			vd := &java.VariableDeclarations{
				ID:        uuid.New(),
				Prefix:    vdPrefix,
				TypeExpr:  typeExpr,
				Varargs:   varargs,
				Variables: vars,
			}

			var after java.Space
			if i < len(fl.List)-1 {
				commaOffset := ctx.findNext(',')
				if commaOffset >= 0 {
					after = ctx.prefix(ctx.file.Pos(commaOffset))
					ctx.skip(1) // ","
				}
			}
			elements = append(elements, java.RightPadded[java.Statement]{Element: vd, After: after})
		}
	}

	var markers java.Markers
	if len(elements) > 0 {
		trailingCommaOff := ctx.findNextBefore(',', ctx.boundaryAt(fl.Closing))
		if trailingCommaOff >= 0 {
			commaBefore := ctx.prefix(ctx.file.Pos(trailingCommaOff))
			ctx.skip(1) // ","
			commaAfter := ctx.prefix(fl.Closing)
			ctx.skip(1) // ")"
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
				Ident:  uuid.New(),
				Before: commaBefore,
				After:  commaAfter,
			}})
		} else {
			closePrefix := ctx.prefix(fl.Closing)
			ctx.skip(1) // ")"
			elements[len(elements)-1].After = closePrefix
		}
	} else {
		closeParen := ctx.prefix(fl.Closing)
		ctx.skip(1) // ")"
		if !closeParen.IsEmpty() {
			elements = append(elements, java.RightPadded[java.Statement]{
				Element: &java.Empty{ID: uuid.New()},
				After:   closeParen,
			})
		}
	}

	return java.Container[java.Statement]{Before: before, Elements: elements, Markers: markers}
}

// takeSemicolon claims an explicit `;` written between the element just
// mapped and `boundary`, where the next one starts. Go's tokenizer
// inserts semicolons at end of line and reports neither the inserted nor
// the written one in the AST, so a `;` in the source is recoverable only
// from the source text.
func takeSemicolon[T any](ctx *parseContext, rp *java.RightPadded[T], boundary int) {
	// Only the very next token can be this element's terminator. One
	// further off belongs to something else — the statement enclosing
	// the list, or an expression still to be mapped. `boundary`, where
	// the caller knows one, is where the next element starts: a `;` at
	// or past it is that element's.
	off := ctx.nextTokenOffset()
	if off < 0 || ctx.src[off] != ';' || (boundary > 0 && off >= boundary) {
		return
	}
	rp.After = ctx.prefix(ctx.file.Pos(off))
	ctx.skip(1) // ";"
	rp.Markers = java.AddMarker(rp.Markers, golang.NewSemicolon())
}

// literalSource is the source text of the string literal at pos,
// delimiters included, found by scanning to the closing one: an
// interpreted string ends at an unescaped quote, a raw string at the
// next backtick.
func (ctx *parseContext) literalSource(pos token.Pos) string {
	start := ctx.file.Offset(pos)
	if start >= len(ctx.src) {
		return ""
	}
	quote := ctx.src[start]
	i := start + 1
	for i < len(ctx.src) {
		c := ctx.src[i]
		if quote == '"' && c == '\\' {
			i += 2
			continue
		}
		i++
		if c == quote {
			break
		}
	}
	return string(ctx.src[start:i])
}

// boundaryAt is the offset of pos, or -1 when the position is absent so
// that a scan bounded by it finds nothing rather than running to EOF.
func (ctx *parseContext) boundaryAt(pos token.Pos) int {
	if !pos.IsValid() {
		return -1
	}
	return ctx.file.Offset(pos)
}

// nextTokenOffset returns the offset of the first byte at or after the
// cursor that is neither whitespace nor part of a comment, or -1.
func (ctx *parseContext) nextTokenOffset() int {
	i := ctx.cursor
	for i < len(ctx.src) {
		switch c := ctx.src[i]; {
		case c == ' ' || c == '\t' || c == '\n' || c == '\r':
			i++
		case c == '/' && i+1 < len(ctx.src) && ctx.src[i+1] == '/':
			for i < len(ctx.src) && ctx.src[i] != '\n' {
				i++
			}
		case c == '/' && i+1 < len(ctx.src) && ctx.src[i+1] == '*':
			i += 2
			for i+1 < len(ctx.src) && !(ctx.src[i] == '*' && ctx.src[i+1] == '/') {
				i++
			}
			i += 2
		default:
			return i
		}
	}
	return -1
}

// closeSpecGroup parks the space before a declaration group's `)`. The
// last element's After normally holds it, but when that element claimed
// a trailing `;` its After is already spoken for, so the space rides an
// Empty — the same slot an otherwise empty group's comments use.
func closeSpecGroup(elements []java.RightPadded[java.Statement], rparenPrefix java.Space) []java.RightPadded[java.Statement] {
	if n := len(elements); n > 0 && java.FindMarker[golang.Semicolon](elements[n-1].Markers) == nil {
		elements[n-1].After = rparenPrefix
		return elements
	}
	if len(elements) == 0 && len(rparenPrefix.Comments()) == 0 && rparenPrefix.Whitespace() == "" {
		return elements
	}
	return append(elements, java.RightPadded[java.Statement]{
		Element: &java.Empty{ID: uuid.New()},
		After:   rparenPrefix,
	})
}

// terminateSpec wraps spec i of a parenthesized declaration group.
func (ctx *parseContext) terminateSpec(stmt java.Statement, decl *ast.GenDecl, i int) java.RightPadded[java.Statement] {
	rp := java.RightPadded[java.Statement]{Element: stmt}
	boundary := ctx.file.Offset(decl.Rparen)
	if i+1 < len(decl.Specs) {
		boundary = ctx.file.Offset(decl.Specs[i+1].Pos())
	}
	takeSemicolon(ctx, &rp, boundary)
	return rp
}

// terminate wraps entry i of a struct or interface field list.
func (ctx *parseContext) terminate(stmt java.Statement, fl *ast.FieldList, i int) java.RightPadded[java.Statement] {
	rp := java.RightPadded[java.Statement]{Element: stmt}
	boundary := ctx.file.Offset(fl.Closing)
	if i+1 < len(fl.List) {
		boundary = ctx.file.Offset(fl.List[i+1].Pos())
	}
	takeSemicolon(ctx, &rp, boundary)
	return rp
}

// mapBlockStmt maps a block statement.
func (ctx *parseContext) mapBlockStmt(block *ast.BlockStmt) *java.Block {
	prefix := ctx.prefix(block.Lbrace)
	ctx.skip(1) // "{"

	var stmts []java.RightPadded[java.Statement]
	for i, stmt := range block.List {
		mapped := ctx.mapStmt(stmt)
		if mapped == nil {
			continue
		}
		rp := java.RightPadded[java.Statement]{Element: mapped}

		boundary := ctx.file.Offset(block.Rbrace)
		if i+1 < len(block.List) {
			boundary = ctx.file.Offset(block.List[i+1].Pos())
		}
		takeSemicolon(ctx, &rp, boundary)

		stmts = append(stmts, rp)
	}

	end := ctx.prefix(block.Rbrace)
	ctx.skip(1) // "}"

	return &java.Block{ID: uuid.New(), Prefix: prefix, Statements: stmts, End: end}
}

// mapStmt maps a statement.
func (ctx *parseContext) mapStmt(stmt ast.Stmt) java.Statement {
	switch s := stmt.(type) {
	case *ast.ReturnStmt:
		return ctx.mapReturnStmt(s)
	case *ast.AssignStmt:
		return ctx.mapAssignStmt(s)
	case *ast.ExprStmt:
		return ctx.mapExprStmt(s)
	case *ast.IfStmt:
		return ctx.mapIfStmt(s)
	case *ast.SwitchStmt:
		return ctx.mapSwitchStmt(s)
	case *ast.CaseClause:
		return ctx.mapCaseClause(s)
	case *ast.ForStmt:
		return ctx.mapForStmt(s)
	case *ast.RangeStmt:
		return ctx.mapRangeStmt(s)
	case *ast.IncDecStmt:
		return ctx.mapIncDecStmt(s)
	case *ast.GoStmt:
		return ctx.mapGoStmt(s)
	case *ast.DeferStmt:
		return ctx.mapDeferStmt(s)
	case *ast.SendStmt:
		return ctx.mapSendStmt(s)
	case *ast.BranchStmt:
		return ctx.mapBranchStmt(s)
	case *ast.LabeledStmt:
		return ctx.mapLabeledStmt(s)
	case *ast.BlockStmt:
		return ctx.mapBlockStmt(s)
	case *ast.DeclStmt:
		return ctx.mapDeclStmt(s)
	case *ast.SelectStmt:
		return ctx.mapSelectStmt(s)
	case *ast.TypeSwitchStmt:
		return ctx.mapTypeSwitchStmt(s)
	case *ast.CommClause:
		return ctx.mapCommClause(s)
	case *ast.EmptyStmt:
		return ctx.mapEmptyStmt(s)
	default:
		return nil
	}
}

// mapReturnStmt maps a return statement. Zero- and single-value returns map to
// java.Return (mirroring Java's J.Return); multi-value returns (`return 0, nil`)
// map to golang.Return, just as multi-value assignments map to MultiAssignment.
func (ctx *parseContext) mapReturnStmt(stmt *ast.ReturnStmt) java.Statement {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("return"))

	var exprs []java.RightPadded[java.Expression]
	for i, expr := range stmt.Results {
		mapped := ctx.mapExpr(expr)
		var after java.Space
		if i < len(stmt.Results)-1 {
			commaOffset := ctx.findNext(',')
			if commaOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(commaOffset))
				ctx.skip(1) // ","
			}
		}
		exprs = append(exprs, java.RightPadded[java.Expression]{Element: mapped, After: after})
	}

	if len(exprs) > 1 {
		return &golang.Return{ID: uuid.New(), Prefix: prefix, Expressions: exprs}
	}

	var single java.Expression
	if len(exprs) == 1 {
		single = exprs[0].Element
	}
	return &java.Return{ID: uuid.New(), Prefix: prefix, Expression: single}
}

// mapAssignStmt maps an assignment statement.
func (ctx *parseContext) mapAssignStmt(stmt *ast.AssignStmt) java.Statement {
	// Check for compound assignment operators (+=, -=, etc.) — always single LHS/RHS
	if len(stmt.Lhs) == 1 && len(stmt.Rhs) == 1 {
		// Go's `&^=` (bit-clear assign) has no J.AssignmentOperation.Type
		// equivalent → golang.AssignmentOperation.
		if stmt.Tok == token.AND_NOT_ASSIGN {
			lhs := ctx.mapExpr(stmt.Lhs[0])
			prefix, lhs := hoistLeftPrefix(lhs)
			opPrefix := ctx.prefix(stmt.TokPos)
			ctx.skip(len(stmt.Tok.String()))
			rhs := ctx.mapExpr(stmt.Rhs[0])
			return &golang.AssignmentOperation{
				ID:         uuid.New(),
				Prefix:     prefix,
				Variable:   lhs,
				Operator:   java.LeftPadded[golang.AssignmentOperator]{Before: opPrefix, Element: golang.AssignAndNot},
				Assignment: rhs,
				Type:       ctx.assignedType(stmt.Lhs[0], stmt.Rhs[0]),
			}
		}
		if op, ok := mapAssignmentOp(stmt.Tok); ok {
			lhs := ctx.mapExpr(stmt.Lhs[0])
			prefix, lhs := hoistLeftPrefix(lhs)
			opPrefix := ctx.prefix(stmt.TokPos)
			ctx.skip(len(stmt.Tok.String()))
			rhs := ctx.mapExpr(stmt.Rhs[0])
			return &java.AssignmentOperation{
				ID:         uuid.New(),
				Prefix:     prefix,
				Variable:   lhs,
				Operator:   java.LeftPadded[java.AssignmentOperator]{Before: opPrefix, Element: op},
				Assignment: rhs,
				Type:       ctx.assignedType(stmt.Lhs[0], stmt.Rhs[0]),
			}
		}
	}

	// Multi-value assignment: x, y = 1, 2 or x, y := f()
	if len(stmt.Lhs) > 1 || len(stmt.Rhs) > 1 {
		var lhsExprs []java.RightPadded[java.Expression]
		var prefix java.Space
		for i, expr := range stmt.Lhs {
			mapped := ctx.mapExpr(expr)
			if i == 0 {
				prefix, mapped = hoistLeftPrefix(mapped)
			}
			var after java.Space
			if i < len(stmt.Lhs)-1 {
				commaOffset := ctx.findNext(',')
				if commaOffset >= 0 {
					after = ctx.prefix(ctx.file.Pos(commaOffset))
					ctx.skip(1) // ","
				}
			}
			lhsExprs = append(lhsExprs, java.RightPadded[java.Expression]{Element: mapped, After: after})
		}

		opPrefix := ctx.prefix(stmt.TokPos)
		ctx.skip(len(stmt.Tok.String()))

		var rhsExprs []java.RightPadded[java.Expression]
		for i, expr := range stmt.Rhs {
			mapped := ctx.mapExpr(expr)
			var after java.Space
			if i < len(stmt.Rhs)-1 {
				commaOffset := ctx.findNext(',')
				if commaOffset >= 0 {
					after = ctx.prefix(ctx.file.Pos(commaOffset))
					ctx.skip(1) // ","
				}
			}
			rhsExprs = append(rhsExprs, java.RightPadded[java.Expression]{Element: mapped, After: after})
		}

		var markers java.Markers
		if stmt.Tok == token.DEFINE {
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.ShortVarDecl{Ident: uuid.New()}})
		}

		return &golang.MultiAssignment{
			ID:        uuid.New(),
			Prefix:    prefix,
			Markers:   markers,
			Variables: lhsExprs,
			Operator:  java.LeftPadded[java.Space]{Before: opPrefix},
			Values:    rhsExprs,
		}
	}

	// Single assignment: x = 1 or x := 1
	lhs := ctx.mapExpr(stmt.Lhs[0])
	prefix, lhs := hoistLeftPrefix(lhs)
	opPrefix := ctx.prefix(stmt.TokPos)
	ctx.skip(len(stmt.Tok.String()))
	rhs := ctx.mapExpr(stmt.Rhs[0])

	var markers java.Markers
	if stmt.Tok == token.DEFINE {
		markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.ShortVarDecl{Ident: uuid.New()}})
	}

	return &java.Assignment{
		ID:       uuid.New(),
		Prefix:   prefix,
		Markers:  markers,
		Type:     ctx.assignedType(stmt.Lhs[0], stmt.Rhs[0]),
		Variable: lhs,
		Value:    java.LeftPadded[java.Expression]{Before: opPrefix, Element: rhs},
	}
}

// assignedType is the type of what an assignment writes, taken from the
// value where the target carries none — the blank identifier is the one
// that does not.
func (ctx *parseContext) assignedType(lhs, rhs ast.Expr) java.JavaType {
	for _, e := range []ast.Expr{lhs, rhs} {
		if tv, ok := ctx.typeInfo.Types[e]; ok && tv.Type != nil {
			return ctx.mapper.mapType(tv.Type)
		}
	}
	return nil
}

func mapAssignmentOp(tok token.Token) (java.AssignmentOperator, bool) {
	switch tok {
	case token.ADD_ASSIGN:
		return java.AddAssign, true
	case token.SUB_ASSIGN:
		return java.SubAssign, true
	case token.MUL_ASSIGN:
		return java.MulAssign, true
	case token.QUO_ASSIGN:
		return java.DivAssign, true
	case token.REM_ASSIGN:
		return java.ModAssign, true
	case token.AND_ASSIGN:
		return java.AndAssign, true
	case token.OR_ASSIGN:
		return java.OrAssign, true
	case token.XOR_ASSIGN:
		return java.XorAssign, true
	case token.SHL_ASSIGN:
		return java.ShlAssign, true
	case token.SHR_ASSIGN:
		return java.ShrAssign, true
	case token.AND_NOT_ASSIGN:
		return java.AndNotAssign, true
	default:
		return 0, false
	}
}

// mapDeclStmt maps a declaration statement inside a function body.
func (ctx *parseContext) mapDeclStmt(stmt *ast.DeclStmt) java.Statement {
	switch d := stmt.Decl.(type) {
	case *ast.GenDecl:
		return ctx.mapGenDecl(d)
	default:
		return nil
	}
}

// mapExprStmt maps an expression statement.
func (ctx *parseContext) mapExprStmt(stmt *ast.ExprStmt) java.Statement {
	expr := ctx.mapExpr(stmt.X)
	if expr == nil {
		return nil
	}
	if s, ok := expr.(java.Statement); ok {
		return s
	}
	// `(h())` and a bare name are expressions the J model has no
	// statement node for; the wrapper puts them in statement position.
	prefix, expr := hoistLeftPrefix(expr)
	return &golang.ExpressionStatement{ID: uuid.New(), Prefix: prefix, Expression: expr}
}

// mapIfStmt maps an if statement. A plain `if cond { }` maps to java.If
// (mirroring J.If); an init clause (`if x := f(); cond { }`) wraps that java.If
// in a golang.StatementWithInit, which J.If has no slot for.
func (ctx *parseContext) mapIfStmt(stmt *ast.IfStmt) java.Statement {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("if"))

	init := ctx.mapInitClause(stmt.Init, stmt.Cond.Pos())

	cond := ctx.mapExpr(stmt.Cond)
	body := ctx.mapBlockStmt(stmt.Body)

	var elsePart *java.Else
	if stmt.Else != nil {
		// Find the `else` keyword between the closing `}` of Then and the start of Else
		elseOff := ctx.findNextString("else")
		if elseOff >= 0 {
			elsePrefix := ctx.prefix(ctx.file.Pos(elseOff))
			ctx.skip(len("else"))
			elseBody := ctx.mapStmt(stmt.Else)
			if elseBody != nil {
				elsePart = &java.Else{
					ID:     uuid.New(),
					Prefix: elsePrefix,
					Body:   java.RightPadded[java.Statement]{Element: elseBody},
				}
			}
		}
	}

	innerPrefix := prefix
	if init != nil {
		innerPrefix = java.EmptySpace
	}
	return wrapWithInit(prefix, init, &java.If{
		ID:        uuid.New(),
		Prefix:    innerPrefix,
		Condition: controlParentheses(cond),
		ThenPart:  java.RightPadded[java.Statement]{Element: body},
		ElsePart:  elsePart,
	})
}

// controlParentheses wraps a bare condition in a synthetic ControlParentheses,
// mirroring how Java models an `if` condition. Go has no parens there, so the
// wrapper carries no whitespace of its own (it lives on the inner element) and
// the printer emits only the inner expression.
func controlParentheses(inner java.Expression) *java.ControlParentheses {
	return &java.ControlParentheses{
		ID:      uuid.New(),
		Markers: java.EmptyMarkers,
		Tree:    java.RightPadded[java.Expression]{Element: inner},
	}
}

// switchSelector wraps a switch selector in a ControlParentheses (matching
// J.Switch). The selector's leading space is hoisted onto the wrapper so it
// lives on the outermost element (the selector's own prefix), matching Java's
// `switch (x)` model; the printer emits only the inner element (Go has no parens).
func switchSelector(inner java.Expression) *java.ControlParentheses {
	prefix, hoisted := hoistLeftPrefix(inner)
	return &java.ControlParentheses{
		ID:      uuid.New(),
		Prefix:  prefix,
		Markers: java.EmptyMarkers,
		Tree:    java.RightPadded[java.Expression]{Element: hoisted},
	}
}

// wrapWithInit wraps an inner if/switch in a golang.StatementWithInit when an
// init clause is present, moving the keyword prefix onto the wrapper and
// leaving the inner statement prefix-less. With no init it returns inner as-is.
// mapInitClause maps the `<stmt>;` that may precede an `if` or `switch`
// header. Either half may be absent: `switch ; {` has no statement, and
// a line break can separate clause from condition in place of a written
// `;`. A java.Empty stands in for the one, a Semicolon marker records
// the other.
func (ctx *parseContext) mapInitClause(init ast.Stmt, headerEnd token.Pos) *java.RightPadded[java.Statement] {
	var element java.Statement
	if init != nil {
		element = ctx.mapStmt(init)
	}
	rp := java.RightPadded[java.Statement]{Element: element}
	takeSemicolon(ctx, &rp, ctx.file.Offset(headerEnd))
	if rp.Element == nil {
		if java.FindMarker[golang.Semicolon](rp.Markers) == nil {
			return nil
		}
		rp.Element = &java.Empty{ID: uuid.New()}
	}
	return &rp
}

func wrapWithInit(prefix java.Space, init *java.RightPadded[java.Statement], inner java.Statement) java.Statement {
	if init == nil {
		return inner
	}
	return &golang.StatementWithInit{
		ID:        uuid.New(),
		Prefix:    prefix,
		Init:      *init,
		Statement: inner,
	}
}

// mapSwitchStmt maps a switch statement. A plain switch maps to java.Switch
// (mirroring J.Switch); an init clause wraps it in a golang.StatementWithInit.
func (ctx *parseContext) mapSwitchStmt(stmt *ast.SwitchStmt) java.Statement {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("switch"))

	init := ctx.mapInitClause(stmt.Init, stmt.Body.Lbrace)

	var selectorExpr java.Expression = &java.Empty{ID: uuid.New(), Markers: java.EmptyMarkers}
	if stmt.Tag != nil {
		selectorExpr = ctx.mapExpr(stmt.Tag)
	}

	body := ctx.mapBlockStmt(stmt.Body)

	innerPrefix := prefix
	if init != nil {
		innerPrefix = java.EmptySpace
	}
	return wrapWithInit(prefix, init, &java.Switch{
		ID:       uuid.New(),
		Prefix:   innerPrefix,
		Selector: switchSelector(selectorExpr),
		Body:     body,
	})
}

// mapCaseClause maps a case or default clause.
func (ctx *parseContext) mapCaseClause(clause *ast.CaseClause) *java.Case {
	prefix := ctx.prefix(clause.Pos())

	var exprs java.Container[java.Expression]
	if len(clause.List) > 0 {
		// case expr1, expr2:
		ctx.skip(len("case"))
		var elements []java.RightPadded[java.Expression]
		for i, expr := range clause.List {
			mapped := ctx.mapExpr(expr)
			var after java.Space
			if i < len(clause.List)-1 {
				commaOffset := ctx.findNext(',')
				if commaOffset >= 0 {
					after = ctx.prefix(ctx.file.Pos(commaOffset))
					ctx.skip(1) // ","
				}
			}
			elements = append(elements, java.RightPadded[java.Expression]{Element: mapped, After: after})
		}
		exprs = java.Container[java.Expression]{Elements: elements}
	} else {
		// default: mirror the shape every other parser produces — a single
		// J.Identifier named "default" as the sole case label, so a visitor
		// indexing J.Case.getCaseLabels().get(0) stays safe.
		ctx.skip(len("default"))
		exprs = java.Container[java.Expression]{
			Elements: []java.RightPadded[java.Expression]{
				{Element: &java.Identifier{ID: uuid.New(), Name: "default"}},
			},
		}
	}

	// Skip the colon
	colonOffset := ctx.findNext(':')
	var colonPrefix java.Space
	if colonOffset >= 0 {
		colonPrefix = ctx.prefix(ctx.file.Pos(colonOffset))
		ctx.skip(1) // ":"
	}

	// Body statements
	var body []java.RightPadded[java.Statement]
	for i, stmt := range clause.Body {
		mapped := ctx.mapStmt(stmt)
		if mapped == nil {
			continue
		}
		rp := java.RightPadded[java.Statement]{Element: mapped}
		boundary := 0
		if i+1 < len(clause.Body) {
			boundary = ctx.file.Offset(clause.Body[i+1].Pos())
		}
		takeSemicolon(ctx, &rp, boundary)
		body = append(body, rp)
	}

	return &java.Case{
		ID:          uuid.New(),
		Prefix:      prefix,
		Expressions: exprs,
		Body:        java.Container[java.Statement]{Before: colonPrefix, Elements: body},
	}
}

// mapSelectStmt maps a select statement. select is not a Java switch, so it maps
// to golang.Select — its clauses are golang.CommClause, which are not java.Case.
func (ctx *parseContext) mapSelectStmt(stmt *ast.SelectStmt) *golang.Select {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("select"))
	body := ctx.mapBlockStmt(stmt.Body)

	return &golang.Select{
		ID:     uuid.New(),
		Prefix: prefix,
		Body:   body,
	}
}

// mapCommClause maps a communication clause in a select statement.
func (ctx *parseContext) mapCommClause(clause *ast.CommClause) *golang.CommClause {
	prefix := ctx.prefix(clause.Pos())

	var comm java.Statement
	if clause.Comm != nil {
		// case <-ch: or case ch <- val: or case v := <-ch:
		ctx.skip(len("case"))
		comm = ctx.mapStmt(clause.Comm)
	} else {
		// default:
		ctx.skip(len("default"))
	}

	// Skip the colon
	colonOffset := ctx.findNext(':')
	var colonPrefix java.Space
	if colonOffset >= 0 {
		colonPrefix = ctx.prefix(ctx.file.Pos(colonOffset))
		ctx.skip(1)
	}

	var body []java.RightPadded[java.Statement]
	for i, stmt := range clause.Body {
		mapped := ctx.mapStmt(stmt)
		if mapped == nil {
			continue
		}
		rp := java.RightPadded[java.Statement]{Element: mapped}
		boundary := 0
		if i+1 < len(clause.Body) {
			boundary = ctx.file.Offset(clause.Body[i+1].Pos())
		}
		takeSemicolon(ctx, &rp, boundary)
		body = append(body, rp)
	}

	return &golang.CommClause{
		ID:     uuid.New(),
		Prefix: prefix,
		Comm:   comm,
		Colon:  colonPrefix,
		Body:   body,
	}
}

// mapTypeSwitchStmt maps a type switch statement.
// Uses Switch with TypeSwitchGuard marker. The assign/guard becomes the tag.
// An init clause wraps the Switch in a golang.StatementWithInit.
func (ctx *parseContext) mapTypeSwitchStmt(stmt *ast.TypeSwitchStmt) java.Statement {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("switch"))

	init := ctx.mapInitClause(stmt.Init, stmt.Assign.Pos())

	// The assign is `x.(type)` (ExprStmt) or `v := x.(type)` (AssignStmt)
	var selectorExpr java.Expression
	switch a := stmt.Assign.(type) {
	case *ast.ExprStmt:
		// `x.(type)` — map the inner expression directly
		selectorExpr = ctx.mapExpr(a.X)
	case *ast.AssignStmt:
		// `v := x.(type)` — map as assignment (which is also an Expression-like construct here)
		if expr, ok := ctx.mapAssignStmt(a).(java.Expression); ok {
			selectorExpr = expr
		}
	}
	if selectorExpr == nil {
		selectorExpr = &java.Empty{ID: uuid.New(), Markers: java.EmptyMarkers}
	}

	body := ctx.mapBlockStmt(stmt.Body)

	innerPrefix := prefix
	if init != nil {
		innerPrefix = java.EmptySpace
	}
	return wrapWithInit(prefix, init, &java.Switch{
		ID:       uuid.New(),
		Prefix:   innerPrefix,
		Markers:  java.MakeMarkers(uuid.New(), []java.Marker{golang.TypeSwitchGuard{Ident: uuid.New()}}),
		Selector: switchSelector(selectorExpr),
		Body:     body,
	})
}

// mapEmptyStmt maps an empty statement (bare semicolons).
func (ctx *parseContext) mapEmptyStmt(stmt *ast.EmptyStmt) *java.Empty {
	prefix := ctx.prefix(stmt.Pos())
	empty := &java.Empty{ID: uuid.New(), Prefix: prefix}
	// An empty statement is a `;` on its own; the implicit kind stands
	// for the one the tokenizer inserts at a line break and has no text.
	if !stmt.Implicit {
		ctx.skip(1) // ";"
		empty.Markers = java.AddMarker(empty.Markers, golang.NewSemicolon())
	}
	return empty
}

// mapForStmt maps a for statement (classic 3-clause, condition-only, or infinite).
func (ctx *parseContext) mapForStmt(stmt *ast.ForStmt) *java.ForLoop {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("for"))

	control := java.ForControl{ID: uuid.New()}

	// Determine if this is a 3-clause for (has semicolons) or a simple for cond / for {}
	// Go's AST normalizes `for ; cond; {}` to Init=nil, Post=nil, same as `for cond {}`.
	// We detect semicolons by looking at the source text between for keyword and body.
	is3Clause := stmt.Init != nil || stmt.Post != nil
	bodyStart := ctx.boundaryAt(stmt.Body.Lbrace)
	if !is3Clause {
		// `for ; cond; {}` has no Init/Post in the AST but is still
		// syntactically 3-clause. Detect by scanning for `;` in the
		// header — but skip rune/string literals so a `';'` inside the
		// condition (e.g. `for tok != ';'`) isn't mistaken for one.
		if ctx.findNextBefore(';', bodyStart) >= 0 {
			is3Clause = true
		}
	}

	if is3Clause {
		// 3-clause for: for [init]; [cond]; [post] {}
		if stmt.Init != nil {
			init := ctx.mapStmt(stmt.Init)
			// The whitespace after "for" is read onto the init clause; hoist it
			// onto the control so it stays attached to the outermost element.
			control.Prefix, init = hoistLeftPrefix(init)
			semicolonOffset := ctx.findNextBefore(';', bodyStart)
			var after java.Space
			if semicolonOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(semicolonOffset))
				ctx.skip(1) // skip ";"
			}
			initRP := java.RightPadded[java.Statement]{Element: init, After: after}
			control.Init = &initRP
		} else {
			// No init but semicolons present: `for ; cond; post {}`
			semicolonOffset := ctx.findNextBefore(';', bodyStart)
			var after java.Space
			if semicolonOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(semicolonOffset))
				ctx.skip(1) // skip ";"
			}
			initRP := java.RightPadded[java.Statement]{Element: &java.Empty{ID: uuid.New()}, After: after}
			control.Init = &initRP
		}

		if stmt.Cond != nil {
			cond := ctx.mapExpr(stmt.Cond)
			semicolonOffset := ctx.findNextBefore(';', bodyStart)
			after := java.EmptySpace
			if semicolonOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(semicolonOffset))
				ctx.skip(1) // skip ";"
			}
			condRP := java.RightPadded[java.Expression]{Element: cond, After: after}
			control.Condition = &condRP
		} else {
			semicolonOffset := ctx.findNextBefore(';', bodyStart)
			after := java.EmptySpace
			if semicolonOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(semicolonOffset))
				ctx.skip(1) // skip ";"
			}
			emptyRP := java.RightPadded[java.Expression]{Element: &java.Empty{ID: uuid.New()}, After: after}
			control.Condition = &emptyRP
		}

		if stmt.Post != nil {
			post := ctx.mapStmt(stmt.Post)
			postRP := java.RightPadded[java.Statement]{Element: post}
			control.Update = &postRP
		} else {
			// `for init; cond; {}` — no update clause. J.ForLoop.Control keeps
			// update as a single-element list across every other parser, so a
			// visitor can index it at 0; fill the slot with a J.Empty rather
			// than leaving it null.
			control.Update = &java.RightPadded[java.Statement]{Element: &java.Empty{ID: uuid.New()}}
		}
	} else {
		// Condition-only `for cond {}` or infinite `for {}`: Go writes no `;`
		// clause separators. Fill init and update with J.Empty placeholders so
		// J.ForLoop.Control keeps the single-element-list shape every other
		// parser produces — indexing getInit()/getUpdate() at 0 stays safe —
		// and mark them synthetic so GoPrinter omits the placeholders and their
		// separators.
		if stmt.Cond != nil {
			cond := ctx.mapExpr(stmt.Cond)
			control.Prefix, cond = hoistLeftPrefix(cond)
			condRP := java.RightPadded[java.Expression]{Element: cond}
			control.Condition = &condRP
		} else {
			// Infinite `for {}`: Java models `for (;;)` with a J.Empty condition,
			// so the field is never null. Fill it with a synthetic J.Empty rather
			// than leaving it nil; GoPrinter omits it via the ImplicitForClauses marker.
			control.Condition = &java.RightPadded[java.Expression]{Element: &java.Empty{ID: uuid.New()}}
		}
		control.Init = &java.RightPadded[java.Statement]{Element: &java.Empty{ID: uuid.New()}}
		control.Update = &java.RightPadded[java.Statement]{Element: &java.Empty{ID: uuid.New()}}
		control.Markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.NewImplicitForClauses()})
	}

	body := ctx.mapBlockStmt(stmt.Body)

	return &java.ForLoop{
		ID:      uuid.New(),
		Prefix:  prefix,
		Control: control,
		Body:    java.RightPadded[java.Statement]{Element: body},
	}
}

// mapRangeStmt maps a for-range statement.
func (ctx *parseContext) mapRangeStmt(stmt *ast.RangeStmt) *java.ForEachLoop {
	prefix := ctx.prefixAndSkip(stmt.Pos(), len("for"))

	control := java.ForEachControl{ID: uuid.New()}

	if stmt.Key != nil {
		// `for [k [, v]] :=|= range expr {}` — the target list and the `:=`/`=`
		// operator are carried by a golang.MultiAssignment (mirroring how Go's
		// general multi-assignment is modeled), so this ForEachControl stays a
		// faithful mirror of Java's J.ForEachLoop.Control.
		var targets []java.RightPadded[java.Expression]
		key := ctx.mapExpr(stmt.Key) // prefix = space after "for"
		// The space after "for" is read onto the key; hoist it onto the
		// ForEachControl so it stays attached to the outermost element.
		control.Prefix, key = hoistLeftPrefix(key)

		if stmt.Value != nil {
			// for k, v ...: key.After captures the space before the comma
			commaOffset := ctx.findNext(',')
			var keyAfter java.Space
			if commaOffset >= 0 {
				keyAfter = ctx.prefix(ctx.file.Pos(commaOffset))
				ctx.skip(1) // ","
			}
			targets = append(targets, java.RightPadded[java.Expression]{Element: key, After: keyAfter})
			value := ctx.mapExpr(stmt.Value) // prefix = space after comma
			targets = append(targets, java.RightPadded[java.Expression]{Element: value})
		} else {
			targets = append(targets, java.RightPadded[java.Expression]{Element: key})
		}

		// Operator: space before `:=`/`=`; the := vs = distinction is the
		// ShortVarDecl marker, exactly as for general Go assignments.
		opPrefix := ctx.prefix(stmt.TokPos)
		ctx.skip(len(stmt.Tok.String()))
		var markers java.Markers
		if stmt.Tok == token.DEFINE {
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.ShortVarDecl{Ident: uuid.New()}})
		}

		assign := &golang.MultiAssignment{
			ID:        uuid.New(),
			Markers:   markers,
			Variables: targets,
			Operator:  java.LeftPadded[java.Space]{Before: opPrefix},
		}

		// Space between operator and "range" lives on Variable.After.
		rangePrefix := ctx.prefix(stmt.Range)
		control.Variable = java.RightPadded[java.Statement]{Element: assign, After: rangePrefix}
	} else {
		// `for range expr {}` — no loop target; J.Empty fills the Variable slot.
		// Variable.After holds the space between "for" and "range".
		rangePrefix := ctx.prefix(stmt.Range)
		empty := &java.Empty{ID: uuid.New()}
		control.Variable = java.RightPadded[java.Statement]{Element: empty, After: rangePrefix}
	}
	ctx.skip(len("range"))

	iterable := ctx.mapExpr(stmt.X) // prefix = space after "range"
	control.Iterable = java.RightPadded[java.Expression]{Element: iterable}

	body := ctx.mapBlockStmt(stmt.Body)

	return &java.ForEachLoop{
		ID:      uuid.New(),
		Prefix:  prefix,
		Control: control,
		Body:    java.RightPadded[java.Statement]{Element: body},
	}
}

// mapIncDecStmt maps an increment/decrement statement (x++ or x--).
func (ctx *parseContext) mapIncDecStmt(stmt *ast.IncDecStmt) *java.Unary {
	operand := ctx.mapExpr(stmt.X)
	// Postfix operator: the operand is printed first and reads the leading
	// whitespace; hoist it onto the Unary so it stays attached to the outermost
	// element. The operator prefix captures the space between operand and ++/--.
	prefix, operand := hoistLeftPrefix(operand)
	opPrefix := ctx.prefix(stmt.TokPos)
	ctx.skip(len(stmt.Tok.String()))

	var op java.UnaryOperator
	if stmt.Tok == token.INC {
		op = java.PostIncrement
	} else {
		op = java.PostDecrement
	}

	return &java.Unary{
		ID:       uuid.New(),
		Prefix:   prefix,
		Operator: java.LeftPadded[java.UnaryOperator]{Before: opPrefix, Element: op},
		Operand:  operand,
		Type:     ctx.valueTypeOf(stmt.X),
	}
}

// mapGoStmt maps a `go expr` statement.
func (ctx *parseContext) mapGoStmt(stmt *ast.GoStmt) *golang.GoStmt {
	prefix := ctx.prefixAndSkip(stmt.Go, len("go"))
	expr := ctx.mapExpr(stmt.Call)
	return &golang.GoStmt{ID: uuid.New(), Prefix: prefix, Expr: expr}
}

// mapDeferStmt maps a `defer expr` statement.
func (ctx *parseContext) mapDeferStmt(stmt *ast.DeferStmt) *golang.Defer {
	prefix := ctx.prefixAndSkip(stmt.Defer, len("defer"))
	expr := ctx.mapExpr(stmt.Call)
	return &golang.Defer{ID: uuid.New(), Prefix: prefix, Expr: expr}
}

// mapSendStmt maps a channel send statement `ch <- value`.
func (ctx *parseContext) mapSendStmt(stmt *ast.SendStmt) *golang.Send {
	ch := ctx.mapExpr(stmt.Chan)
	prefix, ch := hoistLeftPrefix(ch)
	arrowPrefix := ctx.prefix(stmt.Arrow)
	ctx.skip(2) // "<-"
	value := ctx.mapExpr(stmt.Value)
	return &golang.Send{
		ID:      uuid.New(),
		Prefix:  prefix,
		Channel: ch,
		Arrow:   java.LeftPadded[java.Expression]{Before: arrowPrefix, Element: value},
	}
}

// mapBranchStmt maps break, continue, goto, fallthrough.
func (ctx *parseContext) mapBranchStmt(stmt *ast.BranchStmt) java.Statement {
	switch stmt.Tok {
	case token.BREAK:
		prefix := ctx.prefixAndSkip(stmt.TokPos, len("break"))
		var label *java.Identifier
		if stmt.Label != nil {
			label = ctx.mapIdent(stmt.Label)
		}
		return &java.Break{ID: uuid.New(), Prefix: prefix, Label: label}
	case token.CONTINUE:
		prefix := ctx.prefixAndSkip(stmt.TokPos, len("continue"))
		var label *java.Identifier
		if stmt.Label != nil {
			label = ctx.mapIdent(stmt.Label)
		}
		return &java.Continue{ID: uuid.New(), Prefix: prefix, Label: label}
	case token.GOTO:
		prefix := ctx.prefixAndSkip(stmt.TokPos, len("goto"))
		label := ctx.mapIdent(stmt.Label)
		return &golang.Goto{ID: uuid.New(), Prefix: prefix, Label: label}
	case token.FALLTHROUGH:
		prefix := ctx.prefixAndSkip(stmt.TokPos, len("fallthrough"))
		return &golang.Fallthrough{ID: uuid.New(), Prefix: prefix}
	default:
		return nil
	}
}

// mapLabeledStmt maps a labeled statement `label: stmt`.
func (ctx *parseContext) mapLabeledStmt(stmt *ast.LabeledStmt) *java.Label {
	prefix := ctx.prefix(stmt.Label.Pos())
	name := ctx.mapIdent(stmt.Label)
	colonPrefix := ctx.prefix(stmt.Colon)
	ctx.skip(1) // ":"
	body := ctx.mapStmt(stmt.Stmt)
	return &java.Label{
		ID:        uuid.New(),
		Prefix:    prefix,
		Name:      java.RightPadded[*java.Identifier]{Element: name, After: colonPrefix},
		Statement: body,
	}
}

// mapExpr maps an expression.
func (ctx *parseContext) mapExpr(expr ast.Expr) java.Expression {
	switch e := expr.(type) {
	case *ast.Ident:
		return ctx.mapIdent(e)
	case *ast.BasicLit:
		return ctx.mapBasicLit(e)
	case *ast.BinaryExpr:
		return ctx.mapBinaryExpr(e)
	case *ast.CallExpr:
		return ctx.mapCallExpr(e)
	case *ast.SelectorExpr:
		return ctx.mapSelectorExpr(e)
	case *ast.UnaryExpr:
		return ctx.mapUnaryExpr(e)
	case *ast.CompositeLit:
		return ctx.mapCompositeLit(e)
	case *ast.ParenExpr:
		return ctx.mapParenExpr(e)
	case *ast.StarExpr:
		return ctx.mapStarExpr(e)
	case *ast.ArrayType:
		return ctx.mapArrayType(e)
	case *ast.IndexExpr:
		return ctx.mapIndexExpr(e)
	case *ast.IndexListExpr:
		return ctx.mapIndexListExpr(e)
	case *ast.TypeAssertExpr:
		return ctx.mapTypeAssertExpr(e)
	case *ast.FuncLit:
		return ctx.mapFuncLit(e)
	case *ast.KeyValueExpr:
		return ctx.mapKeyValueExpr(e)
	case *ast.SliceExpr:
		return ctx.mapSliceExpr(e)
	case *ast.MapType:
		return ctx.mapMapType(e)
	case *ast.ChanType:
		return ctx.mapChanType(e)
	case *ast.FuncType:
		return ctx.mapFuncType(e)
	case *ast.InterfaceType:
		return ctx.mapInterfaceType(e)
	case *ast.StructType:
		return ctx.mapStructType(e)
	case *ast.Ellipsis:
		return ctx.mapEllipsis(e)
	default:
		return nil
	}
}

// mapIdent maps an identifier.
func (ctx *parseContext) mapIdent(ident *ast.Ident) *java.Identifier {
	prefix := ctx.prefix(ident.Pos())
	ctx.skip(len(ident.Name))
	id := &java.Identifier{ID: uuid.New(), Prefix: prefix, Name: ident.Name}

	// Type attribution: look up in Defs first, then Uses
	if obj, ok := ctx.typeInfo.Defs[ident]; ok && obj != nil {
		id.Type = ctx.mapper.mapObject(obj)
		id.FieldType = ctx.mapper.mapObjectToVariable(obj, ctx.enclosingMethod)
	} else if obj, ok := ctx.typeInfo.Uses[ident]; ok && obj != nil {
		id.Type = ctx.mapper.mapObject(obj)
		id.FieldType = ctx.mapper.mapObjectToVariable(obj, ctx.enclosingMethod)
		if obj.Parent() == types.Universe {
			id.Markers = java.AddMarker(id.Markers, golang.NewBuiltin())
		}
	}

	return id
}

// mapBasicLit maps a basic literal (string, int, float, etc.)
func (ctx *parseContext) mapBasicLit(lit *ast.BasicLit) *java.Literal {
	prefix := ctx.prefix(lit.Pos())
	source := lit.Value
	if lit.Kind == token.STRING && strings.HasPrefix(source, "`") {
		source = ctx.literalSource(lit.Pos())
	}
	ctx.skip(len(source))

	value, typ := fitLiteral(decodeBasicLitValue(lit), ctx.literalBasicOf(lit))
	return &java.Literal{ID: uuid.New(), Prefix: prefix, Value: value, Source: source, Type: typ}
}

// literalBasicOf resolves a literal's type through a named type's underlying
// basic, since an untyped constant compared against a value of a named type
// (`type Code int`; `2052 <= i` where `i Code`) is converted to that named type
// by go/types. Nil when the literal's type is not a basic one.
func (ctx *parseContext) literalBasicOf(lit *ast.BasicLit) *types.Basic {
	tv, ok := ctx.typeInfo.Types[lit]
	if !ok {
		return nil
	}
	t := tv.Type
	if named, ok := types.Unalias(t).(*types.Named); ok {
		t = named.Underlying()
	}
	basic, _ := t.(*types.Basic)
	return basic
}

// fitLiteral derives a literal's value and primitive together, so that the
// primitive's Java box class holds the value. A consumer may re-box the value
// from the keyword, and Byte.valueOf("191") throws. An integer type takes the
// narrowest keyword at or above its own that holds the value.
func fitLiteral(value any, basic *types.Basic) (any, java.JavaType) {
	if basic == nil {
		return value, nil
	}
	prim := literalPrimitive(basic)
	if prim == nil {
		return value, nil
	}
	switch prim.Keyword {
	case "byte", "short", "int", "long", "char":
		n, ok := integerValue(value, basic.Info()&types.IsUnsigned != 0)
		if !ok {
			return value, nil
		}
		return n, &java.JavaTypePrimitive{Keyword: widenToHold(prim.Keyword, n)}
	case "float", "double":
		f := floatValue(value)
		if v, ok := f.(float64); ok && prim.Keyword == "float" {
			// A float32 constant holds only float32 precision, so `3.14159265358979`
			// is sent as the shortest text of its float32, which Java reads back as a Float.
			f, _ = strconv.ParseFloat(strconv.FormatFloat(v, 'g', -1, 32), 64)
		}
		return f, prim
	}
	return value, prim
}

// integerValue is an integer constant's value as an int64. A float constant
// under an integer type (`time.Sleep(1e9)`) is integral, since go/types accepts
// it only then. An unsigned value above MaxInt64 keeps its bits, as Java's own
// `0xFFFFFFFFFFFFFFFFL` is -1.
func integerValue(value any, unsigned bool) (int64, bool) {
	switch v := value.(type) {
	case int64:
		return v, true
	case float64:
		if v == math.Trunc(v) && v >= math.MinInt64 && v < math.MaxInt64 {
			return int64(v), true
		}
		if unsigned && v == math.Trunc(v) && v >= 0 && v < math.MaxUint64 {
			return int64(uint64(v)), true
		}
	case *big.Int:
		if v.IsInt64() {
			return v.Int64(), true
		}
		if unsigned && v.IsUint64() {
			return int64(v.Uint64()), true
		}
	}
	return 0, false
}

func floatValue(value any) any {
	switch v := value.(type) {
	case int64:
		return float64(v)
	case *big.Int:
		f, _ := new(big.Float).SetInt(v).Float64()
		return f
	}
	return value
}

// widenToHold is the first keyword from `keyword` on that holds n. A char is
// a UTF-16 unit, so a rune beyond the Basic Multilingual Plane is an int.
func widenToHold(keyword string, n int64) string {
	if keyword == "char" {
		if n >= 0 && n <= math.MaxUint16 {
			return "char"
		}
		keyword = "int"
	}
	widths := []struct {
		keyword  string
		min, max int64
	}{
		{"byte", math.MinInt8, math.MaxInt8},
		{"short", math.MinInt16, math.MaxInt16},
		{"int", math.MinInt32, math.MaxInt32},
	}
	reached := false
	for _, w := range widths {
		reached = reached || w.keyword == keyword
		if reached && n >= w.min && n <= w.max {
			return w.keyword
		}
	}
	return "long"
}

func decodeBasicLitValue(lit *ast.BasicLit) any {
	switch lit.Kind {
	case token.STRING:
		if unquoted, err := strconv.Unquote(lit.Value); err == nil {
			return unquoted
		}
	case token.CHAR:
		// A Go rune literal ('x') is an integer constant equal to its Unicode
		// code point, and go/types resolves it to byte or int as readily as
		// rune. Store the numeric code point, never the character string: the
		// JVM LST deserializer is type-directed and coerces an integer-typed
		// J.Literal via <Type>.valueOf(value.toString())
		if unquoted, err := strconv.Unquote(lit.Value); err == nil {
			if rs := []rune(unquoted); len(rs) == 1 {
				return int64(rs[0])
			}
		}
	case token.INT:
		if i, err := strconv.ParseInt(lit.Value, 0, 64); err == nil {
			return i
		}
		// A Go integer constant has arbitrary precision, so one too wide for an
		// int64 is kept as a big.Int, which the JVM side receives as a BigInteger.
		if i, ok := new(big.Int).SetString(lit.Value, 0); ok {
			return i
		}
	case token.FLOAT:
		if f, err := strconv.ParseFloat(lit.Value, 64); err == nil {
			return f
		}
	}
	return lit.Value
}

// hoistLeftPrefix detaches the leading whitespace from a node's first child
// so it can be attached to the enclosing (outermost) element instead, per the
// OpenRewrite convention that whitespace belongs to the outermost element.
func hoistLeftPrefix[T java.J](node T) (java.Space, T) {
	prefix := node.GetPrefix()
	if prefix.Whitespace() == "" && len(prefix.Comments()) == 0 {
		return java.EmptySpace, node
	}
	m := reflect.ValueOf(node).MethodByName("WithPrefix")
	if !m.IsValid() {
		return java.EmptySpace, node
	}
	results := m.Call([]reflect.Value{reflect.ValueOf(java.EmptySpace)})
	if len(results) == 0 {
		return prefix, node
	}
	if r, ok := results[0].Interface().(T); ok {
		return prefix, r
	}
	return prefix, node
}

// mapBinaryExpr maps a binary expression.
func (ctx *parseContext) mapBinaryExpr(expr *ast.BinaryExpr) java.Expression {
	left := ctx.mapExpr(expr.X)
	// The whitespace before the whole expression is read onto the left operand;
	// hoist it onto the Binary so it stays attached to the outermost element.
	prefix, left := hoistLeftPrefix(left)
	opPrefix := ctx.prefix(expr.OpPos)
	op := mapBinaryOp(expr.Op)
	ctx.skip(len(expr.Op.String()))
	right := ctx.mapExpr(expr.Y)

	// Go's `&^` (bit clear) has no J.Binary.Type equivalent → golang.Binary.
	if expr.Op == token.AND_NOT {
		return &golang.Binary{
			ID:       uuid.New(),
			Prefix:   prefix,
			Left:     left,
			Operator: java.LeftPadded[golang.BinaryOperator]{Before: opPrefix, Element: golang.BinAndNot},
			Right:    right,
			Type:     ctx.valueTypeOf(expr),
		}
	}

	b := &java.Binary{
		ID:       uuid.New(),
		Prefix:   prefix,
		Left:     left,
		Operator: java.LeftPadded[java.BinaryOperator]{Before: opPrefix, Element: op},
		Right:    right,
	}

	b.Type = ctx.valueTypeOf(expr)

	return b
}

// mapCallExpr maps a function/method call.
func (ctx *parseContext) mapCallExpr(expr *ast.CallExpr) java.Expression {
	if ctx.isConversion(expr) {
		return ctx.mapConversion(expr)
	}

	// `Map[int](42)` / `Pair[K, V](...)`: the callee is a generic function (or
	// type) instantiated with explicit type arguments. Go reuses *ast.IndexExpr
	// for both this and ordinary indexing (`funcs[0]()`), so disambiguate via the
	// type checker's Instances set before treating `[...]` as type arguments.
	// The callee X is mapped first, then the bracketed type args, matching the
	// positional cursor's left-to-right order.
	calleeAst := expr.Fun
	var typeParams *java.Container[java.Expression]
	var fun java.Expression
	switch f := expr.Fun.(type) {
	case *ast.IndexExpr:
		if ctx.isGenericInstantiation(f.X) {
			calleeAst = f.X
			fun = ctx.mapExpr(f.X)
			typeParams = ctx.mapTypeArgsSingle(f)
		} else {
			fun = ctx.mapExpr(expr.Fun)
		}
	case *ast.IndexListExpr:
		// Multiple bracketed args are only ever a generic instantiation; `a[i, j]`
		// is not valid Go indexing.
		calleeAst = f.X
		fun = ctx.mapExpr(f.X)
		typeParams = ctx.mapTypeArgsMulti(f)
	default:
		fun = ctx.mapExpr(expr.Fun)
	}

	// The whitespace before the call is read onto the callee; hoist it off so it
	// can live on the invocation (the outermost element). Done before decomposing
	// the callee into Select/Name so a FieldAccess callee's own prefix isn't lost.
	miPrefix, fun := hoistLeftPrefix(fun)

	var sel *java.RightPadded[java.Expression]
	var name *java.Identifier

	switch f := fun.(type) {
	case *java.FieldAccess:
		selRP := java.RightPadded[java.Expression]{Element: f.Target, After: f.Name.Before}
		sel = &selRP
		name = f.Name.Element
	case *java.Identifier:
		name = f
	default:
		// Callee is a complex expression (func literal, parenthesized, etc.)
		// Store it as Select with empty Name
		selRP := java.RightPadded[java.Expression]{Element: fun}
		sel = &selRP
		name = &java.Identifier{ID: uuid.New()}
	}

	argsBefore := ctx.prefix(expr.Lparen)
	ctx.skip(1) // "("

	var argElements []java.RightPadded[java.Expression]
	for i, arg := range expr.Args {
		mapped := ctx.mapExpr(arg)
		// Handle variadic spread: last arg with `...`
		if expr.Ellipsis.IsValid() && i == len(expr.Args)-1 {
			ellipsisPrefix := ctx.prefix(expr.Ellipsis)
			ctx.skip(3) // "..."
			// `args...`: the element is printed first and reads the leading
			// whitespace; hoist it onto the Variadic (outermost element).
			var vprefix java.Space
			vprefix, mapped = hoistLeftPrefix(mapped)
			mapped = &golang.Variadic{
				ID:      uuid.New(),
				Prefix:  vprefix,
				Element: mapped,
				Dots:    ellipsisPrefix,
				Postfix: true,
				Type:    ctx.valueTypeOf(arg),
			}
		}
		after := java.EmptySpace
		if i < len(expr.Args)-1 {
			commaOffset := ctx.findNext(',')
			if commaOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(commaOffset))
				ctx.skip(1) // ","
			}
		}
		argElements = append(argElements, java.RightPadded[java.Expression]{Element: mapped, After: after})
	}

	// Check for trailing comma before closing paren
	var markers java.Markers
	if len(argElements) > 0 {
		// Look for a comma between current position and closing paren
		trailingCommaOff := ctx.findNextBefore(',', ctx.boundaryAt(expr.Rparen))
		if trailingCommaOff >= 0 {
			commaBefore := ctx.prefix(ctx.file.Pos(trailingCommaOff))
			ctx.skip(1) // ","
			commaAfter := ctx.prefix(expr.Rparen)
			ctx.skip(1) // ")"
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
				Ident:  uuid.New(),
				Before: commaBefore,
				After:  commaAfter,
			}})
		} else {
			closePrefix := ctx.prefix(expr.Rparen)
			ctx.skip(1) // ")"
			argElements[len(argElements)-1].After = closePrefix
		}
	} else {
		closePrefix := ctx.prefix(expr.Rparen)
		ctx.skip(1) // ")"
		// No element means no After to park the closing space in.
		if !closePrefix.IsEmpty() {
			argElements = append(argElements, java.RightPadded[java.Expression]{
				Element: &java.Empty{ID: uuid.New()},
				After:   closePrefix,
			})
		}
	}

	mi := &java.MethodInvocation{
		ID:             uuid.New(),
		Prefix:         miPrefix,
		Markers:        markers,
		Select:         sel,
		TypeParameters: typeParams,
		Name:           name,
		Arguments:      java.Container[java.Expression]{Before: argsBefore, Elements: argElements},
	}

	// Type attribution for method invocation. For a generic call `Map[int](...)`
	// calleeAst is the underlying callee (`Map`), not the IndexExpr.
	if selExpr, ok := calleeAst.(*ast.SelectorExpr); ok {
		if selection, ok := ctx.typeInfo.Selections[selExpr]; ok {
			mi.MethodType = ctx.mapper.mapSelectionToMethod(selection)
			if mi.MethodType == nil {
				mi.MethodType = ctx.calleeSignature(selection.Obj(), selExpr.Sel.Name, selection.Recv())
			}
		} else if obj, ok := ctx.typeInfo.Uses[selExpr.Sel]; ok {
			// Qualified identifier (pkg.Func) — not a selection, but Sel is in Uses
			mi.MethodType = ctx.calleeSignature(obj, selExpr.Sel.Name, nil)
		}
	} else if ident, ok := calleeAst.(*ast.Ident); ok {
		if obj, ok := ctx.typeInfo.Uses[ident]; ok {
			mi.MethodType = ctx.calleeSignature(obj, ident.Name, nil)
		}
	}
	if mi.MethodType == nil {
		if bt := ctx.builtinSignature(expr.Fun, name.Name); bt != nil {
			mi.MethodType = bt
			// The callee identifier carries the method type, as a declared
			// function's does.
			name.Type = bt
		}
	}

	if marker := ctx.builtinMarker(expr.Fun); marker != nil {
		mi.Markers = java.AddMarker(mi.Markers, marker)
	}

	return mi
}

func (ctx *parseContext) builtinMarker(callee ast.Expr) java.Marker {
	if ident, ok := callee.(*ast.Ident); ok {
		if _, ok := ctx.typeInfo.Uses[ident].(*types.Builtin); ok {
			return golang.NewBuiltin()
		}
	}
	return nil
}

// builtinSignature types a call to a builtin. Go resolves one to a
// *types.Builtin, whose own type is invalid, and records the signature the call
// site instantiated on the callee expression instead. A builtin belongs to no
// package, so it takes `builtin`, the one Go's own documentation files it under.
func (ctx *parseContext) builtinSignature(callee ast.Expr, name string) *java.JavaTypeMethod {
	var obj types.Object
	switch c := callee.(type) {
	case *ast.Ident:
		obj = ctx.typeInfo.Uses[c]
	case *ast.SelectorExpr:
		obj = ctx.typeInfo.Uses[c.Sel]
	}
	if _, ok := obj.(*types.Builtin); !ok {
		return nil
	}
	sig, ok := ctx.typeInfo.Types[callee].Type.(*types.Signature)
	if !ok {
		return nil
	}
	return ctx.mapper.mapSignature(sig, name, ctx.mapper.packageClass("builtin"))
}

// isConversion reports whether a call is Go's `T(x)`, which converts one value
// to a type and is spelled exactly like a call to a function named T. Only a
// single operand with no `...` converts, so a callee naming a type in any other
// shape leaves a call.
func (ctx *parseContext) isConversion(expr *ast.CallExpr) bool {
	tv, ok := ctx.typeInfo.Types[expr.Fun]
	return ok && tv.IsType() && len(expr.Args) == 1 && !expr.Ellipsis.IsValid()
}

// mapConversion maps `T(x)` onto the slots java.TypeCast describes.
func (ctx *parseContext) mapConversion(expr *ast.CallExpr) java.Expression {
	prefix, typeExpr := hoistLeftPrefix(ctx.mapTypeExpr(expr.Fun))

	lparenPrefix := ctx.prefix(expr.Lparen)
	ctx.skip(1) // "("

	operand := ctx.mapExpr(expr.Args[0])

	var markers java.Markers
	var rparenPrefix java.Space
	if commaOffset := ctx.findNextBefore(',', ctx.boundaryAt(expr.Rparen)); commaOffset >= 0 {
		commaBefore := ctx.prefix(ctx.file.Pos(commaOffset))
		ctx.skip(1) // ","
		commaAfter := ctx.prefix(expr.Rparen)
		markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
			Ident:  uuid.New(),
			Before: commaBefore,
			After:  commaAfter,
		}})
	} else {
		rparenPrefix = ctx.prefix(expr.Rparen)
	}
	ctx.skip(1) // ")"

	return &java.TypeCast{
		ID:      uuid.New(),
		Prefix:  prefix,
		Markers: markers,
		Clazz: &java.ControlParentheses{
			ID:     uuid.New(),
			Prefix: lparenPrefix,
			Tree:   java.RightPadded[java.Expression]{Element: typeExpr, After: rparenPrefix},
		},
		Expr: operand,
	}
}

// calleeSignature is the signature a call goes through, whether the
// callee is a declared function or a value of func type — a parameter, a
// local, a struct field. recv is the type the callee was selected from,
// nil for a bare identifier. A builtin has no signature to give.
func (ctx *parseContext) calleeSignature(obj types.Object, name string, recv types.Type) *java.JavaTypeMethod {
	if obj == nil {
		return nil
	}
	if fn, ok := obj.(*types.Func); ok {
		return ctx.mapper.mapMethodObject(fn)
	}
	if sig, ok := obj.Type().Underlying().(*types.Signature); ok {
		// A named func type is what the call goes through, the way an
		// interface is for a method. An unnamed one names nothing, so a
		// func-typed field falls back to the type that declares it.
		var declaring *java.JavaTypeClass
		// mapType is the depth-bounded, panic-guarded entry; the
		// mapNamed underneath it is not.
		if _, ok := obj.Type().(*types.Named); ok {
			declaring = classOf(ctx.mapper.mapType(obj.Type()))
		} else if recv != nil {
			declaring = classOf(ctx.mapper.mapType(recv))
		}
		return ctx.mapper.mapSignature(sig, name, declaring)
	}
	return nil
}

// isGenericInstantiation reports whether x — the operand of an *ast.IndexExpr
// used as a call target — denotes a generic function or type being instantiated
// with explicit type arguments (e.g. `Map` in `Map[int](42)`), as opposed to a
// value being indexed (e.g. `funcs` in `funcs[0]()`). It relies on the type
// checker's Instances set, which records exactly those generic-instantiation
// identifiers.
func (ctx *parseContext) isGenericInstantiation(x ast.Expr) bool {
	id := instanceIdent(x)
	if id == nil {
		return false
	}
	_, ok := ctx.typeInfo.Instances[id]
	return ok
}

// instanceIdent returns the identifier that types.Info.Instances would key on
// for a generic-instantiation operand: the identifier itself for a bare name
// (`Map`), or the selector's field for a qualified name (`pkg.Map`).
func instanceIdent(x ast.Expr) *ast.Ident {
	switch e := x.(type) {
	case *ast.Ident:
		return e
	case *ast.SelectorExpr:
		return e.Sel
	default:
		return nil
	}
}

// mapSelectorExpr maps a selector expression (e.g., pkg.Name).
func (ctx *parseContext) mapSelectorExpr(expr *ast.SelectorExpr) *java.FieldAccess {
	target := ctx.mapExpr(expr.X)

	dotOffset := ctx.findNext('.')
	var dotPrefix java.Space
	if dotOffset >= 0 {
		dotPrefix = ctx.prefix(ctx.file.Pos(dotOffset))
		ctx.skip(1) // "."
	}

	sel := ctx.mapIdent(expr.Sel)

	prefix, target := hoistLeftPrefix(target)
	fa := &java.FieldAccess{
		ID:     uuid.New(),
		Prefix: prefix,
		Target: target,
		Name:   java.LeftPadded[*java.Identifier]{Before: dotPrefix, Element: sel},
	}

	// Type attribution for selector (field access or method access)
	if selection, ok := ctx.typeInfo.Selections[expr]; ok {
		fa.Type = ctx.mapper.mapSelection(selection)
	} else if tv, ok := ctx.typeInfo.Types[expr]; ok {
		// Qualified identifier (e.g., pkg.ExportedName) — not a selection
		fa.Type = ctx.mapper.mapType(tv.Type)
	}

	return fa
}

// mapUnaryExpr maps a unary expression.
func (ctx *parseContext) mapUnaryExpr(expr *ast.UnaryExpr) java.Expression {
	prefix := ctx.prefix(expr.OpPos)
	ctx.skip(len(expr.Op.String()))
	operand := ctx.mapExpr(expr.X)

	// `~x` is only meaningful in a constraint, but go/parser accepts it anywhere,
	// and J.Unary.Type cannot tell it from `^x`.
	if expr.Op == token.TILDE {
		return &golang.UnderlyingType{ID: uuid.New(), Prefix: prefix, Element: operand}
	}

	// Go-specific operators (&, *, <-) have no J.Unary.Type equivalent, so they
	// map to golang.Unary; the rest stay as java.Unary so recipes can treat them
	// uniformly with other languages.
	switch expr.Op {
	case token.MUL:
		return &golang.Unary{
			ID:         uuid.New(),
			Prefix:     prefix,
			Operator:   java.LeftPadded[golang.UnaryOperator]{Element: golang.Indirection},
			Expression: operand,
			Type:       ctx.valueTypeOf(expr),
		}
	case token.AND:
		return &golang.Unary{
			ID:         uuid.New(),
			Prefix:     prefix,
			Operator:   java.LeftPadded[golang.UnaryOperator]{Element: golang.AddressOf},
			Expression: operand,
			Type:       ctx.valueTypeOf(expr),
		}
	case token.ARROW:
		return &golang.Unary{
			ID:         uuid.New(),
			Prefix:     prefix,
			Operator:   java.LeftPadded[golang.UnaryOperator]{Element: golang.Receive},
			Expression: operand,
			Type:       ctx.valueTypeOf(expr),
		}
	}

	var op java.UnaryOperator
	switch expr.Op {
	case token.SUB:
		op = java.Negate
	case token.NOT:
		op = java.Not
	case token.XOR:
		op = java.BitwiseNot
	case token.ADD:
		op = java.Positive
	}

	return &java.Unary{
		ID:       uuid.New(),
		Prefix:   prefix,
		Operator: java.LeftPadded[java.UnaryOperator]{Element: op},
		Operand:  operand,
		Type:     ctx.valueTypeOf(expr),
	}
}

// mapCompositeLit maps a composite literal (e.g., Type{elem1, elem2}).
func (ctx *parseContext) mapCompositeLit(expr *ast.CompositeLit) java.Expression {
	var typeExpr java.Expression
	var prefix java.Space
	if expr.Type != nil {
		typeExpr = ctx.mapTypeExpr(expr.Type)
		// Hoist the leading whitespace off the type onto the composite so it
		// stays attached to the outermost element.
		prefix, typeExpr = hoistLeftPrefix(typeExpr)
	}
	lbracePrefix := ctx.prefix(expr.Lbrace)
	ctx.skip(1) // "{"
	if expr.Type == nil {
		// Nothing precedes `{`, so that whitespace is the composite's own.
		prefix, lbracePrefix = lbracePrefix, java.EmptySpace
	}

	var elements []java.RightPadded[java.Expression]
	for i, elt := range expr.Elts {
		mapped := ctx.mapExpr(elt)
		var after java.Space
		if i < len(expr.Elts)-1 {
			commaOffset := ctx.findNext(',')
			if commaOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(commaOffset))
				ctx.skip(1) // ","
			}
		}
		elements = append(elements, java.RightPadded[java.Expression]{Element: mapped, After: after})
	}

	// Check for trailing comma before closing brace
	var compMarkers java.Markers
	if len(elements) > 0 {
		trailingCommaOff := ctx.findNextBefore(',', ctx.boundaryAt(expr.Rbrace))
		if trailingCommaOff >= 0 {
			commaBefore := ctx.prefix(ctx.file.Pos(trailingCommaOff))
			ctx.skip(1) // ","
			commaAfter := ctx.prefix(expr.Rbrace)
			ctx.skip(1) // "}"
			compMarkers = java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
				Ident:  uuid.New(),
				Before: commaBefore,
				After:  commaAfter,
			}})
		} else {
			rbracePrefix := ctx.prefix(expr.Rbrace)
			ctx.skip(1) // "}"
			elements[len(elements)-1].After = rbracePrefix
		}
	} else {
		closePrefix := ctx.prefix(expr.Rbrace)
		ctx.skip(1) // "}"
		if !closePrefix.IsEmpty() {
			elements = append(elements, java.RightPadded[java.Expression]{
				Element: &java.Empty{ID: uuid.New()},
				After:   closePrefix,
			})
		}
	}

	comp := &golang.Composite{
		ID:       uuid.New(),
		Prefix:   prefix,
		Markers:  compMarkers,
		TypeExpr: typeExpr,
		Elements: java.Container[java.Expression]{Before: lbracePrefix, Elements: elements},
	}
	// The literal's own type, which an elided inner literal (`[]T{{...}}`)
	// has no type expression to state.
	comp.Type = ctx.valueTypeOf(expr)
	return comp
}

// mapParenExpr maps a parenthesized expression.
func (ctx *parseContext) mapParenExpr(expr *ast.ParenExpr) java.Expression {
	prefix := ctx.prefix(expr.Lparen)
	ctx.skip(1) // "("
	inner := ctx.mapExpr(expr.X)
	closePrefix := ctx.prefix(expr.Rparen)
	ctx.skip(1) // ")"

	return &java.Parentheses{
		ID:     uuid.New(),
		Prefix: prefix,
		Tree:   java.RightPadded[java.Expression]{Element: inner, After: closePrefix},
	}
}

// mapStarExpr maps a star expression in value context as a pointer dereference
// (`*p`). Go's `*` has no J.Unary.Type equivalent, so it maps to golang.Unary.
func (ctx *parseContext) mapStarExpr(expr *ast.StarExpr) java.Expression {
	prefix := ctx.prefix(expr.Star)
	ctx.skip(1) // "*"
	operand := ctx.mapExpr(expr.X)

	return &golang.Unary{
		ID:         uuid.New(),
		Prefix:     prefix,
		Operator:   java.LeftPadded[golang.UnaryOperator]{Element: golang.Indirection},
		Expression: operand,
		Type:       ctx.valueTypeOf(expr),
	}
}

// mapPointerType maps a star expression in a type context as a pointer type.
func (ctx *parseContext) mapPointerType(expr *ast.StarExpr) java.Expression {
	prefix := ctx.prefix(expr.Star)
	ctx.skip(1) // "*"
	elem := ctx.mapTypeExpr(expr.X)

	return &golang.PointerType{
		ID:     uuid.New(),
		Prefix: prefix,
		Elem:   elem,
		Type:   ctx.valueTypeOf(expr),
	}
}

// mapTypeExpr maps an expression that is known to be in a type position.
// It delegates to mapExpr but overrides the spellings a type reads differently
// from an expression: ParenExpr, StarExpr and IndexExpr.
func (ctx *parseContext) mapTypeExpr(expr ast.Expr) java.Expression {
	switch e := expr.(type) {
	case *ast.ParenExpr:
		return ctx.mapParenthesizedType(e)
	case *ast.StarExpr:
		return ctx.mapPointerType(e)
	case *ast.IndexExpr:
		return ctx.mapParameterizedType(e)
	case *ast.IndexListExpr:
		return ctx.mapParameterizedTypeMulti(e)
	case *ast.BinaryExpr:
		// A `|` in a type position is a type-set union constraint
		// (e.g. `~int | ~int8`), not a bitwise-or value expression.
		if e.Op == token.OR {
			return ctx.mapUnionType(e)
		}
		return ctx.mapExpr(expr)
	case *ast.UnaryExpr:
		// `~T` is an approximation element; `~` only ever appears in a
		// type-constraint position in Go.
		if e.Op == token.TILDE {
			return ctx.mapUnderlyingType(e)
		}
		return ctx.mapExpr(expr)
	default:
		return ctx.mapExpr(expr)
	}
}

func (ctx *parseContext) mapParenthesizedType(expr *ast.ParenExpr) *java.ParenthesizedTypeTree {
	prefix := ctx.prefix(expr.Lparen)
	ctx.skip(1) // "("
	inner := ctx.mapTypeExpr(expr.X)
	after := ctx.prefix(expr.Rparen)
	ctx.skip(1) // ")"

	return &java.ParenthesizedTypeTree{
		ID:     uuid.New(),
		Prefix: prefix,
		Type: &java.Parentheses{
			ID:   uuid.New(),
			Tree: java.RightPadded[java.Expression]{Element: inner, After: after},
		},
	}
}

// mapUnionType maps a type-set union constraint such as `~int | ~int8 | ~int16`
// to a golang.Union. Go parses `a | b | c` as a left-associative tree
// `((a | b) | c)`; this flattens it into source-ordered terms, recording
// the space before each `|` as the preceding term's After.
func (ctx *parseContext) mapUnionType(expr *ast.BinaryExpr) *golang.Union {
	var terms []java.RightPadded[java.Expression]
	ctx.appendUnionTerms(expr, &terms)
	var prefix java.Space
	if len(terms) > 0 {
		prefix, terms[0].Element = hoistLeftPrefix(terms[0].Element)
	}
	return &golang.Union{ID: uuid.New(), Prefix: prefix, Types: terms, Type: ctx.valueTypeOf(expr)}
}

func (ctx *parseContext) appendUnionTerms(expr ast.Expr, terms *[]java.RightPadded[java.Expression]) {
	if be, ok := expr.(*ast.BinaryExpr); ok && be.Op == token.OR {
		ctx.appendUnionTerms(be.X, terms)
		// Space before this `|` belongs to the preceding term's After.
		opPrefix := ctx.prefix(be.OpPos)
		ctx.skip(1) // "|"
		(*terms)[len(*terms)-1].After = opPrefix
		*terms = append(*terms, java.RightPadded[java.Expression]{Element: ctx.mapTypeExpr(be.Y)})
		return
	}
	*terms = append(*terms, java.RightPadded[java.Expression]{Element: ctx.mapTypeExpr(expr)})
}

// mapUnderlyingType maps an approximation element `~T` to a
// golang.UnderlyingType. The space before `~` is the node's Prefix; any
// space between `~` and the type is carried by the element's own Prefix.
func (ctx *parseContext) mapUnderlyingType(expr *ast.UnaryExpr) *golang.UnderlyingType {
	prefix := ctx.prefix(expr.OpPos)
	ctx.skip(1) // "~"
	return &golang.UnderlyingType{
		ID:      uuid.New(),
		Prefix:  prefix,
		Element: ctx.mapTypeExpr(expr.X),
	}
}

// mapArrayType maps an array/slice type expression like `[]string` or `[5]int`.
func (ctx *parseContext) mapArrayType(expr *ast.ArrayType) java.Expression {
	prefix := ctx.prefix(expr.Lbrack)
	ctx.skip(1) // "["

	var length java.Expression
	if expr.Len != nil {
		length = ctx.mapExpr(expr.Len)
	}

	// Find the `]`
	var closePrefix java.Space
	rbrackOff := ctx.findNext(']')
	if rbrackOff >= 0 {
		closePrefix = ctx.prefix(ctx.file.Pos(rbrackOff))
		ctx.skip(1) // "]"
	}

	elt := ctx.mapTypeExpr(expr.Elt)

	// Fixed-size arrays `[N]T` carry an inline length expression that
	// java.ArrayType (mirroring J.ArrayType) cannot hold; use golang.ArrayType.
	// Slices `[]T` have no length and map to java.ArrayType.
	if length != nil {
		return &golang.ArrayType{
			ID:          uuid.New(),
			Prefix:      prefix,
			Length:      java.RightPadded[java.Expression]{Element: length, After: closePrefix},
			ElementType: elt,
			Type:        ctx.valueTypeOf(expr),
		}
	}

	at := &java.ArrayType{
		ID:          uuid.New(),
		Prefix:      prefix,
		Dimension:   java.LeftPadded[java.Space]{Element: closePrefix},
		ElementType: elt,
	}
	at.Type = ctx.valueTypeOf(expr)
	return at
}

// mapParameterizedType maps a single-type-arg generic instantiation in a type position,
// e.g. `JSONArray[string]`, producing a J.ParameterizedType.
func (ctx *parseContext) mapParameterizedType(expr *ast.IndexExpr) java.Expression {
	target := ctx.mapExpr(expr.X)
	prefix, target := hoistLeftPrefix(target)
	return &java.ParameterizedType{
		ID:             uuid.New(),
		Prefix:         prefix,
		Clazz:          target,
		TypeParameters: ctx.mapTypeArgsSingle(expr),
		Type:           ctx.valueTypeOf(expr),
	}
}

// mapTypeArgsSingle consumes the `[T]` of a single-type-arg generic
// instantiation and returns the type-argument container. The caller must have
// already consumed everything up to (but not including) the `[`.
func (ctx *parseContext) mapTypeArgsSingle(expr *ast.IndexExpr) *java.Container[java.Expression] {
	lbrackPrefix := ctx.prefix(expr.Lbrack)
	ctx.skip(1) // "["
	elements := []java.RightPadded[java.Expression]{{Element: ctx.mapTypeExpr(expr.Index)}}
	markers := ctx.closeTypeArgs(elements, expr.Rbrack)
	return &java.Container[java.Expression]{
		Before:   lbrackPrefix,
		Elements: elements,
		Markers:  markers,
	}
}

// closeTypeArgs consumes a type argument list's `]`, claiming a trailing
// comma into a marker so it does not end up in the whitespace before the
// bracket.
func (ctx *parseContext) closeTypeArgs(elements []java.RightPadded[java.Expression], rbrack token.Pos) java.Markers {
	if commaOff := ctx.findNextBefore(',', ctx.file.Offset(rbrack)); commaOff >= 0 {
		before := ctx.prefix(ctx.file.Pos(commaOff))
		ctx.skip(1) // ","
		after := ctx.prefix(rbrack)
		ctx.skip(1) // "]"
		return java.MakeMarkers(uuid.New(), []java.Marker{golang.TrailingComma{
			Ident:  uuid.New(),
			Before: before,
			After:  after,
		}})
	}
	elements[len(elements)-1].After = ctx.prefix(rbrack)
	ctx.skip(1) // "]"
	return java.EmptyMarkers
}

// mapParameterizedTypeMulti maps a multi-type-arg generic instantiation in a type position,
// e.g. `Store[string, any]`, producing a J.ParameterizedType.
func (ctx *parseContext) mapParameterizedTypeMulti(expr *ast.IndexListExpr) java.Expression {
	target := ctx.mapExpr(expr.X)
	prefix, target := hoistLeftPrefix(target)
	return &java.ParameterizedType{
		ID:             uuid.New(),
		Prefix:         prefix,
		Clazz:          target,
		TypeParameters: ctx.mapTypeArgsMulti(expr),
		Type:           ctx.valueTypeOf(expr),
	}
}

// mapTypeArgsMulti consumes the `[T, U, ...]` of a multi-type-arg generic
// instantiation and returns the type-argument container. The caller must have
// already consumed everything up to (but not including) the `[`.
func (ctx *parseContext) mapTypeArgsMulti(expr *ast.IndexListExpr) *java.Container[java.Expression] {
	lbrackPrefix := ctx.prefix(expr.Lbrack)
	ctx.skip(1) // "["

	var elements []java.RightPadded[java.Expression]
	for i, idx := range expr.Indices {
		mapped := ctx.mapTypeExpr(idx)
		var after java.Space
		if i < len(expr.Indices)-1 {
			commaOffset := ctx.findNext(',')
			if commaOffset >= 0 {
				after = ctx.prefix(ctx.file.Pos(commaOffset))
				ctx.skip(1) // ","
			}
		}
		elements = append(elements, java.RightPadded[java.Expression]{Element: mapped, After: after})
	}
	markers := ctx.closeTypeArgs(elements, expr.Rbrack)

	return &java.Container[java.Expression]{
		Before:   lbrackPrefix,
		Elements: elements,
		Markers:  markers,
	}
}

// mapIndexExpr maps an index expression like `a[i]` or `m[key]`.
func (ctx *parseContext) mapIndexExpr(expr *ast.IndexExpr) java.Expression {
	target := ctx.mapExpr(expr.X)
	prefix, target := hoistLeftPrefix(target)
	if ctx.isGenericInstantiation(expr.X) {
		return &golang.IndexList{
			ID:      uuid.New(),
			Prefix:  prefix,
			Target:  target,
			Indices: *ctx.mapTypeArgsSingle(expr),
			Type:    ctx.valueTypeOf(expr),
		}
	}
	lbrackPrefix := ctx.prefix(expr.Lbrack)
	ctx.skip(1) // "["
	index := ctx.mapExpr(expr.Index)
	rbrackPrefix := ctx.prefix(expr.Rbrack)
	ctx.skip(1) // "]"

	return &java.ArrayAccess{
		ID:      uuid.New(),
		Prefix:  prefix,
		Indexed: target,
		Dimension: &java.ArrayDimension{
			ID:     uuid.New(),
			Prefix: lbrackPrefix,
			Index:  java.RightPadded[java.Expression]{Element: index, After: rbrackPrefix},
		},
		Type: ctx.valueTypeOf(expr),
	}
}

// valueTypeOf is the type an expression evaluates to. A comma-ok map index is
// typed `(V, ok)`, of which only V is the expression's value.
func (ctx *parseContext) valueTypeOf(expr ast.Expr) java.JavaType {
	tv, ok := ctx.typeInfo.Types[expr]
	if !ok {
		return nil
	}
	t := tv.Type
	if tuple, ok := t.(*types.Tuple); ok && tuple.Len() > 0 {
		t = tuple.At(0).Type()
	}
	return ctx.mapper.mapType(t)
}

// resultsType reads a result list's types off the syntax. A field declaring
// several names contributes one result per name, the way go/types counts them.
// A tuple naming one member it could not resolve would read as a type while
// carrying a hole, so an unattributed member leaves the whole list unattributed.
func (ctx *parseContext) resultsType(results *ast.FieldList) java.JavaType {
	var types []java.JavaType
	for _, field := range results.List {
		n := len(field.Names)
		if n == 0 {
			n = 1
		}
		for i := 0; i < n; i++ {
			t := ctx.valueTypeOf(field.Type)
			if t == nil {
				return nil
			}
			types = append(types, t)
		}
	}
	return ctx.mapper.tupleType(types)
}

// mapIndexListExpr maps a multi-index expression like `Map[int, string]` (generic instantiation).
func (ctx *parseContext) mapIndexListExpr(expr *ast.IndexListExpr) java.Expression {
	target := ctx.mapExpr(expr.X)
	prefix, target := hoistLeftPrefix(target)
	return &golang.IndexList{
		ID:      uuid.New(),
		Prefix:  prefix,
		Target:  target,
		Indices: *ctx.mapTypeArgsMulti(expr),
		Type:    ctx.valueTypeOf(expr),
	}
}

// mapTypeAssertExpr maps a type assertion `x.(T)`.
func (ctx *parseContext) mapTypeAssertExpr(expr *ast.TypeAssertExpr) java.Expression {
	x := ctx.mapExpr(expr.X)
	// The whitespace before the whole expression is read onto x; hoist it onto
	// the TypeCast so it stays attached to the outermost element.
	prefix, x := hoistLeftPrefix(x)
	// dot before (
	dotOff := ctx.findNext('.')
	var dotPrefix java.Space
	if dotOff >= 0 {
		dotPrefix = ctx.prefix(ctx.file.Pos(dotOff))
		ctx.skip(1) // "."
	}
	lparenPrefix := ctx.prefix(expr.Lparen)
	ctx.skip(1) // "("

	var typeExpr java.Expression
	if expr.Type != nil {
		typeExpr = ctx.mapTypeExpr(expr.Type)
	} else {
		// type switch: x.(type). The AST has no position for the keyword.
		var typePrefix java.Space
		if typeOff := ctx.nextTokenOffset(); typeOff >= 0 {
			typePrefix = ctx.prefix(ctx.file.Pos(typeOff))
		}
		ctx.skip(len("type"))
		typeExpr = &java.Identifier{ID: uuid.New(), Prefix: typePrefix, Name: "type"}
	}

	rparenPrefix := ctx.prefix(expr.Rparen)
	ctx.skip(1) // ")"

	clazz := &java.ControlParentheses{
		ID:     uuid.New(),
		Prefix: lparenPrefix,
		Tree:   java.RightPadded[java.Expression]{Element: typeExpr, After: rparenPrefix},
	}

	ta := &golang.TypeAssertion{
		ID:           uuid.New(),
		Prefix:       prefix,
		Left:         java.RightPadded[java.Expression]{Element: x, After: dotPrefix},
		AssertedType: clazz,
	}
	// In the comma-ok form the checker records `(T, bool)`; valueTypeOf takes
	// the T the assertion evaluates to either way.
	ta.Type = ctx.valueTypeOf(expr)
	return ta
}

// mapFuncLit maps a function literal (closure).
func (ctx *parseContext) mapFuncLit(expr *ast.FuncLit) java.Expression {
	prefix := ctx.prefixAndSkip(expr.Type.Func, len("func"))

	// A literal has no name to look up, so its signature comes from the
	// expression rather than from Defs.
	var methodType *java.JavaTypeMethod
	if tv, ok := ctx.typeInfo.Types[expr]; ok {
		if sig, ok := tv.Type.(*types.Signature); ok {
			methodType = ctx.mapper.mapSignature(sig, "", nil)
		}
	}
	defer ctx.enterMethod(methodType)()

	params := ctx.mapFieldListAsParams(expr.Type.Params)
	returnType := ctx.mapReturnType(expr.Type.Results)
	body := ctx.mapBlockStmt(expr.Body)

	md := &java.MethodDeclaration{
		ID:         uuid.New(),
		Name:       &java.Identifier{ID: uuid.New(), Name: ""},
		MethodType: methodType,
		Parameters: params,
		ReturnType: returnType,
		Body:       body,
	}
	// Wrap in StatementExpression so the MethodDeclaration (a Statement) can
	// appear in expression contexts like return statements, assignments, and
	// call arguments.
	return &golang.StatementExpression{
		ID:        uuid.New(),
		Prefix:    prefix,
		Statement: md,
	}
}

// mapKeyValueExpr maps a key:value expression in composite literals.
func (ctx *parseContext) mapKeyValueExpr(expr *ast.KeyValueExpr) java.Expression {
	key := ctx.mapExpr(expr.Key)
	// The whitespace before the entry is read onto the key; hoist it onto the
	// KeyValue so it stays attached to the outermost element.
	prefix, key := hoistLeftPrefix(key)
	colonPrefix := ctx.prefix(expr.Colon)
	ctx.skip(1) // ":"
	value := ctx.mapExpr(expr.Value)
	return &golang.KeyValue{
		ID:     uuid.New(),
		Prefix: prefix,
		Key:    key,
		Value:  java.LeftPadded[java.Expression]{Before: colonPrefix, Element: value},
		Type:   ctx.valueTypeOf(expr.Value),
	}
}

// mapSliceExpr maps a slice expression like `a[low:high]` or `a[low:high:max]`.
func (ctx *parseContext) mapSliceExpr(expr *ast.SliceExpr) java.Expression {
	target := ctx.mapExpr(expr.X)
	prefix, target := hoistLeftPrefix(target)
	lbrackPrefix := ctx.prefix(expr.Lbrack)
	ctx.skip(1) // "["

	var low java.Expression
	if expr.Low != nil {
		low = ctx.mapExpr(expr.Low)
	} else {
		low = &java.Empty{ID: uuid.New()}
	}

	colon1Off := ctx.findNext(':')
	var colon1Prefix java.Space
	if colon1Off >= 0 {
		colon1Prefix = ctx.prefix(ctx.file.Pos(colon1Off))
		ctx.skip(1)
	}

	var high java.Expression
	if expr.High != nil {
		high = ctx.mapExpr(expr.High)
	} else {
		high = &java.Empty{ID: uuid.New()}
	}

	var max java.Expression
	var colon2Prefix java.Space
	if expr.Slice3 {
		colon2Off := ctx.findNext(':')
		if colon2Off >= 0 {
			colon2Prefix = ctx.prefix(ctx.file.Pos(colon2Off))
			ctx.skip(1)
		}
		if expr.Max != nil {
			max = ctx.mapExpr(expr.Max)
		} else {
			max = &java.Empty{ID: uuid.New()}
		}
	}

	rbrackPrefix := ctx.prefix(expr.Rbrack)
	ctx.skip(1) // "]"

	return &golang.Slice{
		ID:           uuid.New(),
		Prefix:       prefix,
		Indexed:      target,
		OpenBracket:  lbrackPrefix,
		Low:          java.RightPadded[java.Expression]{Element: low, After: colon1Prefix},
		High:         java.RightPadded[java.Expression]{Element: high, After: colon2Prefix},
		Max:          max,
		CloseBracket: rbrackPrefix,
		Type:         ctx.valueTypeOf(expr),
	}
}

// mapMapType maps a map type expression like `map[K]V`.
func (ctx *parseContext) mapMapType(expr *ast.MapType) java.Expression {
	prefix := ctx.prefixAndSkip(expr.Map, len("map"))
	lbrackOff := ctx.findNext('[')
	var lbrackPrefix java.Space
	if lbrackOff >= 0 {
		lbrackPrefix = ctx.prefix(ctx.file.Pos(lbrackOff))
		ctx.skip(1) // "["
	} else {
		ctx.skip(1) // "["
	}
	key := ctx.mapTypeExpr(expr.Key)
	rbrackOff := ctx.findNext(']')
	var rbrackPrefix java.Space
	if rbrackOff >= 0 {
		rbrackPrefix = ctx.prefix(ctx.file.Pos(rbrackOff))
		ctx.skip(1)
	}
	value := ctx.mapTypeExpr(expr.Value)

	return &golang.MapType{
		ID:          uuid.New(),
		Prefix:      prefix,
		OpenBracket: lbrackPrefix,
		Key:         java.RightPadded[java.Expression]{Element: key, After: rbrackPrefix},
		Value:       value,
		Type:        ctx.valueTypeOf(expr),
	}
}

// mapChanType maps a channel type expression.
func (ctx *parseContext) mapChanType(expr *ast.ChanType) java.Expression {
	prefix := ctx.prefix(expr.Begin)
	var markers java.Markers

	var dir golang.ChanDir
	switch expr.Dir {
	case ast.SEND:
		dir = golang.ChanSendOnly
		ctx.skip(len("chan"))
		arrowOff := ctx.findNext('<')
		var dirMarkerBefore java.Space
		if arrowOff >= 0 {
			dirMarkerBefore = ctx.prefix(ctx.file.Pos(arrowOff))
			ctx.cursor = arrowOff
		}
		ctx.skip(2) // "<-"
		if !dirMarkerBefore.IsEmpty() {
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.ChanDirMarker{
				Ident:  uuid.New(),
				Before: dirMarkerBefore,
			}})
		}
	case ast.RECV:
		dir = golang.ChanRecvOnly
		ctx.skip(2) // "<-"
		chanOff := ctx.findNext('c')
		var dirMarkerBefore java.Space
		if chanOff >= 0 && chanOff+4 <= len(ctx.src) && string(ctx.src[chanOff:chanOff+4]) == "chan" {
			dirMarkerBefore = ctx.prefix(ctx.file.Pos(chanOff))
			ctx.cursor = chanOff
		}
		ctx.skip(len("chan"))
		if !dirMarkerBefore.IsEmpty() {
			markers = java.MakeMarkers(uuid.New(), []java.Marker{golang.ChanDirMarker{
				Ident:  uuid.New(),
				Before: dirMarkerBefore,
			}})
		}
	default:
		dir = golang.ChanBidi
		ctx.skip(len("chan"))
	}

	value := ctx.mapTypeExpr(expr.Value)
	return &golang.Channel{
		ID:      uuid.New(),
		Prefix:  prefix,
		Markers: markers,
		Dir:     dir,
		Value:   value,
		Type:    ctx.valueTypeOf(expr),
	}
}

// mapFuncType maps a function type expression like `func(int) string`.
func (ctx *parseContext) mapFuncType(expr *ast.FuncType) java.Expression {
	prefix := ctx.prefixAndSkip(expr.Func, len("func"))
	params := ctx.mapFieldListAsParams(expr.Params)
	returnType := ctx.mapReturnType(expr.Results)

	return &golang.FuncType{
		ID:         uuid.New(),
		Prefix:     prefix,
		Parameters: params,
		ReturnType: returnType,
		Type:       ctx.valueTypeOf(expr),
	}
}

// mapInterfaceType maps an interface type expression: `interface { methods }`.
func (ctx *parseContext) mapInterfaceType(expr *ast.InterfaceType) java.Expression {
	prefix := ctx.prefixAndSkip(expr.Interface, len("interface"))
	body := ctx.mapFieldListAsInterfaceBody(expr.Methods)
	return &golang.InterfaceType{
		ID:     uuid.New(),
		Prefix: prefix,
		Body:   body,
		Type:   ctx.valueTypeOf(expr),
	}
}

// mapStructType maps a struct type expression: `struct { fields }`.
func (ctx *parseContext) mapStructType(expr *ast.StructType) java.Expression {
	prefix := ctx.prefixAndSkip(expr.Struct, len("struct"))
	body := ctx.mapFieldListAsStructBody(expr.Fields)
	return &golang.StructType{
		ID:     uuid.New(),
		Prefix: prefix,
		Body:   body,
		Type:   ctx.valueTypeOf(expr),
	}
}

// mapFieldListAsStructBody maps a struct's field list to a Block.
// Each field becomes a VariableDeclarations statement.
func (ctx *parseContext) mapFieldListAsStructBody(fl *ast.FieldList) *java.Block {
	blockPrefix := ctx.prefix(fl.Opening)
	ctx.skip(1) // "{"

	var stmts []java.RightPadded[java.Statement]
	for i, field := range fl.List {
		if len(field.Names) == 0 {
			// Embedded type (e.g., `io.Reader` in struct)
			typeExpr := ctx.mapTypeExpr(field.Type)
			prefix, typeExpr := hoistLeftPrefix(typeExpr)
			vd := &java.VariableDeclarations{
				ID:       uuid.New(),
				Prefix:   prefix,
				TypeExpr: typeExpr,
				Variables: []java.RightPadded[*java.VariableDeclarator]{
					{Element: &java.VariableDeclarator{ID: uuid.New(), Name: &java.Identifier{ID: uuid.New()}}},
				},
			}
			// Map struct tag if present
			if field.Tag != nil {
				ctx.mapStructTag(vd, field.Tag)
			}
			stmts = append(stmts, ctx.terminate(vd, fl, i))
		} else {
			// Named field(s): `X int` or `X, Y int`
			var vars []java.RightPadded[*java.VariableDeclarator]
			var vdPrefix java.Space
			for j, fieldName := range field.Names {
				nameIdent := ctx.mapIdent(fieldName)
				if j == 0 {
					vdPrefix, nameIdent = hoistLeftPrefix(nameIdent)
				}
				var nameAfter java.Space
				if j < len(field.Names)-1 {
					commaOffset := ctx.findNext(',')
					if commaOffset >= 0 {
						nameAfter = ctx.prefix(ctx.file.Pos(commaOffset))
						ctx.skip(1) // ","
					}
				}
				vars = append(vars, java.RightPadded[*java.VariableDeclarator]{
					Element: &java.VariableDeclarator{ID: uuid.New(), Name: nameIdent},
					After:   nameAfter,
				})
			}
			typeExpr := ctx.mapTypeExpr(field.Type)
			vd := &java.VariableDeclarations{
				ID:        uuid.New(),
				Prefix:    vdPrefix,
				TypeExpr:  typeExpr,
				Variables: vars,
			}
			// Map struct tag if present
			if field.Tag != nil {
				ctx.mapStructTag(vd, field.Tag)
			}
			stmts = append(stmts, ctx.terminate(vd, fl, i))
		}
	}

	end := ctx.prefix(fl.Closing)
	ctx.skip(1) // "}"

	return &java.Block{ID: uuid.New(), Prefix: blockPrefix, Statements: stmts, End: end}
}

// mapStructTag parses a struct field tag literal into a sequence of
// Annotations — one per `key:"value"` pair — and attaches them to
// vd.LeadingAnnotations.
//
// Mirrors `reflect.StructTag.Lookup` parsing semantics: leading spaces
// between pairs are skipped (any number), keys run up to a colon,
// values are double-quoted strings respecting Go escape sequences.
//
// Whitespace policy (Option 1, lossy on non-canonical input):
//   - The space between the field type and the opening backtick goes
//     onto the first annotation's Prefix.
//   - Whitespace between two `key:"value"` pairs goes onto the next
//     annotation's Prefix.
//   - Whitespace IMMEDIATELY inside the backticks (e.g.,
//     `  json:"x"  `) is dropped — gofmt produces zero inner padding,
//     so this only affects hand-typed weird input. Roundtrip on
//     gofmt'd input is exact.
func (ctx *parseContext) mapStructTag(vd *java.VariableDeclarations, tag *ast.BasicLit) {
	outerPrefix := ctx.prefix(tag.Pos())
	// A raw string's carriage returns are absent from tag.Value, and
	// BasicLit.End() derives from that value in some Go releases, so the
	// literal's extent is found by scanning for its closing delimiter.
	src := ctx.literalSource(tag.Pos())
	ctx.skip(len(src))

	// A raw string carries its content verbatim; an interpreted one needs
	// its escapes resolved so `"json:\"a\""` yields the same pairs as
	// the raw spelling.
	raw := src
	if len(raw) >= 2 && raw[0] == '`' {
		raw = raw[1 : len(raw)-1]
	} else {
		unquoted, err := strconv.Unquote(raw)
		if err != nil {
			// Unreachable: go/parser rejects a literal Unquote cannot
			// read. Stripping keeps the printer from writing the
			// delimiters twice if it ever is reached.
			unquoted = strings.Trim(raw, `"`)
		}
		raw = unquoted
		vd.Markers = java.AddMarker(vd.Markers, golang.StructTagQuote{
			Ident: uuid.New(), Quote: `"`, Value: unquoted, ValueSource: src,
		})
	}

	// Anything the scan could not read as a pair is source all the same;
	// only whitespace has a slot on the last value, so a tag with other
	// leftovers is kept whole instead of decomposed.
	pairs, rest := parseStructTagPairs(raw)
	if len(pairs) == 0 || strings.TrimSpace(rest) != "" {
		// The text is still source even when no pair reads out of it.
		vd.LeadingAnnotations = []*java.Annotation{{
			ID:             uuid.New(),
			Prefix:         outerPrefix,
			AnnotationType: &java.Identifier{ID: uuid.New(), Name: raw},
		}}
		return
	}

	annotations := make([]*java.Annotation, len(pairs))
	for i, p := range pairs {
		// The first pair's Prefix is the space outside the delimiter, so
		// its own padding — which is inside — rides the key instead.
		annPrefix := java.MakeSpace(nil, p.PrefixWS)
		var keyPrefix java.Space
		if i == 0 {
			annPrefix, keyPrefix = outerPrefix, java.MakeSpace(nil, p.PrefixWS)
		}
		annotations[i] = &java.Annotation{
			ID:     uuid.New(),
			Prefix: annPrefix,
			AnnotationType: &java.Identifier{
				ID:     uuid.New(),
				Prefix: keyPrefix,
				Name:   p.Key,
			},
			Arguments: &java.Container[java.Expression]{
				Elements: []java.RightPadded[java.Expression]{
					{Element: &java.Literal{
						ID:     uuid.New(),
						Source: p.QuotedValue,
						Value:  p.UnquotedValue,
					}},
				},
			},
		}
	}
	last := annotations[len(annotations)-1].Arguments.Elements
	last[len(last)-1].After = java.MakeSpace(nil, rest)
	vd.LeadingAnnotations = annotations
}

// extractDirectives splits a Space's leading line-comments into Annotation
// nodes when they match Go directive syntax (`//go:NAME [args]`,
// `//lint:NAME [args]`). The returned residual Space holds whatever
// wasn't extracted: the whitespace after the last extracted directive,
// plus any comments past the first non-directive (or block-comment).
//
// Used by the parser at top-level decl entry points (func, type,
// var/const) to populate `LeadingAnnotations` and shrink the decl's
// own Prefix to the whitespace between last directive and keyword.
func extractDirectives(s java.Space) (anns []*java.Annotation, residual java.Space) {
	if len(s.Comments()) == 0 {
		return nil, s
	}
	pendingPrefixWS := s.Whitespace()
	i := 0
	comments := s.Comments()
	for i < len(comments) {
		c := comments[i]
		if c.Multiline {
			break
		}
		name, sep, args, ok := parseDirective(c.Text)
		if !ok {
			break
		}
		anns = append(anns, buildDirectiveAnnotation(name, sep, args, java.MakeSpace(nil, pendingPrefixWS)))
		pendingPrefixWS = c.Suffix
		i++
	}
	if len(anns) == 0 {
		return nil, s
	}
	residual = java.MakeSpace(comments[i:], pendingPrefixWS)
	return anns, residual
}

// parseDirective tries to parse a `//PREFIX:NAME [ARGS]` line into
// (name, sep, args, ok). The full directive name returned is
// `PREFIX:NAME` — preserved exactly as authors write it
// (`go:noinline`, `lint:ignore`). `sep` is the whitespace between name
// and args, which authors do not always write as one space.
//
// Recognized prefixes: `go`, `lint`. (Other vendor-specific prefixes
// like `nolint` aren't of the form `PREFIX:NAME` and are left as
// regular comments.)
func parseDirective(text string) (name, sep, args string, ok bool) {
	inner := text
	colonIdx := strings.Index(inner, ":")
	if colonIdx <= 0 {
		return "", "", "", false
	}
	prefix := inner[:colonIdx]
	if !isDirectivePrefix(prefix) {
		return "", "", "", false
	}
	rest := inner[colonIdx+1:]
	spaceIdx := strings.IndexAny(rest, " \t")
	if spaceIdx < 0 {
		if rest == "" {
			return "", "", "", false
		}
		return prefix + ":" + rest, "", "", true
	}
	dirName := rest[:spaceIdx]
	if dirName == "" {
		return "", "", "", false
	}
	dirArgs := strings.TrimLeft(rest[spaceIdx:], " \t")
	sep = rest[spaceIdx : len(rest)-len(dirArgs)]
	return prefix + ":" + dirName, sep, dirArgs, true
}

func isDirectivePrefix(p string) bool {
	switch p {
	case "go", "lint":
		return true
	}
	return false
}

func buildDirectiveAnnotation(name, sep, args string, prefix java.Space) *java.Annotation {
	ann := &java.Annotation{
		ID:     uuid.New(),
		Prefix: prefix,
		AnnotationType: &java.Identifier{
			ID:   uuid.New(),
			Name: name,
		},
	}
	// The separator is source even where it runs to the end of the line
	// with no argument behind it.
	if sep != "" || args != "" {
		ann.Arguments = &java.Container[java.Expression]{Before: java.MakeSpace(nil, sep)}
		if args != "" {
			ann.Arguments.Elements = []java.RightPadded[java.Expression]{
				{Element: &java.Literal{
					ID:     uuid.New(),
					Source: args,
					Value:  args,
				}},
			}
		}
	}
	return ann
}

// structTagPair is one parsed `key:"value"` pair from a struct tag.
type structTagPair struct {
	PrefixWS      string // whitespace consumed before this pair (used only for non-first pairs)
	Key           string
	QuotedValue   string // the value source including its surrounding quotes (e.g. `"name"`)
	UnquotedValue string // the value contents after Go-string unquoting
}

// parseStructTagPairs scans a struct tag's contents (without the
// surrounding backticks) into a sequence of `key:"value"` pairs.
// Mirrors `reflect.StructTag.Lookup`'s scanning loop:
//   - Skip ASCII whitespace.
//   - Read key (printable, non-quote, non-colon, non-control).
//   - Expect `:"`, read quoted string respecting `\` escapes.
//
// Returns whatever pairs it parsed up to the first malformed section;
// gofmt'd input is always well-formed but defensive scanning matches
// stdlib behavior.
func parseStructTagPairs(tag string) ([]structTagPair, string) {
	var pairs []structTagPair
	i := 0
	for i < len(tag) {
		// Skip leading whitespace.
		prefStart := i
		for i < len(tag) && (tag[i] == ' ' || tag[i] == '\t' || tag[i] == '\n' || tag[i] == '\r') {
			i++
		}
		prefixWS := tag[prefStart:i]
		if i == len(tag) {
			return pairs, prefixWS
		}
		// Read key.
		keyStart := i
		for i < len(tag) && tag[i] > ' ' && tag[i] != ':' && tag[i] != '"' && tag[i] != 0x7f {
			i++
		}
		if i == keyStart || i+1 >= len(tag) || tag[i] != ':' || tag[i+1] != '"' {
			return pairs, tag[prefStart:]
		}
		key := tag[keyStart:i]
		i++ // skip `:`
		// Read quoted value.
		valueStart := i
		i++ // skip opening `"`
		for i < len(tag) && tag[i] != '"' {
			if tag[i] == '\\' {
				i++
			}
			i++
		}
		if i >= len(tag) {
			return pairs, tag[prefStart:]
		}
		i++ // skip closing `"`
		quotedValue := tag[valueStart:i]
		unquoted, err := strconv.Unquote(quotedValue)
		if err != nil {
			return pairs, tag[prefStart:]
		}
		pairs = append(pairs, structTagPair{
			PrefixWS:      prefixWS,
			Key:           key,
			QuotedValue:   quotedValue,
			UnquotedValue: unquoted,
		})
	}
	return pairs, ""
}

// mapFieldListAsInterfaceBody maps an interface's method list to a Block.
// Each method becomes a MethodDeclaration (no body) or embedded type reference.
func (ctx *parseContext) mapFieldListAsInterfaceBody(fl *ast.FieldList) *java.Block {
	blockPrefix := ctx.prefix(fl.Opening)
	ctx.skip(1) // "{"

	var stmts []java.RightPadded[java.Statement]
	for i, field := range fl.List {
		if len(field.Names) == 0 {
			// Embedded interface type (e.g., `io.Reader`)
			typeExpr := ctx.mapTypeExpr(field.Type)
			prefix, typeExpr := hoistLeftPrefix(typeExpr)
			vd := &java.VariableDeclarations{
				ID:       uuid.New(),
				Prefix:   prefix,
				TypeExpr: typeExpr,
				Variables: []java.RightPadded[*java.VariableDeclarator]{
					{Element: &java.VariableDeclarator{ID: uuid.New(), Name: &java.Identifier{ID: uuid.New()}}},
				},
			}
			stmts = append(stmts, ctx.terminate(vd, fl, i))
		} else {
			// Method signature: `Name(params) returnType`
			name := ctx.mapIdent(field.Names[0])
			namePrefix, name := hoistLeftPrefix(name)
			funcType := field.Type.(*ast.FuncType)
			params := ctx.mapFieldListAsParams(funcType.Params)
			returnType := ctx.mapReturnType(funcType.Results)

			md := &java.MethodDeclaration{
				ID:         uuid.New(),
				Prefix:     namePrefix,
				Name:       name,
				Markers:    java.MakeMarkers(uuid.New(), []java.Marker{golang.InterfaceMethod{Ident: uuid.New()}}),
				Parameters: params,
				ReturnType: returnType,
				// Body is nil — interface method has no body
			}
			stmts = append(stmts, ctx.terminate(md, fl, i))
		}
	}

	end := ctx.prefix(fl.Closing)
	ctx.skip(1) // "}"

	return &java.Block{ID: uuid.New(), Prefix: blockPrefix, Statements: stmts, End: end}
}

// mapEllipsis maps a `...`: a parameter's `...T`, which mapFieldListAsParams
// unwraps into VariableDeclarations.Varargs, and the elided array length of
// `[...]T{...}`, which is the form that survives as a golang.Variadic.
func (ctx *parseContext) mapEllipsis(expr *ast.Ellipsis) java.Expression {
	prefix := ctx.prefix(expr.Ellipsis)
	ctx.skip(3) // "..."
	elt := ctx.mapTypeExpr(expr.Elt)
	return &golang.Variadic{
		ID:      uuid.New(),
		Prefix:  prefix,
		Element: elt,
		Dots:    java.EmptySpace,
		Postfix: false,
		Type:    ctx.valueTypeOf(expr),
	}
}

func (ctx *parseContext) findNextFrom(ch byte, from int) int {
	for i := from; i < len(ctx.src); i++ {
		if ctx.src[i] == ch {
			return i
		}
	}
	return -1
}

func mapBinaryOp(op token.Token) java.BinaryOperator {
	switch op {
	case token.ADD:
		return java.Add
	case token.SUB:
		return java.Subtract
	case token.MUL:
		return java.Multiply
	case token.QUO:
		return java.Divide
	case token.REM:
		return java.Modulo
	case token.EQL:
		return java.Equal
	case token.NEQ:
		return java.NotEqual
	case token.LSS:
		return java.LessThan
	case token.LEQ:
		return java.LessThanOrEqual
	case token.GTR:
		return java.GreaterThan
	case token.GEQ:
		return java.GreaterThanOrEqual
	case token.LAND:
		return java.LogicalAnd
	case token.LOR:
		return java.LogicalOr
	case token.AND:
		return java.BitwiseAnd
	case token.OR:
		return java.BitwiseOr
	case token.XOR:
		return java.BitwiseXor
	case token.SHL:
		return java.LeftShift
	case token.SHR:
		return java.RightShift
	case token.AND_NOT:
		return java.AndNot
	default:
		return java.Add
	}
}

func (ctx *parseContext) findNext(ch byte) int {
	return ctx.findNextBefore(ch, 0)
}

// findNextBefore returns the byte offset of the next occurrence of ch from the
// current cursor, but only if it appears before the `before` byte offset; a
// `before` of 0 means scan to end of src, and a negative one means the bound
// is absent so nothing matches.
//
// The scan steps over Go rune literals ('...'), interpreted string literals
// ("..."), raw string literals (`...`), and `//` / `/* */` comments. Every
// character the parser looks for this way — a `,` between arguments, the `;`
// in a `for` header, the `:` of a label — is syntax, and one written inside a
// comment or a string is text that happens to look like it. A quote,
// backtick or `/` is therefore never found: those open the regions the
// scan steps over.
func (ctx *parseContext) findNextBefore(ch byte, before int) int {
	return ctx.scanCodeBefore(before, func(i int) bool { return ctx.src[i] == ch })
}

// scanCodeBefore returns the first offset from the cursor, and before the
// `before` bound as findNextBefore reads it, at which match holds, stepping
// over rune, string and raw string literals and comments.
func (ctx *parseContext) scanCodeBefore(before int, match func(i int) bool) int {
	if before < 0 {
		return -1
	}
	end := len(ctx.src)
	if before > 0 && before < end {
		end = before
	}
	i := ctx.cursor
	for i < end {
		b := ctx.src[i]
		switch {
		case b == '\'' || b == '"':
			quote := b
			i++
			for i < end {
				c := ctx.src[i]
				if c == '\\' && i+1 < end {
					i += 2
					continue
				}
				i++
				if c == quote {
					break
				}
			}
		case b == '`':
			i++
			for i < end && ctx.src[i] != '`' {
				i++
			}
			if i < end {
				i++
			}
		case b == '/' && i+1 < end && ctx.src[i+1] == '/':
			i += 2
			for i < end && ctx.src[i] != '\n' {
				i++
			}
		case b == '/' && i+1 < end && ctx.src[i+1] == '*':
			i += 2
			for i+1 < end && !(ctx.src[i] == '*' && ctx.src[i+1] == '/') {
				i++
			}
			if i+1 < end {
				i += 2
			}
		default:
			if match(i) {
				return i
			}
			i++
		}
	}
	return -1
}

func (ctx *parseContext) findNextString(s string) int {
	return ctx.scanCodeBefore(0, func(i int) bool {
		return i+len(s) <= len(ctx.src) && string(ctx.src[i:i+len(s)]) == s
	})
}

func (ctx *parseContext) prefixString(pos token.Pos) string {
	if !pos.IsValid() {
		return ""
	}
	targetOffset := ctx.file.Offset(pos)
	if targetOffset <= ctx.cursor || targetOffset > len(ctx.src) {
		return ""
	}
	return strings.TrimRight(string(ctx.src[ctx.cursor:targetOffset]), " \t\n")
}
