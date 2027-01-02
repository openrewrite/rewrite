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
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;

import java.util.Set;

import static java.util.Collections.singletonList;

/**
 * The version that a {@code resolutionStrategy.eachDependency} rule gives the dependencies its condition names.
 */
@Value
public class PinnedVersion {
    J.If tree;
    String groupId;

    /**
     * Null when the rule is for the whole group.
     */
    @Nullable
    Set<String> artifactIds;

    /**
     * The version when it is written here.
     */
    @Nullable
    String version;

    @Nullable
    String variable;

    /**
     * @return null when the cursor isn't at such a rule, or its version is neither a string nor a variable.
     */
    public static @Nullable PinnedVersion of(@Nullable J tree, Cursor cursor) {
        if (!(tree instanceof J.If) || !RemoveResolutionRules.isInside(cursor, "eachDependency")) {
            return null;
        }
        J.If rule = (J.If) tree;
        RemoveResolutionRules.Pins pins = RemoveResolutionRules.Pins.ofAnyVersion(rule);
        if (pins == null) {
            return null;
        }
        Set<String> names = pins.getNames() == null ? null : pins.names();
        Expression version = pins.getUseVersion();
        if (version instanceof J.Literal && ((J.Literal) version).getValue() instanceof String) {
            return new PinnedVersion(rule, pins.getGroup(), names, (String) ((J.Literal) version).getValue(), null);
        }
        String variable = VersionRead.nameOf(version, cursor);
        if (variable == null && (version instanceof J.Identifier || version instanceof J.FieldAccess)) {
            variable = ExtraProperty.Matcher.referenceName(version.printTrimmed(cursor));
        }
        return variable == null ? null : new PinnedVersion(rule, pins.getGroup(), names, null, variable);
    }

    public J.If withVersion(String newVersion) {
        return tree.withThenPart((Statement) new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                return "useVersion".equals(method.getSimpleName()) && method.getArguments().get(0) instanceof J.Literal ?
                        method.withArguments(singletonList(
                                ChangeStringLiteral.withStringValue((J.Literal) method.getArguments().get(0), newVersion))) :
                        super.visitMethodInvocation(method, p);
            }
        }.visitNonNull(tree.getThenPart(), 0));
    }
}
