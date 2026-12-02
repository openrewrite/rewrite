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
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * A local name resolved by Prism's lexical table and depth. The binding and scope
 * ids survive LST serialization; they do not describe a runtime value or type.
 * The marker id identifies one compiler occurrence. Ruby expression-statement
 * wrappers delegate markers to their expression, so whole-tree collectors must
 * deduplicate occurrences by marker id.
 */
@Value
@With
public class LocalVariableBinding implements Marker {
    UUID id;
    UUID bindingId;
    UUID scopeId;
    String name;
    Role role;
    int depth;

    public enum Role {
        Read, Write, ReadWrite, Parameter, KeywordParameter, BlockLocal, ImplicitParameter
    }
}
