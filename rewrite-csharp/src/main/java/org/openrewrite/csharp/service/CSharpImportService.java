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
package org.openrewrite.csharp.service;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.service.ImportService;
import org.openrewrite.java.tree.J;

import java.util.stream.Stream;

public class CSharpImportService extends ImportService {
    private static final String ATTRIBUTE_SUFFIX = "Attribute";

    @Override
    public <P> JavaVisitor<P> addImportVisitor(@Nullable String packageName, String typeName,
                                             @Nullable String member, @Nullable String alias,
                                             boolean onlyIfReferenced) {
        return noOp();
    }

    @Override
    public <P> JavaVisitor<P> removeImportVisitor(String fullyQualifiedName) {
        return noOp();
    }

    @Override
    public JavaVisitor<ExecutionContext> removeUnusedImportsVisitor() {
        return noOp();
    }

    @Override
    public <J2 extends J> JavaVisitor<ExecutionContext> shortenFullyQualifiedTypeReferencesIn(J2 subtree) {
        return shortenAllFullyQualifiedTypeReferences();
    }

    @Override
    public <J2 extends J> JavaVisitor<ExecutionContext> shortenAllFullyQualifiedTypeReferences() {
        return noOp();
    }

    @Override
    public boolean ignoresImports(Cursor typeName) {
        return isNameAfterAlias(withTypeArguments(typeName));
    }

    @Override
    public @Nullable String shortTypeName(Cursor typeName, String className) {
        if (!className.endsWith(ATTRIBUTE_SUFFIX) || className.equals(ATTRIBUTE_SUFFIX)) {
            return null;
        }
        String shortName = className.substring(0, className.length() - ATTRIBUTE_SUFFIX.length());
        Cursor name = withTypeArguments(typeName);
        if (isNameAfterAlias(name)) {
            name = name.getParentTreeCursor();
        } else if (isAlias(typeName, shortName) || isAlias(typeName, className)) {
            return null;
        }
        Object parent = name.getParentTreeCursor().getValue();
        return parent instanceof J.Annotation &&
               ((J.Annotation) parent).getAnnotationType().getId().equals(((J) name.getValue()).getId()) ? shortName : null;
    }

    private static Cursor withTypeArguments(Cursor typeName) {
        Cursor parent = typeName.getParentTreeCursor();
        return parent.getValue() instanceof J.ParameterizedType &&
               ((J.ParameterizedType) parent.getValue()).getClazz().getId().equals(((J) typeName.getValue()).getId()) ?
                parent : typeName;
    }

    private static boolean isNameAfterAlias(Cursor name) {
        Object parent = name.getParentTreeCursor().getValue();
        return parent instanceof Cs.AliasQualifiedName &&
               ((Cs.AliasQualifiedName) parent).getName().getId().equals(((J) name.getValue()).getId());
    }

    private static boolean isAlias(Cursor scope, String name) {
        return scope.getPathAsStream()
                .flatMap(tree -> tree instanceof Cs.CompilationUnit ? ((Cs.CompilationUnit) tree).getUsings().stream() :
                        tree instanceof Cs.NamespaceDeclaration ? ((Cs.NamespaceDeclaration) tree).getUsings().stream() :
                                Stream.empty())
                .anyMatch(using -> using instanceof Cs.UsingDirective && ((Cs.UsingDirective) using).getAlias() != null &&
                                   name.equals(((Cs.UsingDirective) using).getAlias().getSimpleName()));
    }

    private static <P> JavaVisitor<P> noOp() {
        return new JavaVisitor<P>() {
            @Override
            public @Nullable J visit(@Nullable Tree tree, P ctx) {
                return (J) tree;
            }
        };
    }
}
