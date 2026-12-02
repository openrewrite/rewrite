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

package golang

import "github.com/google/uuid"

// GoProject identifies the Go project (logical grouping of go.mod + .go
// files) a source belongs to. Mirrors org.openrewrite.golang.marker.GoProject
// on the Java side.
type GoProject struct {
	Ident       uuid.UUID
	ProjectName string
	ModulePath  string
}

func (m GoProject) ID() uuid.UUID { return m.Ident }

// Semicolon marks a RightPadded element that is followed by an explicit
// `;` separator in the source — i.e. multiple statements on one line:
// `_ = 1; _ = 2`. Go inserts implicit semicolons at end-of-line so most
// files don't need this marker; it's only emitted when the source
// literally has a `;` between statements that the printer must
// reproduce.
//
// Mirrors org.openrewrite.java.marker.Semicolon on the Java side.
type Semicolon struct {
	Ident uuid.UUID
}

func (m Semicolon) ID() uuid.UUID { return m.Ident }

func NewSemicolon() Semicolon {
	return Semicolon{Ident: uuid.New()}
}

func NewGoProject(projectName, modulePath string) GoProject {
	return GoProject{Ident: uuid.New(), ProjectName: projectName, ModulePath: modulePath}
}

// Builtin marks a reference resolved to Go's predeclared universe, and calls
// to predeclared functions. It distinguishes true, false, nil, type names
// and functions from user declarations with the same spelling. The parser
// emits it only from go/types binding information, never from the name alone.
// Mirrors org.openrewrite.golang.marker.Builtin.
type Builtin struct {
	Ident uuid.UUID
}

func (m Builtin) ID() uuid.UUID { return m.Ident }

func NewBuiltin() Builtin {
	return Builtin{Ident: uuid.New()}
}

// ImplicitForClauses marks a J.ForLoop.Control whose init/update are synthetic
// J.Empty placeholders (Go's `for cond {}` / `for {}`), so the printer omits
// them and their `;`. Mirrors org.openrewrite.golang.marker.ImplicitForClauses.
type ImplicitForClauses struct {
	Ident uuid.UUID
}

func (m ImplicitForClauses) ID() uuid.UUID { return m.Ident }

func NewImplicitForClauses() ImplicitForClauses {
	return ImplicitForClauses{Ident: uuid.New()}
}

// PartialTypeAttribution marks a CompilationUnit whose package did not
// type-check completely, so an absent type means "not resolved here" rather
// than "no such type". Reason names what was lost. Mirrors
// org.openrewrite.golang.marker.PartialTypeAttribution.
type PartialTypeAttribution struct {
	Ident  uuid.UUID
	Reason string
}

func (m PartialTypeAttribution) ID() uuid.UUID { return m.Ident }

func NewPartialTypeAttribution(reason string) PartialTypeAttribution {
	return PartialTypeAttribution{Ident: uuid.New(), Reason: reason}
}

// BuildConstraint records the build constraints a CompilationUnit's file
// declares: the combined `//go:build` / `// +build` expression and any
// GOOS/GOARCH its filename suffix implies. Its presence marks a file as
// platform-specific; a file with no constraint carries no marker. A file
// outside the parser's primary build context still carries this marker but
// is left un-type-checked (see PartialTypeAttribution), so mutually exclusive
// files never collide as redeclarations. Mirrors
// org.openrewrite.golang.marker.BuildConstraint.
type BuildConstraint struct {
	Ident      uuid.UUID
	Constraint string
	GOOS       string
	GOARCH     string
}

func (m BuildConstraint) ID() uuid.UUID { return m.Ident }

func NewBuildConstraint(constraint, goos, goarch string) BuildConstraint {
	return BuildConstraint{Ident: uuid.New(), Constraint: constraint, GOOS: goos, GOARCH: goarch}
}
