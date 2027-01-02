/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.groovy.format;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Tree;
import org.openrewrite.groovy.marker.MultiVariable;
import org.openrewrite.java.tree.J;

public class NormalizeFormatVisitor<P> extends org.openrewrite.java.format.NormalizeFormatVisitor<P> {
    public NormalizeFormatVisitor(@Nullable Tree stopAfter) {
        super(stopAfter);
    }

    /**
     * The type of the second variable in `int a, b` follows the comma, so its whitespace stays there.
     */
    @Override
    protected boolean startsWithType(J.VariableDeclarations variables) {
        return !variables.getMarkers().findFirst(MultiVariable.class).isPresent();
    }
}
