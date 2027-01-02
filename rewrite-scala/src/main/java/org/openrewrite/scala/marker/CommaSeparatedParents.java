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
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * Marks the {@code implements} container of a class whose parents are separated by commas, as in
 * {@code class A extends B, C}. The printer writes {@code with} between parents otherwise.
 */
@Value
@With
public class CommaSeparatedParents implements Marker {
    UUID id;

    public static CommaSeparatedParents create() {
        return new CommaSeparatedParents(Tree.randomId());
    }
}
