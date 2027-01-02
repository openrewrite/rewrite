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
package org.openrewrite.gradle.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.kotlin.marker.IndexedAccess;
import org.openrewrite.kotlin.tree.K;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;

/**
 * Finds the Gradle property or version catalog entry that an expression reads.
 */
public final class VersionRead {
    private static final Pattern CATALOG_VERSION = Pattern.compile("(\\w+)\\.versions\\.([\\w.]+)");
    private static final Path DEFAULT_CATALOG = Paths.get("gradle", "libs.versions.toml");

    private VersionRead() {
    }

    /**
     * @return the name of the Gradle property, or a name like {@code libs.versions.guava} for a catalog's version. A
     * variable is followed to what it was set from. Null when the expression reads neither.
     */
    public static @Nullable String nameOf(@Nullable J expression, Cursor cursor) {
        if (expression instanceof J.Identifier) {
            return read(initializer(((J.Identifier) expression).getSimpleName(), cursor), false, cursor);
        }
        return read(expression, false, cursor);
    }

    /**
     * @param alias a name in the {@code [versions]} table of the catalog file.
     * @return the name that {@link #nameOf} gives a read of it.
     */
    public static String catalogVersion(Path catalogFile, String alias) {
        String catalog = isDefaultCatalog(catalogFile) ? "libs" : CatalogFileNames.catalogName(catalogFile);
        return catalog + ".versions." + alias.replace('-', '.').replace('_', '.');
    }

    /**
     * @return whether this is the file that Gradle itself loads as the catalog {@code libs}.
     */
    public static boolean isDefaultCatalog(Path file) {
        return file.endsWith(DEFAULT_CATALOG);
    }

    private static @Nullable String read(@Nullable J expression, boolean provider, Cursor cursor) {
        if (expression instanceof J.Parentheses) {
            return read(((J.Parentheses<?>) expression).getTree(), provider, cursor);
        }
        if (expression instanceof J.TypeCast) {
            return read(((J.TypeCast) expression).getExpression(), provider, cursor);
        }
        if (expression instanceof J.FieldAccess) {
            J.FieldAccess field = (J.FieldAccess) expression;
            if ("orNull".equals(field.getSimpleName())) {
                return read(field.getTarget(), true, cursor);
            }
            // Without a provider around it, this could be a map the script declares
            Matcher version = CATALOG_VERSION.matcher(field.printTrimmed(cursor));
            return provider && version.matches() ? version.group() : null;
        }
        if (expression instanceof G.Binary && ((G.Binary) expression).getOperator() == G.Binary.Type.Access) {
            return extraProperty(((G.Binary) expression).getLeft(), ((G.Binary) expression).getRight());
        }
        if (!(expression instanceof J.MethodInvocation)) {
            return null;
        }
        J.MethodInvocation call = (J.MethodInvocation) expression;
        if (call.getMarkers().findFirst(IndexedAccess.class).isPresent()) {
            return extraProperty(call.getSelect(), call.getArguments().get(0));
        }
        switch (call.getSimpleName()) {
            case "property":
            case "findProperty":
            case "gradleProperty":
                Expression name = call.getArguments().get(0);
                return name instanceof J.Literal && ((J.Literal) name).getValue() instanceof String ?
                        (String) ((J.Literal) name).getValue() : null;
            case "get":
            case "getOrNull":
            case "getOrElse":
                return read(call.getSelect(), true, cursor);
            case "asProvider":
            case "toString":
                return read(call.getSelect(), provider, cursor);
            default:
                return null;
        }
    }

    /**
     * The name that {@code ext['name']}, {@code extra["name"]} or {@code properties['name']} reads, all of which include
     * the Gradle properties.
     */
    private static @Nullable String extraProperty(@Nullable Expression properties, Expression name) {
        String container = properties instanceof J.Identifier ? ((J.Identifier) properties).getSimpleName() :
                properties instanceof J.FieldAccess ? ((J.FieldAccess) properties).getSimpleName() : null;
        return ("ext".equals(container) || "extra".equals(container) || "properties".equals(container)) &&
               name instanceof J.Literal && ((J.Literal) name).getValue() instanceof String ?
                (String) ((J.Literal) name).getValue() : null;
    }

    private static @Nullable Expression initializer(String variable, Cursor cursor) {
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            for (Statement statement : statements(c.getValue())) {
                if (statement instanceof K.Property) {
                    statement = ((K.Property) statement).getVariableDeclarations();
                }
                if (statement instanceof J.VariableDeclarations) {
                    for (J.VariableDeclarations.NamedVariable declared : ((J.VariableDeclarations) statement).getVariables()) {
                        if (variable.equals(declared.getSimpleName())) {
                            return declared.getInitializer();
                        }
                    }
                }
            }
        }
        return null;
    }

    private static List<Statement> statements(Object tree) {
        return tree instanceof J.Block ? ((J.Block) tree).getStatements() :
                tree instanceof G.CompilationUnit ? ((G.CompilationUnit) tree).getStatements() : emptyList();
    }
}
