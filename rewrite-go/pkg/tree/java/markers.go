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

package java

import "github.com/google/uuid"

// Marker is metadata attached to an LST node without modifying the tree structure.
type Marker interface {
	ID() uuid.UUID
}

// Markers is a pointer to shared, immutable backing. Build via MakeMarkers; a nil
// pointer reads as empty through every method, but MakeMarkers returns the shared
// non-nil EmptyMarkers so an empty Markers keeps its type across `any`. Every empty
// Markers reports one process-wide id (emptyMarkersID) since the id carries no
// identity meaning and empty markers must be shareable to save memory.
type Markers = *markersData

type markersData struct {
	id      uuid.UUID
	entries []Marker
}

// emptyMarkersID is the shared id reported by every empty Markers. It is stable
// per process and non-nil; nothing keys node identity on it (RPC ref-dedup keys
// on the individual marker entries, not this container id).
var emptyMarkersID = uuid.New()

// MakeMarkers builds a Markers, sharing one backing for the empty case so that
// the common empty markers on most nodes cost nothing beyond a nil pointer.
func MakeMarkers(id uuid.UUID, entries []Marker) Markers {
	if len(entries) == 0 {
		return EmptyMarkers
	}
	return &markersData{id: id, entries: entries}
}

// GetID returns the container id. Empty markers report the shared emptyMarkersID.
func (m *markersData) GetID() uuid.UUID {
	if m == nil {
		return emptyMarkersID
	}
	return m.id
}

// Entries returns the marker entries.
func (m *markersData) Entries() []Marker {
	if m == nil {
		return nil
	}
	return m.entries
}

var EmptyMarkers Markers = &markersData{id: emptyMarkersID}

// GenericMarker is a marker type for Java-side markers that the Go side
// doesn't have a native type for (e.g., RecipesThatMadeChanges, SearchResult).
// It preserves the marker data as opaque fields during RPC round-trips.
type GenericMarker struct {
	Ident    uuid.UUID
	JavaType string // Original Java class name for round-trip fidelity
	Data     map[string]any
}

func (m GenericMarker) ID() uuid.UUID { return m.Ident }

// RecipeThatMadeChanges is one frame of a RecipesThatMadeChanges stack: how the recipe is
// named, how it was configured, and what it is worth.
type RecipeThatMadeChanges struct {
	Name         string
	DisplayName  *string
	InstanceName *string
	// Options are configured option values. Go never interprets them, so they stay in
	// whatever shape the wire delivered.
	Options                            any
	EstimatedEffortPerOccurrenceMillis *int64
}

// RecipesThatMadeChanges records which recipe stacks changed a source file. Go holds the
// stacks without interpreting them, so a marker served to this peer returns to the host intact.
type RecipesThatMadeChanges struct {
	Ident   uuid.UUID
	Recipes [][]RecipeThatMadeChanges
}

func (m RecipesThatMadeChanges) ID() uuid.UUID { return m.Ident }

// DimensionAnnotations holds the annotations in front of an array's brackets that aren't part of
// a type, as in `new int @A [2]` in Java. Go holds them without interpreting them.
type DimensionAnnotations struct {
	Ident       uuid.UUID
	Annotations []*Annotation
}

func (m DimensionAnnotations) ID() uuid.UUID { return m.Ident }

func FindMarker[T any](markers Markers) *T {
	for _, m := range markers.Entries() {
		if t, ok := m.(T); ok {
			return &t
		}
	}
	return nil
}

func HasMarker[T any](markers Markers) bool {
	for _, m := range markers.Entries() {
		if _, ok := m.(T); ok {
			return true
		}
	}
	return false
}

// AddMarker returns markers with marker added, or markers itself when it
// already holds an equal marker.
func AddMarker(markers Markers, marker Marker) Markers {
	existing := markers.Entries()
	for _, m := range existing {
		if sameReport(m, marker) {
			return markers
		}
	}
	entries := make([]Marker, len(existing)+1)
	copy(entries, existing)
	entries[len(existing)] = marker
	id := markers.GetID()
	if markers == nil {
		id = uuid.New()
	}
	return &markersData{id: id, entries: entries}
}

// sameReport tells whether a and b report the same finding or problem, as the
// equality of SearchResult and Markup on the Java side does regardless of id.
func sameReport(a, b Marker) bool {
	a, b = reportValue(a), reportValue(b)
	switch a := a.(type) {
	case SearchResult:
		b, ok := b.(SearchResult)
		return ok && a.Description == b.Description
	case Markup:
		b, ok := b.(Markup)
		return ok && a.Level == b.Level && a.Message == b.Message && a.Detail == b.Detail
	}
	return false
}

func reportValue(m Marker) Marker {
	switch p := m.(type) {
	case *SearchResult:
		if p != nil {
			return *p
		}
	case *Markup:
		if p != nil {
			return *p
		}
	}
	return m
}

// SearchResult is a marker indicating that a search recipe found a match.
// It is rendered as a comment in printed output (e.g., /*~~(description)~~>*/).
type SearchResult struct {
	Ident       uuid.UUID
	Description string
}

func (s SearchResult) ID() uuid.UUID { return s.Ident }

// MarkupLevel indicates the severity of a Markup marker.
type MarkupLevel int

const (
	MarkupDebugLevel MarkupLevel = iota
	MarkupInfoLevel
	MarkupWarnLevel
	MarkupErrorLevel
)

// Markup is a marker for attaching diagnostic messages to LST nodes.
// It is rendered as a comment in printed output (e.g., /*~~(message: detail)~~>*/).
type Markup struct {
	Ident   uuid.UUID
	Level   MarkupLevel
	Message string
	Detail  string
}

func (m Markup) ID() uuid.UUID { return m.Ident }

func NewSearchResult(description string) SearchResult {
	return SearchResult{Ident: uuid.New(), Description: description}
}

func NewMarkup(level MarkupLevel, message, detail string) Markup {
	return Markup{Ident: uuid.New(), Level: level, Message: message, Detail: detail}
}

// FoundSearchResult attaches a SearchResult marker to the given Markers.
func FoundSearchResult(markers Markers, description string) Markers {
	return AddMarker(markers, NewSearchResult(description))
}

// MarkupWarn attaches a warning-level Markup marker to the given Markers.
func MarkupWarn(markers Markers, message string) Markers {
	return AddMarker(markers, NewMarkup(MarkupWarnLevel, message, ""))
}

// MarkupWarnDetail attaches a warning-level Markup marker with detail to the given Markers.
func MarkupWarnDetail(markers Markers, message, detail string) Markers {
	return AddMarker(markers, NewMarkup(MarkupWarnLevel, message, detail))
}

// MarkupInfo attaches an info-level Markup marker to the given Markers.
func MarkupInfo(markers Markers, message string) Markers {
	return AddMarker(markers, NewMarkup(MarkupInfoLevel, message, ""))
}

// MarkupError attaches an error-level Markup marker to the given Markers.
func MarkupError(markers Markers, message string) Markers {
	return AddMarker(markers, NewMarkup(MarkupErrorLevel, message, ""))
}
