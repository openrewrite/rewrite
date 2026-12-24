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
	"go/types"
	"slices"
	"sort"
	"strings"
	"unicode"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

// typeMapper converts go/types.Type to OpenRewrite JavaType equivalents.
// It caches results to avoid creating duplicate type objects.
type typeMapper struct {
	cache map[types.Type]java.JavaType
	// namedCache deduplicates by *types.Named pointer, preventing infinite recursion
	// when types reference each other.
	namedCache map[*types.Named]*java.JavaTypeClass
	// ownPkg, when set (exported-types enumeration only), limits full class bodies
	// to the enumerated modules; foreign named types become FQN-only ShallowClass refs.
	ownPkg func(pkgPath string) bool
	// depth counts nested mapType frames. See maxTypeDepth.
	depth int
	// fieldOwner leads from a struct field back to its declaring type.
	fieldOwner map[*types.Var]java.JavaType
	// The RPC ref table interns by identity, so a type rebuilt at every use is resent at every use.
	packages  map[string]*java.JavaTypeClass
	methods   map[*types.Func]*java.JavaTypeMethod
	variables map[*types.Var]*java.JavaTypeVariable
	constants map[*types.Const]*java.JavaTypeVariable
	// visible, while a package's files are mapped, holds the interfaces that package can see,
	// for mapNamed to record which of them each of the package's own types satisfies.
	visible *visibleInterfaces
	// declaredInterfaces keeps each imported package's interfaces for the next package that imports it.
	declaredInterfaces map[*types.Package][]*types.Named
}

// maxTypeDepth bounds how deep type attribution follows a type into its
// components, so a shape the caches cannot collapse still terminates.
// Real Go nests types nowhere near this deep.
const maxTypeDepth = 64

func newTypeMapper() *typeMapper {
	return &typeMapper{
		cache:      make(map[types.Type]java.JavaType),
		namedCache: make(map[*types.Named]*java.JavaTypeClass),
		fieldOwner: make(map[*types.Var]java.JavaType),
		packages:   make(map[string]*java.JavaTypeClass),
		methods:    make(map[*types.Func]*java.JavaTypeMethod),
		variables:  make(map[*types.Var]*java.JavaTypeVariable),
		constants:  make(map[*types.Const]*java.JavaTypeVariable),

		declaredInterfaces: make(map[*types.Package][]*types.Named),
	}
}

func (m *typeMapper) mapType(t types.Type) (result java.JavaType) {
	if t == nil {
		return nil
	}
	if cached, ok := m.cache[t]; ok {
		return cached
	}
	if m.depth >= maxTypeDepth {
		return java.UnknownType
	}
	m.depth++
	defer func() { m.depth-- }()

	// A type checker that gave up part-way leaves types whose internals
	// trip its own assertions when walked (Named.Underlying on an
	// unresolved cycle, say). Attribution is best-effort, so an
	// unwalkable type degrades to Unknown and its neighbours survive.
	defer func() {
		if r := recover(); r != nil {
			result = java.UnknownType
		}
	}()

	result = m.doMapType(t)
	if result != nil {
		m.cache[t] = result
	}
	return result
}

func (m *typeMapper) doMapType(t types.Type) java.JavaType {
	switch v := t.(type) {
	case *types.Basic:
		return m.mapBasic(v)
	case *types.Alias:
		// Go 1.22+ materializes transparent aliases (including the predeclared `any`); map the target.
		return m.mapType(types.Unalias(v))
	case *types.Named:
		if v.TypeArgs().Len() > 0 {
			return m.mapInstance(v)
		}
		if m.ownPkg != nil {
			if pkg := v.Obj().Pkg(); pkg != nil && !m.ownPkg(pkg.Path()) {
				return m.mapShallow(v)
			}
		}
		return m.mapNamed(v)
	case *types.Pointer:
		// Go pointers are transparent for refactoring — unwrap to pointee type
		return m.mapType(v.Elem())
	case *types.Slice:
		return &java.JavaTypeArray{ElemType: m.mapType(v.Elem())}
	case *types.Array:
		return &java.JavaTypeArray{ElemType: m.mapType(v.Elem())}
	case *types.Map:
		return m.mapMapType(v)
	case *types.Chan:
		return m.mapChanType(v)
	case *types.Signature:
		return m.mapSignature(v, "", nil)
	case *types.Interface:
		return m.mapInterface(v, "")
	case *types.Struct:
		return m.mapStruct(v, "")
	case *types.TypeParam:
		return &java.JavaTypeGenericTypeVariable{
			Name:     v.Obj().Name(),
			Variance: "INVARIANT",
		}
	case *types.Tuple:
		// Tuples are decomposed by callers; should not appear here directly
		return java.UnknownType
	case *types.Union:
		// Union types from type constraints
		var bounds []java.JavaType
		for i := 0; i < v.Len(); i++ {
			bounds = append(bounds, m.mapType(v.Term(i).Type()))
		}
		return &java.JavaTypeIntersection{Bounds: bounds}
	default:
		return java.UnknownType
	}
}

