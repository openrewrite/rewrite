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

package test

import (
	"reflect"
	"testing"

	"github.com/stretchr/testify/assert"

	"github.com/stretchr/testify/require"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/matcher"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/parser"
	. "github.com/openrewrite/rewrite/rewrite-go/pkg/test"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/visitor"
)

// typeCollector visits a tree and collects identifiers with their types.
type typeCollector struct {
	visitor.GoVisitor
	identTypes map[string]java.JavaType
}

func (v *typeCollector) VisitIdentifier(ident *java.Identifier, p any) java.J {
	if ident.Type != nil {
		v.identTypes[ident.Name] = ident.Type
	}
	return ident
}

// methodTypeCollector visits a tree and collects method declaration types.
type methodTypeCollector struct {
	visitor.GoVisitor
	methodTypes map[string]*java.JavaTypeMethod
}

func (v *methodTypeCollector) VisitMethodDeclaration(md *java.MethodDeclaration, p any) java.J {
	if md.MethodType != nil && md.Name != nil {
		v.methodTypes[md.Name.Name] = md.MethodType
	}
	return v.GoVisitor.VisitMethodDeclaration(md, p)
}

func TestTypeAttributionLocalVars(t *testing.T) {
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

func main() {
	x := 42
	y := "hello"
	_ = x
	_ = y
}
`)
	require.NoError(t, err)

	ExpectType(t, cu, "x", "int")
	ExpectType(t, cu, "y", "string")
}

func TestTypeAttributionFuncDecl(t *testing.T) {
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

func add(a int, b int) int {
	return a + b
}
`)
	require.NoError(t, err)

	v := visitor.Init(&methodTypeCollector{methodTypes: make(map[string]*java.JavaTypeMethod)})
	v.Visit(cu, nil)

	addType, ok := v.methodTypes["add"]
	require.True(t, ok, "no method type for add()")
	assert.Equal(t, "add", addType.Name, "expected method name 'add")
	assert.Len(t, addType.ParameterTypes, 2, "expected 2 parameters")
	assert.Equal(t, "int", matcher.GetFullyQualifiedName(addType.ReturnType), "expected return type int")
}

func TestTypeAttributionMultiReturn(t *testing.T) {
	// given
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

func divmod(a int, b int) (int, int) {
	return a / b, a % b
}
`)
	require.NoError(t, err)

	// when
	v := visitor.Init(&methodTypeCollector{methodTypes: make(map[string]*java.JavaTypeMethod)})
	v.Visit(cu, nil)

	// then
	mt, ok := v.methodTypes["divmod"]
	require.True(t, ok, "no method type for divmod()")
	param, ok := mt.ReturnType.(*java.JavaTypeParameterized)
	require.Truef(t, ok, "expected parameterized return type, got %T", mt.ReturnType)
	assert.False(t, param.Type == nil || param.Type.GetFullyQualifiedName() != "go.tuple", "expected tuple FQN 'go.tuple")
	require.Len(t, param.TypeParameters, 2, "expected 2 tuple type parameters")
	for i, tp := range param.TypeParameters {
		assert.Equalf(t, "int", matcher.GetFullyQualifiedName(tp), "tuple element %d", i)
	}
}

func TestTypeAttributionMultiReturnHeterogeneous(t *testing.T) {
	// given
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

func split() (string, int, bool) {
	return "x", 1, true
}
`)
	require.NoError(t, err)

	// when
	v := visitor.Init(&methodTypeCollector{methodTypes: make(map[string]*java.JavaTypeMethod)})
	v.Visit(cu, nil)

	// then
	mt, ok := v.methodTypes["split"]
	require.True(t, ok, "no method type for split()")
	param, ok := mt.ReturnType.(*java.JavaTypeParameterized)
	require.Truef(t, ok, "expected parameterized return type, got %T", mt.ReturnType)
	assert.False(t, param.Type == nil || param.Type.GetFullyQualifiedName() != "go.tuple", "expected tuple FQN 'go.tuple")
	require.Len(t, param.TypeParameters, 3, "expected 3 tuple type parameters")
	for i, want := range []string{"string", "int", "bool"} {
		assert.Equalf(t, want, matcher.GetFullyQualifiedName(param.TypeParameters[i]), "tuple element %d", i)
	}
}

