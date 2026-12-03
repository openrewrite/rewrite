/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.ruby.marker;

import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * A compiler lexical scope, with parent capture only for blocks and lambdas.
 * Check the program's unresolved count for unrepresented local or call occurrences before renaming bindings.
 */
@Value
@With
public class LocalScope implements Marker {
    UUID id;
    UUID scopeId;
    @Nullable UUID parentScopeId;
    Kind kind;
    int startOffset;
    int unresolvedReferences;

    public enum Kind {
        Program, Method, Class, Module, SingletonClass, Block, Lambda
    }
}
