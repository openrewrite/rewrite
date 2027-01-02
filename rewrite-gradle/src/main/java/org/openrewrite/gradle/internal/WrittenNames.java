/*
 * Copyright 2027 the original author or authors.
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

import org.openrewrite.SourceFile;
import org.openrewrite.Cursor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.toml.TomlVisitor;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The names that the files of a build write. A dependency of a project whose name is in none of them comes from a plugin.
 */
class WrittenNames {
    private final Set<Path> files = new HashSet<>();
    private final Set<String> names = new HashSet<>();
    private final Map<String, Set<String>> toolVersions = new HashMap<>();
    private boolean strictLocking;

    void scan(SourceFile file) {
        String path = file.getSourcePath().toString();
        if (file instanceof JavaSourceFile) {
            // Code in buildSrc can declare dependencies too
            if ((path.endsWith(".gradle") || path.endsWith(".gradle.kts") || file.getSourcePath().startsWith("buildSrc")) &&
                files.add(file.getSourcePath())) {
                new JavaVisitor<Integer>() {
                    @Override
                    public J visitLiteral(J.Literal literal, Integer p) {
                        if (literal.getValue() instanceof String) {
                            add((String) literal.getValue());
                        }
                        return literal;
                    }

                    @Override
                    public J visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        // kotlin("reflect") is org.jetbrains.kotlin:kotlin-reflect
                        if ("kotlin".equals(method.getSimpleName()) && method.getArguments().get(0) instanceof J.Literal) {
                            names.add("kotlin-" + ((J.Literal) method.getArguments().get(0)).getValue());
                        }
                        Expression argument = method.getArguments().size() == 1 ? method.getArguments().get(0) : null;
                        if (argument != null && !(argument instanceof J.Empty)) {
                            if ("useJUnitJupiter".equals(method.getSimpleName())) {
                                addToolVersion("junit-jupiter", argument);
                            } else if ("set".equals(method.getSimpleName()) && method.getSelect() != null) {
                                addSetting(method.getSelect(), argument, getCursor());
                            } else if (method.getSelect() == null) {
                                addSetting(method.getName(), argument, getCursor());
                            }
                        }
                        return super.visitMethodInvocation(method, p);
                    }

                    @Override
                    public J visitAssignment(J.Assignment assignment, Integer p) {
                        addSetting(assignment.getVariable(), assignment.getAssignment(), getCursor());
                        return super.visitAssignment(assignment, p);
                    }

                    @Override
                    public J visitIdentifier(J.Identifier identifier, Integer p) {
                        strictLocking |= "STRICT".equals(identifier.getSimpleName());
                        return identifier;
                    }
                }.visit(file, 0);
            }
        } else if (file instanceof Toml.Document && files.add(file.getSourcePath())) {
            new TomlVisitor<Integer>() {
                @Override
                public Toml visitLiteral(Toml.Literal literal, Integer p) {
                    add(String.valueOf(literal.getValue()));
                    return literal;
                }
            }.visit(file, 0);
        }
    }

    private void addSetting(Expression setting, Expression value, Cursor cursor) {
        String name = setting instanceof J.Identifier ? ((J.Identifier) setting).getSimpleName() :
                setting instanceof J.FieldAccess ? ((J.FieldAccess) setting).getSimpleName() : "";
        if ("toolVersion".equals(name) || "version".equals(name)) {
            // spotbugs { toolVersion = '4.9.3' } or spotbugs.toolVersion = '4.9.3'
            Expression of = setting instanceof J.FieldAccess ? ((J.FieldAccess) setting).getTarget() : null;
            J.MethodInvocation block = cursor.getParentOrThrow().firstEnclosing(J.MethodInvocation.class);
            String tool = of instanceof J.Identifier ? ((J.Identifier) of).getSimpleName() : block == null ? "" : block.getSimpleName();
            boolean unnamed = tool.isEmpty() || "configure".equals(tool) || "withType".equals(tool);
            if (!unnamed) {
                addToolVersion(tool, value);
            } else if ("toolVersion".equals(name)) {
                addToolVersion("", value);
            }
        } else if (name.endsWith("Version")) {
            addToolVersion(name.substring(0, name.length() - "Version".length()), value);
        }
    }

    private void addToolVersion(String tool, Expression version) {
        Object value = version instanceof J.Literal ? ((J.Literal) version).getValue() : null;
        toolVersions.computeIfAbsent(tool.toLowerCase(Locale.ROOT), k -> new HashSet<>()).add(value instanceof String ? (String) value : "");
    }

    private void add(String text) {
        for (String name : text.split("[:@\\s]+")) {
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
    }

    boolean contains(String artifactId) {
        return names.contains(artifactId);
    }

    /**
     * The versions that the build sets for the tool that an artifact is part of. One that isn't written as text is empty.
     */
    Set<String> getToolVersions(String artifactId) {
        Set<String> versions = new HashSet<>();
        toolVersions.forEach((tool, set) -> {
            if (artifactId.toLowerCase(Locale.ROOT).contains(tool)) {
                versions.addAll(set);
            }
        });
        return versions;
    }

    /**
     * Whether the build fails for a locked configuration that the lockfile doesn't have.
     */
    boolean isLockingStrict() {
        return strictLocking;
    }
}