func TestTypeAttributionStdlib(t *testing.T) {
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

import "fmt"

func main() {
	fmt.Println("hello")
}
`)
	require.NoError(t, err)

	ExpectMethodType(t, cu, "Println", "fmt")
}

func TestTypeAttributionStructType(t *testing.T) {
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

type Point struct {
	X int
	Y int
}

func main() {
	p := Point{X: 1, Y: 2}
	_ = p
}
`)
	require.NoError(t, err)

	ExpectType(t, cu, "p", "main.Point")
}

func TestTypeAttributionGracefulDegradation(t *testing.T) {
	p := parser.NewGoParser()
	cu, err := p.Parse("test.go", `package main

import "github.com/nonexistent/pkg"

func main() {
	pkg.DoSomething()
}
`)
	// Parser should still succeed
	require.NoError(t, err)
	require.NotNil(t, cu, "expected non-nil compilation unit")
}

func TestTypeAttributionAssignment(t *testing.T) {
	src := "package main\n\nfunc f() {\n\tx := 1\n\tx = 2\n\t_ = x\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	var found int
	forEachAssignment(cu, func(a *java.Assignment) {
		found++
		if a.Type == nil {
			t.Errorf("assignment %d has no type", found)
		} else if got := matcher.GetFullyQualifiedName(a.Type); got != "int" {
			t.Errorf("assignment %d type: got %q, want int", found, got)
		}
	})
	if found != 3 {
		t.Fatalf("expected 3 assignments, found %d", found)
	}
}

func TestTypeAttributionCompoundAssignment(t *testing.T) {
	src := "package main\n\nfunc f(m map[string]int) {\n" +
		"\tx := 1\n\tx += 2\n\tm[\"k\"] &^= 4\n\t_ = x\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	var got []string
	forEachAssignmentOperation(cu, func(a *java.AssignmentOperation) {
		got = append(got, matcher.GetFullyQualifiedName(a.Type))
	})
	// `&^=` maps to the golang node, so it needs its own walk.
	forEachGoAssignmentOperation(cu, func(a *golang.AssignmentOperation) {
		got = append(got, matcher.GetFullyQualifiedName(a.Type))
	})
	if want := []string{"int", "int"}; !reflect.DeepEqual(got, want) {
		t.Errorf("compound assignment types: got %v, want %v", got, want)
	}
}

func TestTypeAttributionSliceType(t *testing.T) {
	src := "package main\n\nvar xs []int\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	var found int
	forEachArrayType(cu, func(a *java.ArrayType) {
		found++
		if a.Type == nil {
			t.Error("slice type has no type")
		}
	})
	if found != 1 {
		t.Fatalf("expected 1 array type, found %d", found)
	}
}

type assignmentWalker struct {
	visitor.GoVisitor
	onAssignment        func(*java.Assignment)
	onAssignmentOp      func(*java.AssignmentOperation)
	onGoAssignmentOp    func(*golang.AssignmentOperation)
	onArrayType         func(*java.ArrayType)
	onMethodDeclaration func(*java.MethodDeclaration)
	onMethodInvocation  func(*java.MethodInvocation)
	onIdentifier        func(*java.Identifier)
}

func (v *assignmentWalker) VisitAssignment(a *java.Assignment, p any) java.J {
	if v.onAssignment != nil {
		v.onAssignment(a)
	}
	return v.GoVisitor.VisitAssignment(a, p)
}

func (v *assignmentWalker) VisitAssignmentOperation(a *java.AssignmentOperation, p any) java.J {
	if v.onAssignmentOp != nil {
		v.onAssignmentOp(a)
	}
	return v.GoVisitor.VisitAssignmentOperation(a, p)
}

func (v *assignmentWalker) VisitGoAssignmentOperation(a *golang.AssignmentOperation, p any) java.J {
	if v.onGoAssignmentOp != nil {
		v.onGoAssignmentOp(a)
	}
	return v.GoVisitor.VisitGoAssignmentOperation(a, p)
}

