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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * A hash label or keyword argument whose semantic value was omitted in source.
 * The value remains traversable and prints explicitly when it no longer matches its key.
 * A changed method name also prints explicitly, to preserve dispatch if its new name is a local.
 */
@Value
@With
public class ImplicitValue implements Marker {
    UUID id;

    String name;

    /**
     * Original quoted pattern key, including delimiters and escapes. Its decoded name is
     * {@link #name}; changing either the spelling or the value must print the value explicitly.
     * Null for ordinary shorthand and for trees serialized before this field was added.
     */
    @Nullable
    @JsonInclude(JsonInclude.Include.NON_NULL)
    String keySource;

    public ImplicitValue(UUID id, String name) {
        this(id, name, null);
    }

    @JsonCreator
    public ImplicitValue(UUID id, String name, @Nullable String keySource) {
        this.id = id;
        this.name = name;
        this.keySource = keySource;
    }
}
