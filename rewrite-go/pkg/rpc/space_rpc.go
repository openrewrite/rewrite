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

package rpc

import (
	"github.com/google/uuid"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

func nilableString(s *string) any {
	if s == nil {
		return nil
	}
	return *s
}

// emptyAsNil converts an empty Go string to wire-null, mirroring how Java
// serializes a {@code @Nullable String} field whose value is null. Use this
// for marker fields that are typed `string` on the Go side but `@Nullable`
// on the Java side (where the Java-side empty case is null, not "").
func emptyAsNil(s string) any {
	if s == "" {
		return nil
	}
	return s
}

// spaceRef sends a comment-free Space with at most 50 bytes of whitespace as a ref to its interned
// instance, so each repeat is a ref-only message. Other values go as they are, since a ref stays in
// both peers' tables for the whole connection.
func spaceRef(v any) any {
	s, ok := v.(java.Space)
	if !ok || len(s.Comments()) > 0 || len(s.Whitespace()) > 50 {
		return v
	}
	return AsRef(s)
}

// Matches JavaSender.visitSpace field order: comments (list), whitespace.
func sendSpace(s java.Space, q *SendQueue) {
	q.GetAndSendList(s,
		func(v any) []any {
			sp := v.(java.Space)
			cs := sp.Comments()
			if cs == nil {
				return []any{} // must be empty slice, not nil, so Java gets ADD with empty list
			}
			result := make([]any, len(cs))
			for i, c := range cs {
				result[i] = c
			}
			return result
		},
		func(v any) any {
			c := v.(java.Comment)
			return c.Text + c.Suffix
		},
		func(v any) {
			c := v.(java.Comment)
			// multiline, text, suffix, markers (matching JavaSender.visitSpace comment fields)
			q.GetAndSend(c, func(x any) any { return x.(java.Comment).Multiline }, nil)
			q.GetAndSend(c, func(x any) any { return x.(java.Comment).Text }, nil)
			q.GetAndSend(c, func(x any) any { return x.(java.Comment).Suffix }, nil)
			q.GetAndSend(c, func(x any) any { return x.(java.Comment).Markers },
				func(v any) { SendMarkersCodec(v.(java.Markers), q) })
		})
	q.GetAndSend(s, func(v any) any { return v.(java.Space).Whitespace() }, nil)
}

func receiveSpace(before java.Space, q *ReceiveQueue) java.Space {
	beforeComments := before.Comments()
	commentsAny := make([]any, len(beforeComments))
	for i, c := range beforeComments {
		commentsAny[i] = c
	}
	afterComments := q.ReceiveList(commentsAny, func(v any) any {
		if v == nil {
			return nil
		}
		c := v.(java.Comment)
		c.Multiline = receiveScalar[bool](q, c.Multiline)
		c.Text = receiveScalar[string](q, c.Text)
		c.Suffix = receiveScalar[string](q, c.Suffix)
		// Markers is sent by Java as a codec-wrapped field (state + sub-fields).
		// Use q.Receive to consume the state message first.
		if result := q.Receive(c.Markers, func(v any) any {
			return receiveMarkersCodec(q, v.(java.Markers))
		}); result != nil {
			c.Markers = result.(java.Markers)
		}
		return c
	})

	var comments []java.Comment
	if afterComments != nil {
		comments = make([]java.Comment, len(afterComments))
		for i, v := range afterComments {
			comments[i] = v.(java.Comment)
		}
	}

	whitespace := receiveScalar[string](q, before.Whitespace())
	return java.MakeSpace(comments, whitespace)
}

// Sends: ID (uuid string), then marker entries list as ref.
func SendMarkersCodec(m java.Markers, q *SendQueue) {
	q.GetAndSend(m, func(v any) any { return v.(java.Markers).GetID().String() }, nil)
	// Entries list (as ref) — matches Java's Markers.rpcSend protocol.
	q.GetAndSendListAsRef(m,
		func(v any) []any {
			entries := v.(java.Markers).Entries()
			if entries == nil {
				return []any{}
			}
			result := make([]any, len(entries))
			for i, e := range entries {
				result[i] = e
			}
			return result
		},
		func(v any) any {
			return v.(java.Marker).ID().String()
		},
		func(v any) { sendMarkerCodecFields(v, q) })
}

// fileAttributesFields is the field order org.openrewrite.FileAttributes#rpcSend uses, and the
// number of sub-field messages it emits. Both the marker path and the source-file field path
// (see receiveFileAttributes) depend on it.
var fileAttributesFields = []string{"creationTime", "lastModifiedTime", "lastAccessTime",
	"isReadable", "isWritable", "isExecutable", "size"}

// receiveFileAttributes consumes the sub-fields of a source file's fileAttributes and discards
// them. No Go tree models file attributes, and because the send side reports NO_CHANGE for the
// field, the peer keeps its own value rather than having it overwritten with an empty one.
func receiveFileAttributes(q *ReceiveQueue) {
	q.Receive(nil, func(any) any {
		for range fileAttributesFields {
			q.Receive(nil, nil)
		}
		return nil
	})
}

// receiveChecksum consumes the two sub-fields org.openrewrite.Checksum#rpcSend emits, on the
// same terms as receiveFileAttributes.
func receiveChecksum(q *ReceiveQueue) {
	q.Receive(nil, func(any) any {
		q.Receive(nil, nil) // algorithm
		q.Receive(nil, nil) // value
		return nil
	})
}

// hasGenericMarkerCodec reports whether sendMarkerCodecFields will dispatch
// sub-field messages for a java.GenericMarker with the given Java FQN.
// Markers not listed here have no RpcCodec on either side and must travel
// inline (as the ADD message's Value) so the receiver does not desync waiting
// for sub-fields that never arrive.
func hasGenericMarkerCodec(javaType string) bool {
	switch javaType {
	case "org.openrewrite.Checksum",
		"org.openrewrite.FileAttributes",
		"org.openrewrite.java.marker.OmitBraces",
		"org.openrewrite.java.marker.OmitParentheses",
		"org.openrewrite.java.marker.Semicolon",
		"org.openrewrite.java.marker.NullSafe",
		"org.openrewrite.java.marker.TrailingComma":
		return true
	}
	return false
}

// sendMarkerCodecFields sends the sub-fields for markers that implement RpcCodec on the Java side.
// This must match the field order in each marker's rpcSend method.
func sendMarkerCodecFields(v any, q *SendQueue) {
	switch m := v.(type) {
	case java.ParseExceptionResult:
		// ParseExceptionResult.rpcSend sends: id, parserType, exceptionType, message, treeType
		q.GetAndSend(m, func(x any) any { return x.(java.ParseExceptionResult).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(java.ParseExceptionResult).ParserType }, nil)
		q.GetAndSend(m, func(x any) any { return x.(java.ParseExceptionResult).ExceptionType }, nil)
		q.GetAndSend(m, func(x any) any { return x.(java.ParseExceptionResult).Message }, nil)
		q.GetAndSend(m, func(x any) any { return nilableString(x.(java.ParseExceptionResult).TreeType) }, nil)
	case java.SearchResult:
		// SearchResult.rpcSend sends: id (UUID string), description (nullable string)
		q.GetAndSend(m, func(x any) any { return x.(java.SearchResult).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return emptyAsNil(x.(java.SearchResult).Description) }, nil)
	case java.Markup:
		// Markup.rpcSend sends: id (UUID string), message, detail (nullable string)
		q.GetAndSend(m, func(x any) any { return x.(java.Markup).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(java.Markup).Message }, nil)
		q.GetAndSend(m, func(x any) any { return emptyAsNil(x.(java.Markup).Detail) }, nil)
	case java.RecipesThatMadeChanges:
		sendRecipesThatMadeChanges(m, q)
	case java.DimensionAnnotations:
		sendDimensionAnnotations(m, q)
	case golang.GroupedImport:
		// GroupedImport.rpcSend sends: id (UUID string), before Space
		q.GetAndSend(m, func(x any) any { return x.(golang.GroupedImport).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return spaceRef(x.(golang.GroupedImport).Before) },
			func(v any) { sendSpace(v.(java.Space), q) })
	case golang.ImportBlock:
		// ImportBlock.rpcSend sends: id, closePrevious, before Space, grouped, groupedBefore Space
		q.GetAndSend(m, func(x any) any { return x.(golang.ImportBlock).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.ImportBlock).ClosePrevious }, nil)
		q.GetAndSend(m, func(x any) any { return spaceRef(x.(golang.ImportBlock).Before) },
			func(v any) { sendSpace(v.(java.Space), q) })
		q.GetAndSend(m, func(x any) any { return x.(golang.ImportBlock).Grouped }, nil)
		q.GetAndSend(m, func(x any) any { return spaceRef(x.(golang.ImportBlock).GroupedBefore) },
			func(v any) { sendSpace(v.(java.Space), q) })
	case golang.ShortVarDecl:
		q.GetAndSend(m, func(x any) any { return x.(golang.ShortVarDecl).Ident.String() }, nil)
	case golang.VarKeyword:
		q.GetAndSend(m, func(x any) any { return x.(golang.VarKeyword).Ident.String() }, nil)
	case golang.ConstDecl:
		q.GetAndSend(m, func(x any) any { return x.(golang.ConstDecl).Ident.String() }, nil)
	case golang.GroupedSpec:
		q.GetAndSend(m, func(x any) any { return x.(golang.GroupedSpec).Ident.String() }, nil)
	case golang.InterfaceMethod:
		q.GetAndSend(m, func(x any) any { return x.(golang.InterfaceMethod).Ident.String() }, nil)
	case golang.TypeSwitchGuard:
		q.GetAndSend(m, func(x any) any { return x.(golang.TypeSwitchGuard).Ident.String() }, nil)
	case golang.ImplicitForClauses:
		q.GetAndSend(m, func(x any) any { return x.(golang.ImplicitForClauses).Ident.String() }, nil)
	case golang.Builtin:
		q.GetAndSend(m, func(x any) any { return x.(golang.Builtin).Ident.String() }, nil)
	case golang.StructTag:
		// StructTag.rpcSend sends: id (UUID string), tag valueSource (string)
		q.GetAndSend(m, func(x any) any { return x.(golang.StructTag).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.StructTag).Tag.Source }, nil)
	case golang.TrailingComma:
		// TrailingComma.rpcSend sends: id (UUID string), before Space, after Space
		q.GetAndSend(m, func(x any) any { return x.(golang.TrailingComma).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return spaceRef(x.(golang.TrailingComma).Before) },
			func(v any) { sendSpace(v.(java.Space), q) })
		q.GetAndSend(m, func(x any) any { return spaceRef(x.(golang.TrailingComma).After) },
			func(v any) { sendSpace(v.(java.Space), q) })
	case golang.ChanDirMarker:
		// ChanDirMarker.rpcSend sends: id (UUID string), before Space
		q.GetAndSend(m, func(x any) any { return x.(golang.ChanDirMarker).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return spaceRef(x.(golang.ChanDirMarker).Before) },
			func(v any) { sendSpace(v.(java.Space), q) })
	case golang.PartialTypeAttribution:
		// PartialTypeAttribution.rpcSend sends: id (UUID string), reason (string)
		q.GetAndSend(m, func(x any) any { return x.(golang.PartialTypeAttribution).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.PartialTypeAttribution).Reason }, nil)
	case golang.BuildConstraint:
		// BuildConstraint.rpcSend sends: id (UUID string), constraint, goos, goarch
		q.GetAndSend(m, func(x any) any { return x.(golang.BuildConstraint).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.BuildConstraint).Constraint }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.BuildConstraint).GOOS }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.BuildConstraint).GOARCH }, nil)
	case golang.StructTagQuote:
		// StructTagQuote.rpcSend sends: id (UUID string), quote, value, valueSource
		q.GetAndSend(m, func(x any) any { return x.(golang.StructTagQuote).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.StructTagQuote).Quote }, nil)
		q.GetAndSend(m, func(x any) any { return emptyAsNil(x.(golang.StructTagQuote).Value) }, nil)
		q.GetAndSend(m, func(x any) any { return emptyAsNil(x.(golang.StructTagQuote).ValueSource) }, nil)
	case golang.Semicolon:
		// Semicolon.rpcSend sends: id (UUID string)
		q.GetAndSend(m, func(x any) any { return x.(golang.Semicolon).Ident.String() }, nil)
	case golang.GoProject:
		// GoProject.rpcSend sends: id (UUID string), projectName (string), modulePath (string, nullable)
		q.GetAndSend(m, func(x any) any { return x.(golang.GoProject).Ident.String() }, nil)
		q.GetAndSend(m, func(x any) any { return x.(golang.GoProject).ProjectName }, nil)
		q.GetAndSend(m, func(x any) any { return emptyAsNil(x.(golang.GoProject).ModulePath) }, nil)
	case golang.GoResolutionResult:
		// Field order mirrors Java's GoResolutionResult#rpcSend exactly;
		// see go_resolution_result_codec.go for the per-field commentary.
		sendGoResolutionResult(m, q)
	case java.GenericMarker:
		// Send codec sub-fields matching what Java expects
		d := m.Data
		switch m.JavaType {
		case "org.openrewrite.Checksum":
			q.GetAndSend(m, func(_ any) any {
				if d != nil {
					return d["algorithm"]
				}
				return ""
			}, nil)
			q.GetAndSend(m, func(_ any) any {
				if d != nil {
					return d["value"]
				}
				return nil
			}, nil)
		case "org.openrewrite.FileAttributes":
			for _, key := range fileAttributesFields {
				k := key
				q.GetAndSend(m, func(_ any) any {
					if d != nil {
						return d[k]
					}
					return nil
				}, nil)
			}
		case "org.openrewrite.java.marker.OmitBraces",
			"org.openrewrite.java.marker.OmitParentheses",
			"org.openrewrite.java.marker.Semicolon":
			q.GetAndSend(m, func(_ any) any {
				if d != nil {
					return d["id"]
				}
				return ""
			}, nil)
		case "org.openrewrite.java.marker.NullSafe",
			"org.openrewrite.java.marker.TrailingComma":
			q.GetAndSend(m, func(_ any) any {
				if d != nil {
					return d["id"]
				}
				return ""
			}, nil)
			q.GetAndSend(m, func(_ any) any { return nil }, nil) // Space
		default:
			// Unknown marker type — no sub-fields to send
		}
	default:
		// Non-Go, non-Generic markers have no sub-fields
	}
}

