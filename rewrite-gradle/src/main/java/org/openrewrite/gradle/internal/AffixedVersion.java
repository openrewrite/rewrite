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
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A dependency's version written as a variable with text around it, like {@code "g:a:${v}-alpha"}.
 */
@Value
public class AffixedVersion {
    private static final Pattern AFFIXED = Pattern.compile("([^$]*)\\$\\{([^}]+)}([^$]*)");

    /**
     * The dependency, when string notation names it without variables.
     */
    @Nullable
    GroupArtifact groupArtifact;

    String prefix;
    String variable;
    String suffix;

    /**
     * @param declaration the call declaring the dependency. For a platform, that is the call inside {@code platform()}.
     * @return null when the version is not a variable, or is one with nothing around it.
     */
    public static @Nullable AffixedVersion of(J.MethodInvocation declaration, Cursor cursor) {
        AffixedVersion version = parse(declaration, false, cursor);
        return version == null || version.prefix.isEmpty() && version.suffix.isEmpty() ? null : version;
    }

    /**
     * @return the variable that is the declaration's whole version. Null when there is none, when it has text around it,
     * or when string notation names the dependency with a variable too, like {@code "g:a_${scala}:${v}"}.
     */
    public static @Nullable String wholeVariable(J.MethodInvocation declaration, Cursor cursor) {
        AffixedVersion version = parse(declaration, true, cursor);
        return version == null || !version.prefix.isEmpty() || !version.suffix.isEmpty() ? null : version.variable;
    }

    private static @Nullable AffixedVersion parse(J.MethodInvocation declaration, boolean requireName, Cursor cursor) {
        List<Expression> arguments = declaration.getArguments();
        if (arguments.isEmpty()) {
            return null;
        }
        Expression first = arguments.get(0).unwrap();
        if (first instanceof J.MethodInvocation &&
            ("platform".equals(((J.MethodInvocation) first).getSimpleName()) ||
             "enforcedPlatform".equals(((J.MethodInvocation) first).getSimpleName()))) {
            return parse((J.MethodInvocation) first, requireName, cursor);
        }
        String version = null;
        GroupArtifact groupArtifact = null;
        if (first instanceof G.GString || first instanceof K.StringTemplate || first instanceof J.Binary) {
            String notation = text(first, cursor);
            String[] parts = notation == null ? new String[0] : notation.split(":");
            if (parts.length > 2) {
                groupArtifact = parts[0].contains("$") || parts[1].contains("$") ? null : new GroupArtifact(parts[0], parts[1]);
                if (requireName && groupArtifact == null) {
                    return null;
                }
                int extension = parts[2].indexOf('@');
                version = extension < 0 ? parts[2] : parts[2].substring(0, extension);
            }
        } else {
            // Kotlin also accepts implementation("group", "artifact", v + "-alpha").
            if (arguments.size() >= 3 && first instanceof J.Literal && arguments.get(1) instanceof J.Literal &&
                    cursor.firstEnclosing(K.CompilationUnit.class) != null) {
                Object group = ((J.Literal) first).getValue();
                Object artifact = ((J.Literal) arguments.get(1)).getValue();
                if (group instanceof String && artifact instanceof String) {
                    groupArtifact = new GroupArtifact((String) group, (String) artifact);
                    version = text(arguments.get(2), cursor);
                }
            }
            for (Expression entry : first instanceof G.MapLiteral ?
                    Collections.<Expression>unmodifiableList(((G.MapLiteral) first).getElements()) : arguments) {
                if (entry instanceof G.MapEntry && J.Literal.isLiteralValue(((G.MapEntry) entry).getKey(), "version")) {
                    version = text(((G.MapEntry) entry).getValue(), cursor);
                } else if (entry instanceof J.Assignment && ((J.Assignment) entry).getVariable() instanceof J.Identifier &&
                           "version".equals(((J.Identifier) ((J.Assignment) entry).getVariable()).getSimpleName())) {
                    version = text(((J.Assignment) entry).getAssignment(), cursor);
                }
            }
        }
        if (version == null) {
            return null;
        }
        Matcher affixed = AFFIXED.matcher(version);
        if (!affixed.matches()) {
            return null;
        }
        String variable = ExtraProperty.Matcher.referenceName(affixed.group(2));
        return variable == null ? null : new AffixedVersion(groupArtifact, affixed.group(1), variable, affixed.group(3));
    }

    /**
     * @return the version this comes to when the variable has the given value.
     */
    public String withValue(String value) {
        return prefix + value + suffix;
    }

    /**
     * @return the value the variable has when this comes to the given version, or null if it can't.
     */
    public @Nullable String valueIn(String version) {
        return version.length() > prefix.length() + suffix.length() && version.startsWith(prefix) && version.endsWith(suffix) ?
                version.substring(prefix.length(), version.length() - suffix.length()) : null;
    }

    /**
     * An expression's text with each variable as <code>${name}</code>, or null if it holds anything else.
     */
    private static @Nullable String text(@Nullable J tree, Cursor cursor) {
        if (tree instanceof J.Parentheses) {
            return text(((J.Parentheses<?>) tree).getTree(), cursor);
        }
        if (tree instanceof J.Literal) {
            Object value = ((J.Literal) tree).getValue();
            return value == null ? null : value.toString();
        }
        if (tree instanceof J.Binary && ((J.Binary) tree).getOperator() == J.Binary.Type.Addition) {
            J.Binary addition = (J.Binary) tree;
            String left = text(addition.getLeft(), cursor);
            String right = text(addition.getRight(), cursor);
            return left == null || right == null ? null : left + right;
        }
        if (tree instanceof G.GString) {
            return text(((G.GString) tree).getStrings(), cursor);
        }
        if (tree instanceof K.StringTemplate) {
            return text(((K.StringTemplate) tree).getStrings(), cursor);
        }
        String name = VersionSource.nameOf(tree, cursor);
        if (name != null) {
            return "${" + name + "}";
        }
        if (tree instanceof J.Identifier) {
            name = ((J.Identifier) tree).getSimpleName();
        } else if (tree instanceof J.FieldAccess) {
            name = tree.printTrimmed(cursor);
        } else if (tree instanceof J.MethodInvocation) {
            J.MethodInvocation read = (J.MethodInvocation) tree;
            if ("property".equals(read.getSimpleName()) || "findProperty".equals(read.getSimpleName())) {
                name = text(read.getArguments().get(0), cursor);
            }
        } else if (tree instanceof G.Binary && ((G.Binary) tree).getOperator() == G.Binary.Type.Access) {
            name = text(((G.Binary) tree).getRight(), cursor);
        }
        return name == null || name.contains("$") ? null : "${" + name + "}";
    }

    private static @Nullable String text(List<J> parts, Cursor cursor) {
        StringBuilder text = new StringBuilder();
        for (J part : parts) {
            String partText = text(part instanceof G.GString.Value ? (J) ((G.GString.Value) part).getTree() :
                    part instanceof K.StringTemplate.Expression ? (J) ((K.StringTemplate.Expression) part).getTree() : part, cursor);
            if (partText == null) {
                return null;
            }
            text.append(partText);
        }
        return text.toString();
    }
}