// mapBasic keys a Go basic type on its own Go type name (as with map/chan).
// Java's JavaType.Primitive is a fixed enum of 12 keywords, which cannot hold
// int, int32 and untyped int apart, nor float64 from complex128. `byte` and
// `rune` are Basic instances distinct from `uint8` and `int32`, so the name also
// keeps the spelling the checker resolved.
func (m *typeMapper) mapBasic(b *types.Basic) java.JavaType {
	switch b.Kind() {
	case types.Invalid:
		// A type the checker could not resolve names nothing to key on.
		return java.UnknownType
	case types.UnsafePointer:
		// The only basic type whose Go name ("Pointer") is not how source spells it.
		return &java.JavaTypeClass{FullyQualifiedName: "unsafe.Pointer", Kind: "Class"}
	default:
		return &java.JavaTypeClass{FullyQualifiedName: b.Name(), Kind: "Class"}
	}
}

// literalPrimitive is the JavaType.Primitive keyword a Go basic type's literal
// carries, which is the one slot not keyed on the Go type name. See
// doc/recipe-authoring.md: The names types carry.
func literalPrimitive(b *types.Basic) *java.JavaTypePrimitive {
	// byte shares Uint8's kind and rune Int32's, so the name is what tells
	// them apart and has to be consulted first.
	switch b.Name() {
	case "byte":
		return &java.JavaTypePrimitive{Keyword: "byte"}
	case "rune":
		return &java.JavaTypePrimitive{Keyword: "char"}
	}

	switch b.Kind() {
	case types.Bool, types.UntypedBool:
		return &java.JavaTypePrimitive{Keyword: "boolean"}
	case types.Int8, types.Uint8:
		return &java.JavaTypePrimitive{Keyword: "byte"}
	case types.Int16, types.Uint16:
		return &java.JavaTypePrimitive{Keyword: "short"}
	case types.Int64, types.Uint64, types.Uint, types.Uintptr:
		return &java.JavaTypePrimitive{Keyword: "long"}
	case types.Int, types.Int32, types.Uint32, types.UntypedInt:
		return &java.JavaTypePrimitive{Keyword: "int"}
	case types.Float32:
		return &java.JavaTypePrimitive{Keyword: "float"}
	case types.Float64, types.UntypedFloat:
		return &java.JavaTypePrimitive{Keyword: "double"}
	case types.String, types.UntypedString:
		return &java.JavaTypePrimitive{Keyword: "String"}
	case types.UntypedRune:
		return &java.JavaTypePrimitive{Keyword: "char"}
	}
	// The complex types have no Java primitive, and a complex literal's value
	// crosses as its source text (`3i`) besides.
	return nil
}

// mapShallow mints an FQN-only reference to a type the enumerated modules don't define.
func (m *typeMapper) mapShallow(named *types.Named) *java.JavaTypeShallowClass {
	obj := named.Obj()
	kind := "Class"
	if _, ok := named.Underlying().(*types.Interface); ok {
		kind = "Interface"
	}
	return &java.JavaTypeShallowClass{JavaTypeClass: java.JavaTypeClass{
		FullyQualifiedName: fullyQualifiedName(obj),
		FlagsBitMap:        flagsForObject(obj),
		Kind:               kind,
	}}
}

