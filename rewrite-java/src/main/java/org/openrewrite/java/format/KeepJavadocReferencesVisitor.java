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
package org.openrewrite.java.format;

import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.JavadocVisitor;
import org.openrewrite.java.tree.Javadoc;

/**
 * Leaves references such as {@code #hasOption(String opt)} as they are. They are stored as method calls, but the rules
 * for spaces in calls would join the type and the name of a parameter.
 */
class KeepJavadocReferencesVisitor<P> extends JavadocVisitor<P> {
    KeepJavadocReferencesVisitor(JavaVisitor<P> javaVisitor) {
        super(javaVisitor);
    }

    @Override
    public Javadoc visitReference(Javadoc.Reference reference, P p) {
        return reference;
    }
}