func (v *assignmentWalker) VisitArrayType(a *java.ArrayType, p any) java.J {
	if v.onArrayType != nil {
		v.onArrayType(a)
	}
	return v.GoVisitor.VisitArrayType(a, p)
}

func forEachAssignment(cu java.Tree, f func(*java.Assignment)) {
	visitor.Init(&assignmentWalker{onAssignment: f}).Visit(cu, nil)
}

func forEachAssignmentOperation(cu java.Tree, f func(*java.AssignmentOperation)) {
	visitor.Init(&assignmentWalker{onAssignmentOp: f}).Visit(cu, nil)
}

func forEachGoAssignmentOperation(cu java.Tree, f func(*golang.AssignmentOperation)) {
	visitor.Init(&assignmentWalker{onGoAssignmentOp: f}).Visit(cu, nil)
}

func forEachArrayType(cu java.Tree, f func(*java.ArrayType)) {
	visitor.Init(&assignmentWalker{onArrayType: f}).Visit(cu, nil)
}

func TestTypeAttributionFuncLit(t *testing.T) {
	src := "package main\n\nvar fn = func(a int) int { return a }\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	var found int
	forEachMethodDeclaration(cu, func(m *java.MethodDeclaration) {
		found++
		if m.MethodType == nil {
			t.Fatal("function literal has no method type")
		}
		if got := len(m.MethodType.ParameterTypes); got != 1 {
			t.Errorf("parameter types: got %d, want 1", got)
		}
		if got := matcher.GetFullyQualifiedName(m.MethodType.ReturnType); got != "int" {
			t.Errorf("return type: got %q, want int", got)
		}
	})
	if found != 1 {
		t.Fatalf("expected 1 method declaration, found %d", found)
	}
}

func (v *assignmentWalker) VisitMethodDeclaration(m *java.MethodDeclaration, p any) java.J {
	if v.onMethodDeclaration != nil {
		v.onMethodDeclaration(m)
	}
	return v.GoVisitor.VisitMethodDeclaration(m, p)
}

func forEachMethodDeclaration(cu java.Tree, f func(*java.MethodDeclaration)) {
	visitor.Init(&assignmentWalker{onMethodDeclaration: f}).Visit(cu, nil)
}

func TestTypeAttributionCallThroughFuncValue(t *testing.T) {
	src := "package main\n\ntype H func(a int) int\n\ntype S struct{ cb func(a int) int }\n\nfunc f(s S, h H) {\n\tfn := func(a int) int { return a }\n\t_ = fn(1)\n\t_ = s.cb(2)\n\t_ = h(3)\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	byName := map[string]*java.JavaTypeMethod{}
	forEachMethodInvocation(cu, func(m *java.MethodInvocation) {
		if m.Name != nil {
			byName[m.Name.Name] = m.MethodType
		}
	})
	for _, name := range []string{"fn", "cb", "h"} {
		mt, ok := byName[name]
		if !ok {
			t.Fatalf("no call to %q found", name)
		}
		if mt == nil {
			t.Errorf("call through %q has no method type", name)
			continue
		}
		if got := len(mt.ParameterTypes); got != 1 {
			t.Errorf("%q parameter types: got %d, want 1", name, got)
		}
	}
}

func (v *assignmentWalker) VisitMethodInvocation(m *java.MethodInvocation, p any) java.J {
	if v.onMethodInvocation != nil {
		v.onMethodInvocation(m)
	}
	return v.GoVisitor.VisitMethodInvocation(m, p)
}

func forEachMethodInvocation(cu java.Tree, f func(*java.MethodInvocation)) {
	visitor.Init(&assignmentWalker{onMethodInvocation: f}).Visit(cu, nil)
}

func TestTypeAttributionFieldOwner(t *testing.T) {
	src := "package main\n\ntype T struct{ N int }\n\nfunc f(t T) {\n\t_ = t.N\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	var checked int
	forEachIdentifier(cu, func(i *java.Identifier) {
		if i.Name != "N" || i.FieldType == nil {
			return
		}
		checked++
		owner, ok := i.FieldType.Owner.(*java.JavaTypeClass)
		if !ok {
			t.Fatalf("field N owner: got %T, want *JavaTypeClass", i.FieldType.Owner)
		}
		if owner.FullyQualifiedName != "main.T" {
			t.Errorf("field N owner: got %q, want main.T", owner.FullyQualifiedName)
		}
	})
	if checked == 0 {
		t.Fatal("no field type for N found")
	}
}