// mapInstance maps an instantiated generic such as `Stack[string]` to a
// JavaTypeParameterized over the generic's own class, as Java's
// `List<String>` is a Parameterized over `java.util.List`.
func (m *typeMapper) mapInstance(named *types.Named) java.JavaType {
	generic, ok := m.mapType(named.Origin()).(java.FullyQualified)
	if !ok {
		return java.UnknownType
	}
	args := named.TypeArgs()
	typeArgs := make([]java.JavaType, 0, args.Len())
	for i := 0; i < args.Len(); i++ {
		typeArgs = append(typeArgs, m.mapType(args.At(i)))
	}
	return &java.JavaTypeParameterized{Type: generic, TypeParameters: typeArgs}
}

// mapNamed maps a named type (struct, interface, etc.) to JavaTypeClass. An
// instantiation maps to its generic's class, which is what declares its
// fields and methods.
func (m *typeMapper) mapNamed(named *types.Named) *java.JavaTypeClass {
	if origin := named.Origin(); origin != nil && origin != named {
		return m.mapNamed(origin)
	}
	// Check for already-created class (handles circular references)
	if cached, ok := m.namedCache[named]; ok {
		return cached
	}

	obj := named.Obj()
	fqn := fullyQualifiedName(obj)

	cls := &java.JavaTypeClass{
		FullyQualifiedName: fqn,
		FlagsBitMap:        flagsForObject(obj),
	}
	// Cache early to break cycles
	m.namedCache[named] = cls
	m.cache[named] = cls

	tparams := named.TypeParams()
	for i := 0; i < tparams.Len(); i++ {
		cls.TypeParameters = append(cls.TypeParameters, m.mapType(tparams.At(i)))
	}
	for i := 0; i < named.NumMethods(); i++ {
		sig := named.Method(i).Type().(*types.Signature)
		recvParams := sig.RecvTypeParams()
		for j := 0; j < recvParams.Len(); j++ {
			m.cache[recvParams.At(j)] = cls.TypeParameters[j]
		}
	}

	// Map the underlying type to determine kind and populate members/methods
	underlying := named.Underlying()
	switch u := underlying.(type) {
	case *types.Struct:
		cls.Kind = "Class"
		cls.Members = m.structMembers(u, cls)
	case *types.Interface:
		cls.Kind = "Interface"
		cls.Methods = m.interfaceMethods(u, cls)
		cls.Interfaces = m.embeddedInterfaces(u)
	default:
		// Named type wrapping a basic type (e.g., type MyInt int)
		cls.Kind = "Class"
	}

	// Map methods
	for i := 0; i < named.NumMethods(); i++ {
		method := named.Method(i)
		sig := method.Type().(*types.Signature)
		mt := m.mapSignature(sig, method.Name(), cls)
		cls.Methods = append(cls.Methods, mt)
	}

	// Go satisfies an interface by method set alone, so a type of the package under parse
	// also names the interfaces it satisfies among those the package can see. Another package's
	// type is mapped without them, as is a generic type, whose method set varies with its arguments.
	if m.visible != nil && obj.Pkg() == m.visible.pkg && obj.Parent() == obj.Pkg().Scope() &&
		(tparams == nil || tparams.Len() == 0) {
		for _, iface := range m.visible.satisfiedBy(named) {
			if satisfied := java.FullyQualified(m.mapNamed(iface)); !slices.Contains(cls.Interfaces, satisfied) {
				cls.Interfaces = append(cls.Interfaces, satisfied)
			}
		}
	}
	sort.SliceStable(cls.Interfaces, func(i, j int) bool {
		return java.FQNOf(cls.Interfaces[i]) < java.FQNOf(cls.Interfaces[j])
	})

	return cls
}

// embeddedInterfaces maps the named interfaces iface embeds, which are its direct supertypes, as an interface's
// extends clause is in Java. A constraint's other type-set terms are no supertypes.
func (m *typeMapper) embeddedInterfaces(iface *types.Interface) []java.FullyQualified {
	var embedded []java.FullyQualified
	for i := 0; i < iface.NumEmbeddeds(); i++ {
		named, ok := types.Unalias(iface.EmbeddedType(i)).(*types.Named)
		if !ok {
			continue
		}
		if _, ok := named.Underlying().(*types.Interface); !ok {
			continue
		}
		if fq, ok := m.mapType(named).(java.FullyQualified); ok {
			embedded = append(embedded, fq)
		}
	}
	return embedded
}

