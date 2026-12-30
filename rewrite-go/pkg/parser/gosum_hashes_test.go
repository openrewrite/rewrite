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

package parser

import (
	"testing"

	"github.com/stretchr/testify/assert"

	"github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"
)

func TestAttachGoSumHashes(t *testing.T) {
	deps := []golang.GoResolvedDependency{
		{ModulePath: "github.com/a/b", Version: "v1.0.0", Indirect: true, ModuleGoVersion: "1.20",
			Deps: []golang.GoModuleRef{{ModulePath: "github.com/c/d", Version: "v2.0.0"}}},
		{ModulePath: "github.com/c/d", Version: "v2.0.0", ReplacePath: "github.com/c/d", ReplaceVersion: "v2.1.0"},
	}
	fromSum := []golang.GoResolvedDependency{
		{ModulePath: "github.com/a/b", Version: "v0.9.0", ModuleHash: "h1:stale="},
		{ModulePath: "github.com/a/b", Version: "v1.0.0", ModuleHash: "h1:mod=", GoModHash: "h1:gomod="},
		{ModulePath: "github.com/c/d", Version: "v2.1.0", ModuleHash: "h1:replacement="},
	}

	withHashes := deps[0]
	withHashes.ModuleHash = "h1:mod="
	withHashes.GoModHash = "h1:gomod="
	assert.Equal(t, []golang.GoResolvedDependency{withHashes, deps[1]}, AttachGoSumHashes(deps, fromSum))
	assert.Equal(t, []golang.GoResolvedDependency{}, AttachGoSumHashes(nil, fromSum))
}
