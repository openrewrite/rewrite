/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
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
	"reflect"

	"github.com/google/uuid"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

const dimensionAnnotationsType = "org.openrewrite.java.marker.DimensionAnnotations"

func init() {
	RegisterValueType(reflect.TypeOf(java.DimensionAnnotations{}), dimensionAnnotationsType)
	RegisterFactory(dimensionAnnotationsType, func() any { return java.DimensionAnnotations{} })
}

// sendDimensionAnnotations matches DimensionAnnotations.rpcSend field order: id, annotations.
func sendDimensionAnnotations(m java.DimensionAnnotations, q *SendQueue) {
	q.GetAndSend(m, func(x any) any { return x.(java.DimensionAnnotations).Ident.String() }, nil)
	sender := NewGoSender()
	q.GetAndSendList(m,
		func(x any) []any {
			annotations := x.(java.DimensionAnnotations).Annotations
			result := make([]any, len(annotations))
			for i, a := range annotations {
				result[i] = a
			}
			return result
		},
		func(x any) any { return extractID(x) },
		func(x any) { sender.Visit(x.(java.Tree), q) })
}

func receiveDimensionAnnotations(m java.DimensionAnnotations, q *ReceiveQueue) java.DimensionAnnotations {
	idStr := receiveScalar[string](q, m.Ident.String())
	if parsed, err := uuid.Parse(idStr); err == nil {
		m.Ident = parsed
	}
	receiver := NewGoReceiver()
	m.Annotations = receiveTypedListNonNil(q, m.Annotations,
		func(x any) any { return receiver.Visit(x.(java.Tree), q) },
		coerceAnnotation, annotationIsNil)
	return m
}