// mapSignature maps a function signature to JavaTypeMethod.
func (m *typeMapper) mapSignature(sig *types.Signature, name string, declaringType *java.JavaTypeClass) *java.JavaTypeMethod {
	mt := &java.JavaTypeMethod{
		Name:        name,
		FlagsBitMap: flagsForExported(name),
	}
	if sig.Variadic() {
		mt.FlagsBitMap |= 1 << 34 // Java Flag.Varargs
	}
	if declaringType != nil {
		mt.DeclaringType = declaringType
	}

	// Return type
	results := sig.Results()
	resultTypes := make([]java.JavaType, 0, results.Len())
	for i := 0; i < results.Len(); i++ {
		resultTypes = append(resultTypes, m.mapType(results.At(i).Type()))
	}
	mt.ReturnType = m.tupleType(resultTypes)
	params := sig.Params()
	for i := 0; i < params.Len(); i++ {
		p := params.At(i)
		mt.ParameterNames = append(mt.ParameterNames, p.Name())
		mt.ParameterTypes = append(mt.ParameterTypes, m.mapType(p.Type()))
	}

	return mt
}

// packageClass stands a package in for the declaring type of what it declares.
func (m *typeMapper) packageClass(path string) *java.JavaTypeClass {
	if c, ok := m.packages[path]; ok {
		return c
	}
	c := &java.JavaTypeClass{Kind: "Class", FullyQualifiedName: path}
	m.packages[path] = c
	return c
}

// tupleType is what a Go result list yields: nothing, the one type it names,
// or the several it names bundled under `go.tuple`.
func (m *typeMapper) tupleType(results []java.JavaType) java.JavaType {
	switch len(results) {
	case 0:
		return &java.JavaTypePrimitive{Keyword: "void"}
	case 1:
		return results[0]
	default:
		return &java.JavaTypeParameterized{
			Type:           m.packageClass("go.tuple"),
			TypeParameters: results,
		}
	}
}

// mapInterface maps an anonymous interface type. The empty one takes the Go
// name `any`, as map and chan take theirs: it is the type `any` aliases and one
// of the most-used in Go, so a name is what makes it matchable. A non-empty
// anonymous interface has a method set but nothing to name it.
func (m *typeMapper) mapInterface(iface *types.Interface, fqn string) *java.JavaTypeClass {
	if fqn == "" && iface.Empty() {
		fqn = "any"
	}
	cls := &java.JavaTypeClass{
		FullyQualifiedName: fqn,
		Kind:               "Interface",
	}
	cls.Methods = m.interfaceMethods(iface, cls)
	return cls
}

// mapStruct maps an anonymous struct type.
func (m *typeMapper) mapStruct(s *types.Struct, fqn string) *java.JavaTypeClass {
	cls := &java.JavaTypeClass{
		FullyQualifiedName: fqn,
		Kind:               "Class",
	}
	cls.Members = m.structMembers(s, cls)
	return cls
}

// mapMapType maps a Go map type to a parameterized class.
func (m *typeMapper) mapMapType(mt *types.Map) java.JavaType {
	return &java.JavaTypeParameterized{
		Type: &java.JavaTypeClass{
			FullyQualifiedName: "map",
			Kind:               "Class",
		},
		TypeParameters: []java.JavaType{
			m.mapType(mt.Key()),
			m.mapType(mt.Elem()),
		},
	}
}

// mapChanType maps a Go channel type to a parameterized class.
func (m *typeMapper) mapChanType(ch *types.Chan) java.JavaType {
	var fqn string
	switch ch.Dir() {
	case types.SendRecv:
		fqn = "chan"
	case types.SendOnly:
		fqn = "chan<-"
	case types.RecvOnly:
		fqn = "<-chan"
	}
	return &java.JavaTypeParameterized{
		Type: &java.JavaTypeClass{
			FullyQualifiedName: fqn,
			Kind:               "Class",
		},
		TypeParameters: []java.JavaType{m.mapType(ch.Elem())},
	}
}

// classOf is the class a mapped type is an instance of, which for an
// instantiated generic is the generic's own class.
func classOf(t java.JavaType) *java.JavaTypeClass {
	if p, ok := t.(*java.JavaTypeParameterized); ok {
		t = p.Type
	}
	cls, _ := t.(*java.JavaTypeClass)
	return cls
}

