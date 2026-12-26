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
package org.openrewrite.gradle;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.DependencyNotation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import static java.util.Collections.singletonList;

@Value
@EqualsAndHashCode(callSuper = false)
public class SortDependencies extends Recipe {

    private static final MethodMatcher DEPENDENCIES_DSL_MATCHER = new MethodMatcher("* dependencies(..)");

    @Override
    public String getDisplayName() {
        return "Sort Gradle dependencies";
    }

    @Override
    public String getDescription() {
        return "Sort dependencies in `build.gradle` and `build.gradle.kts` files. " +
               "Dependencies are sorted alphabetically by configuration name (e.g. `api`, `implementation`), " +
               "then by groupId, then by artifactId. Blank lines separate groups of dependencies, which are each " +
               "sorted on their own and stay where they are.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new IsBuildGradle<>(), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                if (!DEPENDENCIES_DSL_MATCHER.matches(m, true)) {
                    return m;
                }
                if (m.getArguments().isEmpty() || !(m.getArguments().get(0) instanceof J.Lambda)) {
                    return m;
                }

                J.Lambda lambda = (J.Lambda) m.getArguments().get(0);
                if (!(lambda.getBody() instanceof J.Block)) {
                    return m;
                }

                J.Block body = (J.Block) lambda.getBody();
                List<Statement> statements = body.getStatements();
                if (statements.size() < 2) {
                    return m;
                }

                // Keep each statement's leading comments with the statement itself, and also the comment at the end
                // of its line, which the parser stores on the next statement's prefix (or the block's end).
                int n = statements.size();
                Space[] leading = new Space[n];
                Space[] trailing = new Space[n];
                Space[] split = splitTrailingComments(statements.get(0).getPrefix());
                Space openingTrailing = split[0];
                leading[0] = split[1];
                for (int i = 1; i < n; i++) {
                    split = splitTrailingComments(statements.get(i).getPrefix());
                    trailing[i - 1] = split[0];
                    leading[i] = split[1];
                }
                split = splitTrailingComments(body.getEnd());
                trailing[n - 1] = split[0];
                Space endRest = split[1];

                // Statements that share a line can't be reordered without also moving their separators, and a comment
                // moved in front of a closing brace on the last statement's line would comment out that brace.
                for (int i = 1; i < n; i++) {
                    if (!startsOnNewLine(leading[i])) {
                        return m;
                    }
                }
                if (!startsOnNewLine(endRest)) {
                    return m;
                }

                // Blank lines split the block into groups the author chose. Sort within each group only, and never
                // across a statement that isn't a dependency, such as a variable the next ones use.
                List<Integer> order = new ArrayList<>(n);
                Space[] detachedHeaders = new Space[n];
                Arrays.fill(detachedHeaders, Space.EMPTY);
                int groupStart = 0;
                for (int i = 1; i <= n; i++) {
                    if (i == n || hasBlankLine(leading[i]) ||
                        extractMethodInvocation(statements.get(i - 1)) == null ||
                        extractMethodInvocation(statements.get(i)) == null) {
                        split = splitDetachedHeader(leading[groupStart]);
                        detachedHeaders[groupStart] = split[0];
                        leading[groupStart] = split[1];
                        order.addAll(sortGroup(statements, leading, groupStart, i));
                        groupStart = i;
                    }
                }

                boolean changed = false;
                for (int i = 0; i < n; i++) {
                    if (order.get(i) != i) {
                        changed = true;
                        break;
                    }
                }
                if (!changed) {
                    return m;
                }

