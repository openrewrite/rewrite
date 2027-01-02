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
package org.openrewrite.scala.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * Marks an argument list that opens with {@code using}, as in {@code sorted(using ord)}.
 * <p>
 * {@code prefix} is the space between the {@code (} and the keyword. {@code suffix} is the space after the keyword,
 * which is kept apart from the first argument's prefix so that replacing that argument can't join it to the keyword.
 */
@Value
@With
public class UsingArguments implements Marker {
    UUID id;
    Space prefix;
    Space suffix;

    public static UsingArguments create(Space prefix, Space suffix) {
        return new UsingArguments(Tree.randomId(), prefix, suffix);
    }
}
