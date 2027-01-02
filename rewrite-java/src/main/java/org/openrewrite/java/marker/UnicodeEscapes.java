/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.java.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * Java code can write any character as a unicode escape, such as {@code p\\u0028x)} for {@code p(x)}. The tree has the
 * characters that the escapes stand for. This marks the smallest element around an escape, so that the element prints as
 * it was written. What a recipe changes prints without escapes, which is the same code to the compiler.
 */
@Value
@With
public class UnicodeEscapes implements Marker {
    UUID id;

    /**
     * The element as it was written, with its prefix.
     */
    String text;
}
