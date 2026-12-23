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

package rpc

import (
	"testing"

	"github.com/stretchr/testify/assert"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/java"
)

func TestCharLiteralFromJavaArrivesAsItsCodePoint(t *testing.T) {
	// when
	got := roundTripNode(t,
		&java.Literal{Value: "[", Source: "'['", Type: &java.JavaTypePrimitive{Keyword: "char"}},
		&java.Literal{},
	).(*java.Literal)

	// then
	assert.Equal(t, int64('['), got.Value)
}