// isNamedClass reports whether a mapped type is a class Go gave a name.
func isNamedClass(t java.JavaType) bool {
	cls, ok := t.(*java.JavaTypeClass)
	return ok && cls.FullyQualifiedName != ""
}

// structMembers extracts fields from a struct as JavaTypeVariable,
// recording each field's owner for ownerType to find later.
func (m *typeMapper) structMembers(s *types.Struct, owner java.JavaType) []*java.JavaTypeVariable {
	var members []*java.JavaTypeVariable
	for i := 0; i < s.NumFields(); i++ {
		f := s.Field(i)
		// A named struct type and the `*types.Struct` it wraps share their field
		// objects, and a recipe asks a field's owner for the name. An unnamed
		// spelling therefore claims only a field no named type has claimed.
		if _, claimed := m.fieldOwner[f]; !claimed || isNamedClass(owner) {
			m.fieldOwner[f] = owner
		}
		members = append(members, &java.JavaTypeVariable{
			FlagsBitMap: flagsForExported(f.Name()),
			Name:        f.Name(),
			Owner:       owner,
			Type:        m.mapType(f.Type()),
			Annotations: nil,
		})
	}
	return members
}

// interfaceMethods extracts methods from an interface as JavaTypeMethod.
func (m *typeMapper) interfaceMethods(iface *types.Interface, owner *java.JavaTypeClass) []*java.JavaTypeMethod {
	var methods []*java.JavaTypeMethod
	for i := 0; i < iface.NumMethods(); i++ {
		method := iface.Method(i)
		sig := method.Type().(*types.Signature)
		mt := m.mapSignature(sig, method.Name(), owner)
		methods = append(methods, mt)
	}
	return methods
}

// fullyQualifiedName returns the fully qualified name for a Go type object.
// Format: "pkgpath.TypeName" (e.g., "fmt.Stringer", "main.MyStruct")
func fullyQualifiedName(obj *types.TypeName) string {
	pkg := obj.Pkg()
	if pkg == nil {
		// Built-in types (error, etc.)
		return obj.Name()
	}
	return pkg.Path() + "." + obj.Name()
}

// flagsForObject returns the Java-compatible flags bitmask for a Go type object.
// Bit 0 (value 1) = Public (exported in Go)
func flagsForObject(obj *types.TypeName) int64 {
	return flagsForExported(obj.Name())
}

// flagsForVar gives fields their visibility and package-level vars visibility and Static.
func flagsForVar(v *types.Var) int64 {
	if v.IsField() {
		return flagsForExported(v.Name())
	}
	if v.Pkg() != nil && v.Parent() == v.Pkg().Scope() {
		return flagsForExported(v.Name()) | 8 // Java Flag.Static
	}
	return 0
}

func flagsForExported(name string) int64 {
	if len(name) > 0 && unicode.IsUpper(rune(name[0])) {
		return 1 // Java Flag.Public
	}
	return 2 // Java Flag.Private
}

// mapObject maps a types.Object (from Defs/Uses) to a JavaType for identifiers.
func (m *typeMapper) mapObject(obj types.Object) java.JavaType {
	if obj == nil {
		return nil
	}
	if fn, ok := obj.(*types.Func); ok {
		return m.mapMethodObject(fn)
	}
	// Package-alias identifiers (the `y` in `y.Hello()` after
	// `import "github.com/x/y"`) come back as *types.PkgName, whose .Type()
	// is the Invalid sentinel. Map them to a JavaTypeClass tagged with the
	// imported package's path so recipes can recognize the reference even
	// when the package's symbols aren't loaded.
	if pn, ok := obj.(*types.PkgName); ok {
		imported := pn.Imported()
		if imported == nil {
			return nil
		}
		// JavaType.FullyQualified.Kind is a fixed enum (Class, Enum,
		// Interface, Annotation, Record, Value) without a Package value.
		// Map package aliases to "Class" with the import path as the FQN;
		// recipes can recognize package references by the FQN containing
		// path separators (e.g. "github.com/x/y").
		return m.packageClass(imported.Path())
	}
	return m.mapType(obj.Type())
}

