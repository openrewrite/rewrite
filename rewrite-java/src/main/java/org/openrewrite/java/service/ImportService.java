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
package org.openrewrite.java.service;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Incubating;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.AddImport;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.RemoveImport;
import org.openrewrite.java.RemoveUnusedImports;
import org.openrewrite.java.ShortenFullyQualifiedTypeReferences;
import org.openrewrite.java.tree.J;

@Incubating(since = "8.2.0")
public class ImportService {

    public <P> JavaVisitor<P> addImportVisitor(@Nullable String packageName,
                                               String typeName,
                                               @Nullable String member,
                                               @Nullable String alias,
                                               boolean onlyIfReferenced) {
        return new AddImport<>(packageName, typeName, member,  alias, onlyIfReferenced);
    }

    public <P> JavaVisitor<P> removeImportVisitor(String fullyQualifiedName) {
        return new RemoveImport<>(fullyQualifiedName);
    }

    public TreeVisitor<?, ExecutionContext> removeUnusedImportsVisitor() {
        return new RemoveUnusedImports().getVisitor();
    }

    /**
     * Whether the language keeps its imports among the statements rather than in
     * {@link org.openrewrite.java.tree.JavaSourceFile#getImports()}. Such a language exposes no
     * {@link J.Import}, so callers that would otherwise walk that list have to route the edit
     * through this service instead.
     */
    public boolean usesStatementBasedImports() {
        return false;
    }

    /**
     * Whether the type name at the cursor is written where imports don't apply, as after C#'s {@code global::}, so that
     * only the fully qualified name of another type can replace it.
     */
    public boolean ignoresImports(Cursor typeName) {
        return false;
    }

    /**
     * The shorter name that also refers to a class at the cursor, or {@code null} if the language has none there. A C#
     * attribute can be written {@code [Obsolete]} for the class {@code ObsoleteAttribute}.
     */
    public @Nullable String shortTypeName(Cursor typeName, String className) {
        return null;
    }

    public <J2 extends J> JavaVisitor<ExecutionContext> shortenAllFullyQualifiedTypeReferences() {
        return new ShortenFullyQualifiedTypeReferences().getVisitor();
    }

    public <J2 extends J> JavaVisitor<ExecutionContext> shortenFullyQualifiedTypeReferencesIn(J2 subtree) {
        return ShortenFullyQualifiedTypeReferences.modifyOnly(subtree);
    }
}
