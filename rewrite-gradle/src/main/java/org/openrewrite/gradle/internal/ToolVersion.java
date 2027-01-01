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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.gradle.trait.ExtraProperty;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.*;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;

/**
 * The version of the tool that a plugin such as {@code checkstyle} or {@code jacoco} downloads, set as its
 * extension's {@code toolVersion}.
 */
@Value
public class ToolVersion {
    private static final Map<String, List<GroupArtifact>> TOOLS = new HashMap<>();

    static {
        TOOLS.put("checkstyle", singletonList(new GroupArtifact("com.puppycrawl.tools", "checkstyle")));
        TOOLS.put("codenarc", singletonList(new GroupArtifact("org.codenarc", "CodeNarc")));
        TOOLS.put("jacoco", asList(new GroupArtifact("org.jacoco", "org.jacoco.agent"),
                new GroupArtifact("org.jacoco", "org.jacoco.ant")));
        TOOLS.put("pmd", singletonList(new GroupArtifact("net.sourceforge.pmd", "pmd-java")));
        TOOLS.put("spotbugs", singletonList(new GroupArtifact("com.github.spotbugs", "spotbugs")));
    }

    J.Assignment tree;
    List<GroupArtifact> artifacts;

    /**
     * The version when it is written here.
     */
    @Nullable
    String version;

    @Nullable
    String variable;

    /**
     * @return null when the cursor isn't at a {@code toolVersion} of a known tool, or its value is neither a string nor
     * a variable.
     */
    public static @Nullable ToolVersion of(@Nullable J tree, Cursor cursor) {
        if (!(tree instanceof J.Assignment)) {
            return null;
        }
        J.Assignment assignment = (J.Assignment) tree;
        List<GroupArtifact> artifacts = TOOLS.get(extension(assignment.getVariable(), cursor));
        if (artifacts == null) {
            return null;
        }
        Expression value = assignment.getAssignment();
        if (value instanceof J.Literal && ((J.Literal) value).getValue() instanceof String) {
            return new ToolVersion(assignment, artifacts, (String) ((J.Literal) value).getValue(), null);
        }
        String variable = VersionSource.nameOf(value, cursor);
        if (variable == null && (value instanceof J.Identifier || value instanceof J.FieldAccess)) {
            variable = ExtraProperty.Matcher.referenceName(value.printTrimmed(cursor));
        }
        return variable == null ? null : new ToolVersion(assignment, artifacts, null, variable);
    }

    private static @Nullable String extension(Expression variable, Cursor cursor) {
        if (variable instanceof J.FieldAccess && "toolVersion".equals(((J.FieldAccess) variable).getSimpleName())) {
            Expression target = ((J.FieldAccess) variable).getTarget();
            return target instanceof J.Identifier ? ((J.Identifier) target).getSimpleName() : null;
        }
        if (variable instanceof J.Identifier && "toolVersion".equals(((J.Identifier) variable).getSimpleName())) {
            J.MethodInvocation block = cursor.firstEnclosing(J.MethodInvocation.class);
            return block == null ? null : block.getSimpleName();
        }
        return null;
    }

    public J.Assignment withVersion(String newVersion) {
        return tree.withAssignment(ChangeStringLiteral.withStringValue((J.Literal) tree.getAssignment(), newVersion));
    }
}