func TestTypeAttributionInterfaceMethodDeclaringType(t *testing.T) {
	src := "package main\n\ntype I interface{ M() int }\n\nvar i I\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	var checked int
	forEachIdentifier(cu, func(id *java.Identifier) {
		cls, ok := id.Type.(*java.JavaTypeClass)
		if !ok || cls.FullyQualifiedName != "main.I" || len(cls.Methods) == 0 {
			return
		}
		checked++
		m := cls.Methods[0]
		if m.DeclaringType == nil {
			t.Fatal("interface method M has no declaring type")
		}
		if got := m.DeclaringType.GetFullyQualifiedName(); got != "main.I" {
			t.Errorf("declaring type: got %q, want main.I", got)
		}
	})
	if checked == 0 {
		t.Fatal("interface I not found")
	}
}

func (v *assignmentWalker) VisitIdentifier(i *java.Identifier, p any) java.J {
	if v.onIdentifier != nil {
		v.onIdentifier(i)
	}
	return v.GoVisitor.VisitIdentifier(i, p)
}

func forEachIdentifier(cu java.Tree, f func(*java.Identifier)) {
	visitor.Init(&assignmentWalker{onIdentifier: f}).Visit(cu, nil)
}

func TestTypeAttributionLocalOwner(t *testing.T) {
	src := "package main\n\nfunc f(a int) {\n\tb := 1\n\t_ = a\n\t_ = b\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	seen := map[string]bool{}
	forEachIdentifier(cu, func(i *java.Identifier) {
		if i.FieldType == nil || (i.Name != "a" && i.Name != "b") {
			return
		}
		seen[i.Name] = true
		owner, ok := i.FieldType.Owner.(*java.JavaTypeMethod)
		if !ok {
			t.Errorf("%q owner: got %T, want *JavaTypeMethod", i.Name, i.FieldType.Owner)
			return
		}
		if owner.Name != "f" {
			t.Errorf("%q owner method: got %q, want f", i.Name, owner.Name)
		}
	})
	for _, n := range []string{"a", "b"} {
		if !seen[n] {
			t.Errorf("no field type seen for %q", n)
		}
	}
}

func TestTypeAttributionCapturedLocalOwner(t *testing.T) {
	// given
	src := `package main

func f() int {
	x := 1
	read := func() int {
		return x
	}
	return x + read()
}
`

	// when
	cu, err := parser.NewGoParser().Parse("test.go", src)
	require.NoError(t, err)
	var variables []*java.JavaTypeVariable
	forEachIdentifier(cu, func(i *java.Identifier) {
		if i.Name == "x" {
			variables = append(variables, i.FieldType)
		}
	})

	// then
	require.Len(t, variables, 3)
	for index, variable := range variables {
		require.NotNil(t, variable, "x occurrence %d", index)
		assert.Equal(t, "method:f", describeOwner(variable.Owner), "x occurrence %d", index)
		if variable != variables[0] {
			t.Errorf("x occurrence %d has a different JavaTypeVariable from its declaration", index)
		}
	}
}

func TestTypeAttributionCapturedShadowedParameterOwner(t *testing.T) {
	// given
	src := `package main

func f(x int) func() int {
	return func() int {
		x := x + 1
		return func() int {
			return x
		}()
	}
}
`

	// when
	cu, err := parser.NewGoParser().Parse("test.go", src)
	require.NoError(t, err)
	var variables []*java.JavaTypeVariable
	forEachIdentifier(cu, func(i *java.Identifier) {
		if i.Name == "x" {
			variables = append(variables, i.FieldType)
		}
	})

	// then
	require.Len(t, variables, 4)
	for index, variable := range variables {
		require.NotNil(t, variable, "x occurrence %d", index)
	}
	assert.Equal(t, "method:f", describeOwner(variables[0].Owner))
	assert.Equal(t, "method:", describeOwner(variables[1].Owner))
	assert.NotSame(t, variables[0], variables[1])
	assert.Same(t, variables[0], variables[2])
	assert.Same(t, variables[1], variables[3])
	assert.NotSame(t, variables[0].Owner, variables[1].Owner)
}