// mapObjectToVariable maps a types.Object to a JavaTypeVariable (for field-like identifiers).
func (m *typeMapper) mapObjectToVariable(obj types.Object, enclosing java.JavaType) *java.JavaTypeVariable {
	if obj == nil {
		return nil
	}
	switch o := obj.(type) {
	case *types.Var:
		if v, ok := m.variables[o]; ok {
			return v
		}
		v := &java.JavaTypeVariable{
			FlagsBitMap: flagsForVar(o),
			Name:        o.Name(),
			Owner:       m.ownerType(o, enclosing),
			Type:        m.mapType(o.Type()),
		}
		m.variables[o] = v
		return v
	case *types.Const:
		if c, ok := m.constants[o]; ok {
			return c
		}
		owner := enclosing
		flags := int64(16) // Java Flag.Final
		if o.Parent() == types.Universe {
			owner = m.packageClass("builtin")
			flags |= 1 | 8 // Public and Static: visible in every package
		} else if pkg := o.Pkg(); pkg != nil && o.Parent() == pkg.Scope() {
			owner = m.packageClass(pkg.Path())
			flags |= flagsForExported(o.Name()) | 8
		}
		c := &java.JavaTypeVariable{FlagsBitMap: flags, Name: o.Name(), Owner: owner, Type: m.mapType(o.Type())}
		m.constants[o] = c
		return c
	default:
		return nil
	}
}

// ownerType is what a variable belongs to: the declaring type for a
// field, the package for one declared at package scope wherever it is
// read from, the enclosing function for a local or parameter. go/types
// leads from a struct to its fields but not back, so a field's owner
// comes from the index built while mapping the struct.
func (m *typeMapper) ownerType(v *types.Var, enclosing java.JavaType) java.JavaType {
	if v.IsField() {
		// An instantiation's fields are copies of its generic's.
		if owner, ok := m.fieldOwner[v.Origin()]; ok {
			return owner
		}
		return nil
	}
	if pkg := v.Pkg(); pkg != nil && v.Parent() == pkg.Scope() {
		return m.packageClass(pkg.Path())
	}
	return enclosing
}

// mapMethodObject maps a types.Func to a JavaTypeMethod.
func (m *typeMapper) mapMethodObject(fn *types.Func) *java.JavaTypeMethod {
	if fn == nil {
		return nil
	}
	if mt, ok := m.methods[fn]; ok {
		return mt
	}
	sig := fn.Type().(*types.Signature)

	var declaringType *java.JavaTypeClass
	recv := sig.Recv()
	if recv != nil {
		// Method receiver — the declaring type is the receiver's type
		recvType := recv.Type()
		// Unwrap pointer
		if ptr, ok := recvType.(*types.Pointer); ok {
			recvType = ptr.Elem()
		}
		switch r := recvType.(type) {
		case *types.Named:
			declaringType = m.mapNamed(r)
		case *types.Interface:
			// A method reached through an inline `interface{ ... }`
			// receiver. The interface names nothing, but its method set is
			// what the call goes through.
			declaringType, _ = m.mapType(r).(*java.JavaTypeClass)
		}
	} else {
		// Package-level function
		pkg := fn.Pkg()
		if pkg != nil {
			declaringType = m.packageClass(pkg.Path())
		}
	}

	mt := m.mapSignature(sig, fn.Name(), declaringType)
	m.methods[fn] = mt
	return mt
}

// mapSelection maps a types.Selection (field or method selection via ".") to a JavaType.
func (m *typeMapper) mapSelection(sel *types.Selection) java.JavaType {
	if sel == nil {
		return nil
	}
	return m.mapType(sel.Type())
}

// mapSelectionToMethod maps a method selection to a JavaTypeMethod.
func (m *typeMapper) mapSelectionToMethod(sel *types.Selection) *java.JavaTypeMethod {
	if sel == nil || sel.Kind() != types.MethodVal {
		return nil
	}
	fn, ok := sel.Obj().(*types.Func)
	if !ok {
		return nil
	}
	return m.mapMethodObject(fn)
}

// isUnresolved returns true if we should not expect to map the given object
// because type-checking did not resolve it (e.g., missing imports).
func isUnresolved(obj types.Object) bool {
	return obj == nil
}

func isBlankIdent(name string) bool {
	return strings.TrimSpace(name) == "_"
}
