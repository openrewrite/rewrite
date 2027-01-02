/*
 * Copyright 2023 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.kotlin.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.internal.ToBeRemoved;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Marker;

import java.util.UUID;

@Deprecated
@ToBeRemoved(after = "2027-07-02", reason = "Unused, but check whether stored LSTs still contain it")
@Value
@With
public class AnnotationCallSite implements Marker {
    UUID id;
    String name;
    Space suffix;

    public AnnotationCallSite(UUID id, String name, Space suffix) {
        this.id = id;
        this.name = name;
        this.suffix = suffix;
    }
}