func TestTypeAttributionNamedFuncTypeDeclaringType(t *testing.T) {
	src := "package main\n\ntype optionFunc func(a int)\n\nfunc f(o optionFunc, g func(a int)) {\n\to(1)\n\tg(2)\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	byName := map[string]*java.JavaTypeMethod{}
	forEachMethodInvocation(cu, func(m *java.MethodInvocation) {
		if m.Name != nil {
			byName[m.Name.Name] = m.MethodType
		}
	})
	named := byName["o"]
	if named == nil || named.DeclaringType == nil {
		t.Fatalf("call through named func type has no declaring type: %v", named)
	}
	if got := named.DeclaringType.GetFullyQualifiedName(); got != "main.optionFunc" {
		t.Errorf("declaring type: got %q, want main.optionFunc", got)
	}
	// An unnamed func type declares nothing.
	if unnamed := byName["g"]; unnamed == nil || unnamed.DeclaringType != nil {
		t.Errorf("call through unnamed func type: got declaring type %v, want none", unnamed.DeclaringType)
	}
}

func TestTypeAttributionPackageLevelVarOwner(t *testing.T) {
	src := "package main\n\nvar Global int\n\ntype S struct{ F int }\n\nfunc (s *S) M(a int) {\n\t_ = Global\n\t_ = s.F\n\t_ = a\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	if err != nil {
		t.Fatalf("parse error: %v", err)
	}
	owners := map[string][]string{}
	forEachIdentifier(cu, func(i *java.Identifier) {
		if i.FieldType == nil {
			return
		}
		owners[i.Name] = append(owners[i.Name], describeOwner(i.FieldType.Owner))
	})
	for name, want := range map[string]string{
		"Global": "class:main",   // package scope, not whoever reads it
		"F":      "class:main.S", // the struct declaring it
		"a":      "method:M",     // the function it lives in
		"s":      "method:M",     // the receiver, at declaration and use alike
	} {
		got := owners[name]
		if len(got) == 0 {
			t.Errorf("%s: no field type seen", name)
			continue
		}
		for _, g := range got {
			if g != want {
				t.Errorf("%s owner: got %q, want %q (all sightings: %v)", name, g, want, got)
				break
			}
		}
	}
}

func describeOwner(o java.JavaType) string {
	switch v := o.(type) {
	case nil:
		return "none"
	case *java.JavaTypeMethod:
		if v == nil {
			return "TYPED-NIL method"
		}
		return "method:" + v.Name
	case *java.JavaTypeClass:
		if v == nil {
			return "TYPED-NIL class"
		}
		return "class:" + v.FullyQualifiedName
	}
	return "other"
}

func TestTypeAttributionVariableFlags(t *testing.T) {
	src := "package main\n\ntype T struct {\n\tN int\n\tm int\n}\n\nvar V int\n\nfunc f(t T) {\n\tx := 1\n\t_, _, _, _ = t.N, t.m, V, x\n}\n"
	cu, err := parser.NewGoParser().Parse("test.go", src)
	require.NoError(t, err)

	fieldFlags := map[string]int64{}
	var memberFlags map[string]int64
	forEachIdentifier(cu, func(i *java.Identifier) {
		if i.FieldType != nil {
			fieldFlags[i.Name] = i.FieldType.FlagsBitMap
		}
		if cls, ok := i.Type.(*java.JavaTypeClass); ok && cls.FullyQualifiedName == "main.T" {
			memberFlags = map[string]int64{}
			for _, member := range cls.Members {
				memberFlags[member.Name] = member.FlagsBitMap
			}
		}
	})

	// Public is 1, Private is 2, Static is 8.
	assert.Equal(t, map[string]int64{"N": 1, "m": 2, "V": 1 | 8, "t": 0, "x": 0}, fieldFlags)
	assert.Equal(t, map[string]int64{"N": 1, "m": 2}, memberFlags)
}
