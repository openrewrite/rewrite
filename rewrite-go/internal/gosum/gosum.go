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

// Package gosum relates go.sum checksums to resolved dependencies.
package gosum

import "github.com/openrewrite/rewrite/rewrite-go/pkg/tree/golang"

// AttachHashes returns deps with the hashes fromSum records for each
// module@version. go.sum records a replaced module's hashes under its replacement,
// so they are not attached.
func AttachHashes(deps, fromSum []golang.GoResolvedDependency) []golang.GoResolvedDependency {
	byRef := make(map[golang.GoModuleRef]golang.GoResolvedDependency, len(fromSum))
	for _, s := range fromSum {
		byRef[golang.GoModuleRef{ModulePath: s.ModulePath, Version: s.Version}] = s
	}
	out := make([]golang.GoResolvedDependency, 0, len(deps))
	for _, d := range deps {
		s := byRef[golang.GoModuleRef{ModulePath: d.ModulePath, Version: d.Version}]
		d.ModuleHash = s.ModuleHash
		d.GoModHash = s.GoModHash
		out = append(out, d)
	}
	return out
}