func receiveMarkersCodec(q *ReceiveQueue, before java.Markers) java.Markers {
	beforeID := before.GetID()
	idStr := receiveScalar[string](q, beforeID.String())
	id := beforeID
	if idStr != "" && idStr != beforeID.String() {
		if parsed, err := uuid.Parse(idStr); err == nil {
			id = parsed
		}
	}
	// Entries list
	var beforeAny []any
	if beforeEntries := before.Entries(); beforeEntries != nil {
		beforeAny = make([]any, len(beforeEntries))
		for i, e := range beforeEntries {
			beforeAny[i] = e
		}
	}
	receiveFields := func(v any) any {
		// Markers that implement RpcCodec on the Java side send sub-fields.
		// We dispatch based on the concrete Go type created by the factory.
		switch m := v.(type) {
		case java.ParseExceptionResult:
			// ParseExceptionResult.rpcReceive: id, parserType, exceptionType, message, treeType
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.ParserType = receiveScalar[string](q, m.ParserType)
			m.ExceptionType = receiveScalar[string](q, m.ExceptionType)
			m.Message = receiveScalar[string](q, m.Message)
			treeTypeVal := q.Receive(nilableString(m.TreeType), nil)
			if treeTypeVal != nil {
				s := treeTypeVal.(string)
				m.TreeType = &s
			} else {
				m.TreeType = nil
			}
			return m
		case java.SearchResult:
			// SearchResult.rpcSend sends: id (UUID string), description (nullable string)
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Description = receiveNullableString(q, m.Description)
			return m
		case java.Markup:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Message = receiveScalar[string](q, m.Message)
			m.Detail = receiveNullableString(q, m.Detail)
			return m
		case java.RecipesThatMadeChanges:
			return receiveRecipesThatMadeChanges(m, q)
		case java.DimensionAnnotations:
			return receiveDimensionAnnotations(m, q)
		case golang.GroupedImport:
			// GroupedImport.rpcSend sends: id (UUID string), before Space
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Before = receiveValue(q, m.Before, func(s java.Space) any { return receiveSpace(s, q) })
			return m
		case golang.ImportBlock:
			// ImportBlock.rpcReceive: id, closePrevious, before, grouped, groupedBefore
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.ClosePrevious = receiveScalar[bool](q, m.ClosePrevious)
			m.Before = receiveValue(q, m.Before, func(s java.Space) any { return receiveSpace(s, q) })
			m.Grouped = receiveScalar[bool](q, m.Grouped)
			m.GroupedBefore = receiveValue(q, m.GroupedBefore, func(s java.Space) any { return receiveSpace(s, q) })
			return m
		case golang.ShortVarDecl:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.VarKeyword:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.ConstDecl:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.GroupedSpec:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.InterfaceMethod:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.TypeSwitchGuard:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.ImplicitForClauses:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.Builtin:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.StructTag:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			// Java now sends just the valueSource string instead of the full Literal.
			// Receive it and reconstruct the Literal with the updated source.
			var beforeSource string
			if m.Tag != nil {
				beforeSource = m.Tag.Source
			}
			valueSource := receiveScalar[string](q, beforeSource)
			if m.Tag != nil {
				tag := *m.Tag
				tag.Source = valueSource
				m.Tag = &tag
			} else {
				m.Tag = &java.Literal{
					ID:     uuid.New(),
					Source: valueSource,
				}
			}
			return m
		case golang.PartialTypeAttribution:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Reason = receiveScalar[string](q, m.Reason)
			return m
		case golang.BuildConstraint:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Constraint = receiveScalar[string](q, m.Constraint)
			m.GOOS = receiveScalar[string](q, m.GOOS)
			m.GOARCH = receiveScalar[string](q, m.GOARCH)
			return m
		case golang.StructTagQuote:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Quote = receiveScalar[string](q, m.Quote)
			m.Value = receiveNullableString(q, m.Value)
			m.ValueSource = receiveNullableString(q, m.ValueSource)
			return m
		case golang.TrailingComma:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Before = receiveValue(q, m.Before, func(s java.Space) any { return receiveSpace(s, q) })
			m.After = receiveValue(q, m.After, func(s java.Space) any { return receiveSpace(s, q) })
			return m
		case golang.ChanDirMarker:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.Before = receiveValue(q, m.Before, func(s java.Space) any { return receiveSpace(s, q) })
			return m
		case golang.Semicolon:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			return m
		case golang.GoProject:
			idStr := receiveScalar[string](q, m.Ident.String())
			if idStr != "" {
				if parsed, err := uuid.Parse(idStr); err == nil {
					m.Ident = parsed
				}
			}
			m.ProjectName = receiveScalar[string](q, m.ProjectName)
			m.ModulePath = receiveNullableString(q, m.ModulePath)
			return m
		case golang.GoResolutionResult:
			return receiveGoResolutionResult(m, q)
		case java.GenericMarker:
			// Read codec sub-fields based on the original Java marker type.
			// Each Java marker's rpcSend sends specific sub-fields that we must consume.
			switch m.JavaType {
			case "org.openrewrite.Checksum":
				m.Data = map[string]any{
					"algorithm": receiveScalar[string](q, ""),
					"value":     q.Receive(nil, nil),
				}
			case "org.openrewrite.FileAttributes":
				m.Data = map[string]any{}
				for _, key := range fileAttributesFields {
					m.Data[key] = q.Receive(nil, nil)
				}
			case "org.openrewrite.java.marker.OmitBraces",
				"org.openrewrite.java.marker.OmitParentheses",
				"org.openrewrite.java.marker.Semicolon":
				// These markers send only id
				m.Data = map[string]any{
					"id": receiveScalar[string](q, ""),
				}
			case "org.openrewrite.java.marker.NullSafe",
				"org.openrewrite.java.marker.TrailingComma":
				// These send id + a Space
				m.Data = map[string]any{
					"id": receiveScalar[string](q, ""),
				}
				q.Receive(nil, func(v any) any { return receiveSpace(v.(java.Space), q) })
			default:
				// Unknown marker type — no sub-fields to read.
				// If this causes queue misalignment, the marker type needs
				// to be added to the cases above.
			}
			return m
		default:
			return v
		}
	}
	q.readingMarkers = true
	afterAny := q.ReceiveList(beforeAny, func(v any) any {
		// what a marker holds is read as anywhere else
		q.readingMarkers = false
		defer func() { q.readingMarkers = true }()
		return receiveFields(v)
	})
	q.readingMarkers = false
	var entries []java.Marker
	if afterAny != nil {
		entries = make([]java.Marker, len(afterAny))
		for i, v := range afterAny {
			entries[i] = heldMarker(before, v.(java.Marker))
		}
	}
	return java.MakeMarkers(id, entries)
}

// heldMarker swaps the RpcMarker that Java returns for a marker it has no
// class for with the marker it stands for, when that one is still held here.
func heldMarker(before java.Markers, received java.Marker) java.Marker {
	standIn, ok := received.(java.GenericMarker)
	if !ok || standIn.JavaType != rpcMarkerJavaType {
		return received
	}
	for _, held := range before.Entries() {
		if _, generic := held.(java.GenericMarker); !generic && held.ID() == standIn.Ident {
			return held
		}
	}
	return received
}