                List<Statement> reordered = new ArrayList<>(n);
                Space previousTrailing = openingTrailing;
                for (int position = 0; position < n; position++) {
                    int i = order.get(position);
                    Space before = concat(previousTrailing, detachedHeaders[position]);
                    reordered.add(statements.get(i).withPrefix(concat(before, leading[i])));
                    previousTrailing = trailing[i];
                }
                body = body.withStatements(reordered).withEnd(concat(previousTrailing, endRest));
                lambda = lambda.withBody(body);
                return m.withArguments(singletonList(lambda));
            }
        });
    }

    /**
     * The order of the statements from {@code start} to {@code end}, and the prefix of each, sorted in place.
     */
    private static List<Integer> sortGroup(List<Statement> statements, Space[] leading, int start, int end) {
        List<Integer> group = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            group.add(i);
        }
        group.sort((i1, i2) -> dependencyComparator.compare(statements.get(i1), statements.get(i2)));
        int newFirst = group.get(0);
        if (newFirst == start) {
            return group;
        }

        boolean othersCommented = false;
        for (int i = start + 1; i < end; i++) {
            if (!leading[i].getComments().isEmpty()) {
                othersCommented = true;
                break;
            }
        }
        if (!othersCommented && !leading[start].getComments().isEmpty()) {
            // The comment over the first statement is the only one in the group, so it heads the group rather than
            // describing that one statement. It stays at the top, and each statement keeps its own indentation.
            Space header = leading[start];
            Space plain = leading[newFirst];
            leading[start] = withIndentation(plain, indentation(header));
            leading[newFirst] = withIndentation(header, indentation(plain));
            return group;
        }

        // The new first statement takes the line breaks the original first one had, and the original first one
        // takes the new first one's, so the blank-line layout stays the same. Each keeps its own indentation.
        String originalFirstWhitespace = leading[start].getWhitespace();
        String newFirstWhitespace = leading[newFirst].getWhitespace();
        leading[newFirst] = leading[newFirst].withWhitespace(swapLineBreaks(newFirstWhitespace, originalFirstWhitespace));
        leading[start] = leading[start].withWhitespace(swapLineBreaks(originalFirstWhitespace, newFirstWhitespace));
        return group;
    }

    private static boolean hasBlankLine(Space space) {
        if (isBlankLine(space.getWhitespace())) {
            return true;
        }
        for (Comment comment : space.getComments()) {
            if (isBlankLine(comment.getSuffix())) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsOnNewLine(Space afterTrailingComments) {
        return afterTrailingComments.getWhitespace().contains("\n");
    }

    private static boolean isBlankLine(String whitespace) {
        int first = whitespace.indexOf('\n');
        return first >= 0 && whitespace.indexOf('\n', first + 1) > first;
    }

    /**
     * The indentation of the line the statement that follows this prefix starts on.
     */
    private static String indentation(Space space) {
        String last = space.getComments().isEmpty() ? space.getWhitespace() :
                space.getComments().get(space.getComments().size() - 1).getSuffix();
        return last.substring(last.lastIndexOf('\n') + 1);
    }

    private static Space withIndentation(Space space, String indentation) {
        List<Comment> comments = space.getComments();
        if (comments.isEmpty()) {
            String ws = space.getWhitespace();
            int lastNewline = ws.lastIndexOf('\n');
            return lastNewline < 0 ? space : space.withWhitespace(ws.substring(0, lastNewline + 1) + indentation);
        }
        Comment last = comments.get(comments.size() - 1);
        String suffix = last.getSuffix();
        int lastNewline = suffix.lastIndexOf('\n');
        if (lastNewline < 0) {
            return space;
        }
        List<Comment> withLast = new ArrayList<>(comments);
        withLast.set(withLast.size() - 1, last.withSuffix(suffix.substring(0, lastNewline + 1) + indentation));
        return space.withComments(withLast);
    }

    /**
     * Split a prefix into the comments at the end of the previous line, which belong to the statement before it,
     * and the rest, which belongs to the statement it precedes.
     */
    private static Space[] splitTrailingComments(Space space) {
        List<Comment> comments = space.getComments();
        if (comments.isEmpty() || space.getWhitespace().contains("\n")) {
            return new Space[]{Space.EMPTY, space};
        }
        int count = 1;
        while (count < comments.size() && !comments.get(count - 1).getSuffix().contains("\n")) {
            count++;
        }
        return splitAfter(space, count);
    }

    /**
     * Split off the comments that a blank line separates from the statement, which head a section rather than describe
     * that statement.
     */
    private static Space[] splitDetachedHeader(Space space) {
        List<Comment> comments = space.getComments();
        int count = comments.size();
        while (count > 0 && !isBlankLine(comments.get(count - 1).getSuffix())) {
            count--;
        }
        return count == 0 ? new Space[]{Space.EMPTY, space} : splitAfter(space, count);
    }

    private static Space[] splitAfter(Space space, int count) {
        List<Comment> comments = space.getComments();
        Comment last = comments.get(count - 1);
        List<Comment> before = new ArrayList<>(comments.subList(0, count));
        before.set(count - 1, last.withSuffix(""));
        return new Space[]{
                Space.build(space.getWhitespace(), before),
                Space.build(last.getSuffix(), new ArrayList<>(comments.subList(count, comments.size())))
        };
    }

    private static Space concat(Space trailing, Space leading) {
        if (trailing.getComments().isEmpty()) {
            return trailing.getWhitespace().isEmpty() ? leading :
                    leading.withWhitespace(trailing.getWhitespace() + leading.getWhitespace());
        }
        List<Comment> comments = new ArrayList<>(trailing.getComments());
        Comment last = comments.get(comments.size() - 1);
        comments.set(comments.size() - 1, last.withSuffix(last.getSuffix() + leading.getWhitespace()));
        comments.addAll(leading.getComments());
        return Space.build(trailing.getWhitespace(), comments);
    }

    /**
     * The line breaks of {@code lineBreaksFrom} followed by the indentation of {@code own}.
     */
    private static String swapLineBreaks(String own, String lineBreaksFrom) {
        int ownLast = own.lastIndexOf('\n');
        int fromLast = lineBreaksFrom.lastIndexOf('\n');
        if (ownLast < 0 || fromLast < 0) {
            return lineBreaksFrom;
        }
        return lineBreaksFrom.substring(0, fromLast + 1) + own.substring(ownLast + 1);
    }

    private static final Comparator<Statement> dependencyComparator = (s1, s2) -> {
        J.MethodInvocation d1 = extractMethodInvocation(s1);
        J.MethodInvocation d2 = extractMethodInvocation(s2);

        if (d1 == null || d2 == null) {
            return 0;
        }

        String config1 = d1.getSimpleName();
        String config2 = d2.getSimpleName();
        if (!config1.equals(config2)) {
            return config1.compareTo(config2);
        }

        String groupId1 = getEntry("group", d1).orElse("");
        String groupId2 = getEntry("group", d2).orElse("");
        if (!groupId1.equals(groupId2)) {
            return groupId1.compareTo(groupId2);
        }

        String artifactId1 = getEntry("name", d1).orElse("");
        String artifactId2 = getEntry("name", d2).orElse("");
        return artifactId1.compareTo(artifactId2);
    };

    private static J. @Nullable MethodInvocation extractMethodInvocation(Statement s) {
        if (s instanceof J.MethodInvocation) {
            return (J.MethodInvocation) s;
        }
        if (s instanceof J.Return && ((J.Return) s).getExpression() instanceof J.MethodInvocation) {
            return (J.MethodInvocation) ((J.Return) s).getExpression();
        }
        return null;
    }

    private static Optional<String> getEntry(String entry, J.MethodInvocation invocation) {
        if (invocation.getArguments().isEmpty()) {
            return Optional.empty();
        }

        Expression firstArg = invocation.getArguments().get(0);

        // String notation: implementation("group:artifact:version")
        if (firstArg instanceof J.Literal) {
            Object value = ((J.Literal) firstArg).getValue();
            if (value == null) {
                return Optional.empty();
            }
            Dependency dependency = DependencyNotation.parse((String) value);
            if (dependency == null) {
                return Optional.empty();
            }
            switch (entry) {
                case "group":
                    return Optional.ofNullable(dependency.getGroupId());
                case "name":
                    return Optional.of(dependency.getArtifactId());
                case "version":
                    return Optional.ofNullable(dependency.getVersion());
            }
        }

        // Groovy map notation: implementation group: "x", name: "y", version: "z"
        if (firstArg instanceof G.MapEntry) {
            for (Expression e : invocation.getArguments()) {
                if (!(e instanceof G.MapEntry)) {
                    continue;
                }
                G.MapEntry mapEntry = (G.MapEntry) e;
                if (mapEntry.getKey() instanceof J.Literal && mapEntry.getValue() instanceof J.Literal) {
                    if (entry.equals(((J.Literal) mapEntry.getKey()).getValue())) {
                        return Optional.ofNullable((String) ((J.Literal) mapEntry.getValue()).getValue());
                    }
                }
            }
        }

        // Kotlin named arguments: implementation(group = "x", name = "y", version = "z")
        if (firstArg instanceof J.Assignment) {
            for (Expression e : invocation.getArguments()) {
                if (!(e instanceof J.Assignment)) {
                    continue;
                }
                J.Assignment assignment = (J.Assignment) e;
                if (assignment.getVariable() instanceof J.Identifier) {
                    String key = ((J.Identifier) assignment.getVariable()).getSimpleName();
                    if (entry.equals(key) && assignment.getAssignment() instanceof J.Literal) {
                        return Optional.ofNullable((String) ((J.Literal) assignment.getAssignment()).getValue());
                    }
                }
            }
        }

        // platform("group:artifact:version") or enforcedPlatform(...)
        if (firstArg instanceof J.MethodInvocation) {
            J.MethodInvocation inner = (J.MethodInvocation) firstArg;
            String name = inner.getSimpleName();
            if ("platform".equals(name) || "enforcedPlatform".equals(name)) {
                return getEntry(entry, inner);
            }
        }

        return Optional.empty();
    }
}
