/*
 * Copyright 2024 the original author or authors.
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

import lombok.*;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.groovy.GroovyTemplate;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.KotlinTemplate;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class DependencyConstraintToRule extends Recipe {

    private static final MethodMatcher DEPENDENCIES_DSL_MATCHER = new MethodMatcher("org.gradle.api.Project dependencies(..)", true);

    String displayName = "Dependency constraint to resolution rule";

    String description = "Gradle [dependency constraints](https://docs.gradle.org/current/userguide/dependency_constraints.html#dependency-constraints) " +
                "are useful for managing the versions of transitive dependencies. " +
                "Some plugins, such as the Spring Dependency Management plugin, do not respect these constraints. " +
                "This recipe converts constraints into [resolution rules](https://docs.gradle.org/current/userguide/resolution_rules.html), " +
                "which can achieve similar effects to constraints but are harder for plugins to ignore.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new IsBuildGradle<>(), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof JavaSourceFile)) {
                    return (J) tree;
                }
                List<GroupArtifactVersionBecause> gavs = new ArrayList<>();
                JavaSourceFile cu = (JavaSourceFile) new RemoveConstraints(null).visitNonNull(tree, gavs);
                if (gavs.isEmpty()) {
                    return (J) tree;
                }
                return new MaybeRemoveDependencyBlock().visitNonNull(addRules(cu, gavs, ctx), ctx);
            }
        });
    }

    /**
     * Sets the versions of these dependencies with a resolution rule, which replaces any constraint on them. Other
     * constraints are left alone.
     */
    static JavaSourceFile useRules(JavaSourceFile cu, Map<GroupArtifact, String> versions, @Nullable String because, ExecutionContext ctx) {
        List<GroupArtifactVersionBecause> replaced = new ArrayList<>();
        cu = (JavaSourceFile) new RemoveConstraints(versions.keySet()).visitNonNull(cu, replaced);
        List<GroupArtifactVersionBecause> gavs = new ArrayList<>();
        versions.forEach((ga, version) -> {
            String reason = because;
            for (GroupArtifactVersionBecause constraint : replaced) {
                if (reason == null && ga.equals(new GroupArtifact(constraint.getGroupId(), constraint.getArtifactId()))) {
                    reason = constraint.getBecause();
                }
            }
            gavs.add(new GroupArtifactVersionBecause(ga.getGroupId(), ga.getArtifactId(), version, reason));
        });
        cu = addRules(cu, gavs, ctx);
        return replaced.isEmpty() ? cu : (JavaSourceFile) new MaybeRemoveDependencyBlock().visitNonNull(cu, ctx);
    }

    private static JavaSourceFile addRules(JavaSourceFile cu, List<GroupArtifactVersionBecause> gavs, ExecutionContext ctx) {
        cu = (JavaSourceFile) new MaybeAddEachDependency().visitNonNull(cu, ctx);
        return (JavaSourceFile) new UpdateEachDependency(gavs, cu instanceof K.CompilationUnit).visitNonNull(cu, ctx);
    }

    @Value
    static class GroupArtifactVersionBecause {
        @Nullable
        String groupId;

        String artifactId;

        @Nullable
        String version;

        @Nullable
        String because;
    }

    @RequiredArgsConstructor
    static class RemoveConstraints extends JavaIsoVisitor<List<GroupArtifactVersionBecause>> {

        /**
         * The dependencies whose constraints to remove, or null for all of them.
         */
        final @Nullable Set<GroupArtifact> only;

        @Override
        public J.Block visitBlock(J.Block block, List<GroupArtifactVersionBecause> groupArtifactVersions) {
            J.Block b = super.visitBlock(block, groupArtifactVersions);
            // A constraints block removed from the top of the block leaves the statement that followed it where the
            // constraints block was, as it was before the constraints block was added above it
            if (!block.getStatements().isEmpty() && !b.getStatements().isEmpty() &&
                b.getStatements().get(0) != block.getStatements().get(0) &&
                block.getStatements().size() > 1 && b.getStatements().get(0) == block.getStatements().get(1)) {
                Space removed = block.getStatements().get(0).getPrefix();
                b = b.withStatements(ListUtils.mapFirst(b.getStatements(), s -> s.withPrefix(removed)));
            }
            return b;
        }

        @SuppressWarnings({"DataFlowIssue", "NullableProblems"})
        @Override
        public J.@Nullable MethodInvocation visitMethodInvocation(J.MethodInvocation method, List<GroupArtifactVersionBecause> groupArtifactVersions) {
            J.MethodInvocation m = super.visitMethodInvocation(method, groupArtifactVersions);
            if ("constraints".equals(m.getSimpleName()) && isInDependenciesBlock(getCursor())) {
                if (!(m.getArguments().get(0) instanceof J.Lambda)) {
                    return null;
                }
                J.Lambda closure = (J.Lambda) m.getArguments().get(0);
                if (!(closure.getBody() instanceof J.Block)) {
                    return null;
                }
                List<Statement> withoutConvertableConstraints = ListUtils.map(((J.Block) closure.getBody()).getStatements(), statement -> {
                    J.MethodInvocation constraint = null;
                    if (statement instanceof J.MethodInvocation) {
                        constraint = (J.MethodInvocation) statement;
                    } else if (statement instanceof J.Return) {
                        constraint = (J.MethodInvocation) ((J.Return) statement).getExpression();
                    }
                    if (constraint == null) {
                        return statement;
                    }
                    if (!(constraint.getArguments().get(0) instanceof J.Literal)) {
                        return statement;
                    }
                    J.Literal rawGav = (J.Literal) constraint.getArguments().get(0);
                    String[] gav = rawGav.getValue().toString().split(":");
                    if (gav.length != 3 || only != null && !only.contains(new GroupArtifact(gav[0], gav[1]))) {
                        return statement;
                    }
                    AtomicReference<String> because = new AtomicReference<>(null);
                    new JavaIsoVisitor<Integer>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                            J.MethodInvocation m1 = super.visitMethodInvocation(method, integer);
                            if ("because".equals(m1.getSimpleName()) && m1.getArguments().get(0) instanceof J.Literal) {
                                because.set(((J.Literal) m1.getArguments().get(0)).getValue().toString());
                            }
                            return m1;
                        }
                    }.visit(constraint.getArguments(), 0);

                    groupArtifactVersions.add(new GroupArtifactVersionBecause(gav[0], gav[1], withoutStrictShorthand(gav[2]), because.get()));
                    return null;
                });
                // If nothing remains in the constraints{} it can be removed entirely
                if (withoutConvertableConstraints.isEmpty()) {
                    return null;
                } else {
                    return m.withArguments(singletonList(closure.withBody(((J.Block) closure.getBody()).withStatements(withoutConvertableConstraints))));
                }
            }
            return m;
        }
    }

    // A rule's version is always strict, and Gradle rejects the shorthand there
    private static String withoutStrictShorthand(String version) {
        return version.endsWith("!!") ? version.substring(0, version.length() - 2) : version;
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    static class UpdateEachDependency extends JavaIsoVisitor<ExecutionContext> {
        List<GroupArtifactVersionBecause> groupArtifactVersions;
        boolean isKotlinDsl;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (isEachDependency(m) && !isInBuildscriptBlock(getCursor())) {
                Cursor parent = requireNonNull(getCursor().getParent());
                for (GroupArtifactVersionBecause gav : groupArtifactVersions) {
                    m = (J.MethodInvocation) new MaybeAddIf(gav, isKotlinDsl).visitNonNull(m, ctx, parent);
                    m = (J.MethodInvocation) new UpdateIf(gav, isKotlinDsl).visitNonNull(m, ctx, parent);
                }
            }
            return m;
        }
    }

    @RequiredArgsConstructor
    static class MaybeAddIf extends JavaIsoVisitor<ExecutionContext> {
        @NonNull
        GroupArtifactVersionBecause groupArtifactVersion;

        final boolean isKotlinDsl;

        boolean containsMatchingIfStatement;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (containsMatchingIfStatement) {
                return m;
            }
            if (!isEachDependency(m)) {
                return m;
            }
            // Identify the parameter name used in the eachDependency closure
            Expression maybeClosure = m.getArguments().get(0);
            if (!(maybeClosure instanceof J.Lambda) || !(((J.Lambda) maybeClosure).getBody() instanceof J.Block)) {
                return m;
            }
            J.Block closureBody = (J.Block) ((J.Lambda) maybeClosure).getBody();
            List<J> params = ((J.Lambda) maybeClosure).getParameters().getParameters();
            J rawParam = params.isEmpty() ? null : params.get(0);
            J.@Nullable Identifier p;
            if (rawParam == null || rawParam instanceof J.Empty) {
                // A closure without a declared parameter has the details as its receiver in the Kotlin DSL, and as
                // its implicit parameter in Groovy
                p = isKotlinDsl ? null : new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY, emptyList(),
                        "it", null, null);
            } else if (rawParam instanceof J.VariableDeclarations) {
                p = ((J.VariableDeclarations) rawParam).getVariables().get(0).getName();
            } else {
                return m;
            }

            // The closure parameter comes from the tree and the coordinates from the recipe's options, so the
            // predicate is assembled from parameters and needs no declaration of `p` to parse against. A Kotlin
            // receiver is left implicit.
            String predicate = p == null ?
                    "if (requested.group == #{any(String)} && requested.name == #{any(String)}) {\n}" :
                    "if (#{any()}.requested.group == #{any(String)} && #{any()}.requested.name == #{any(String)}) {\n}";
            JavaTemplate branch = isKotlinDsl ?
                    KotlinTemplate.builder(predicate).build() :
                    GroovyTemplate.builder(predicate).build();
            Object[] values = p == null ? new Object[]{
                    stringLiteral(groupArtifactVersion.getGroupId(), isKotlinDsl),
                    stringLiteral(groupArtifactVersion.getArtifactId(), isKotlinDsl)
            } : new Object[]{
                    p.withPrefix(Space.EMPTY),
                    stringLiteral(groupArtifactVersion.getGroupId(), isKotlinDsl),
                    p.withPrefix(Space.EMPTY),
                    stringLiteral(groupArtifactVersion.getArtifactId(), isKotlinDsl)
            };

            Cursor scope = new Cursor(getCursor().getParentOrThrow(), m);
            J.If endOfChain = endOfChain(closureBody);
            // The last version that a rule sets wins, so a new branch goes after what the closure already does
            return branch.apply(scope, endOfChain == null ?
                    closureBody.getCoordinates().lastStatement() :
                    endOfChain.getCoordinates().addElseBranch(), values);
        }

        // The last `if` of the closure's own chain, which is the one a new branch hangs off. An `if` nested in
        // another statement, such as a loop, only applies there.
        private static J.@Nullable If endOfChain(J.Block closureBody) {
            for (Statement statement : closureBody.getStatements()) {
                if (statement instanceof J.If) {
                    J.If end = (J.If) statement;
                    while (end.getElsePart() != null && end.getElsePart().getBody() instanceof J.If) {
                        end = (J.If) end.getElsePart().getBody();
                    }
                    return end;
                }
            }
            return null;
        }

        @Override
        public J.If visitIf(J.If iff, ExecutionContext ctx) {
            J.If f = super.visitIf(iff, ctx);
            if (predicateRelatesToGav(f, groupArtifactVersion)) {
                containsMatchingIfStatement = true;
            }
            return iff;
        }

        @Override
        public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
            // Avoid wasting time if we've already found it
            if (containsMatchingIfStatement) {
                return (J) tree;
            }
            return super.visit(tree, ctx);
        }
    }

    @AllArgsConstructor
    static class UpdateIf extends JavaIsoVisitor<ExecutionContext> {
        GroupArtifactVersionBecause groupArtifactVersionBecause;
        boolean isKotlinDsl;

        @Override
        public J.If visitIf(J.If iff, ExecutionContext ctx) {
            J.If anIf = super.visitIf(iff, ctx);
            if (predicateRelatesToGav(anIf, groupArtifactVersionBecause)) {
                // The predicate of the if condition will already contain the relevant variable
                AtomicReference<J.Identifier> variable = new AtomicReference<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer integer) {
                        // Comparison will involve "<variable name>.requested.group"
                        J.FieldAccess field = super.visitFieldAccess(fieldAccess, integer);
                        if (field.getTarget() instanceof J.Identifier) {
                            variable.set((J.Identifier) field.getTarget());
                        }
                        return fieldAccess;
                    }
                }.visit(anIf.getIfCondition(), 0);
                if (variable.get() == null) {
                    return anIf;
                }

                // The variable comes from the tree and the version and reason from the recipe's options, so all
                // three travel as parameters rather than as text. A predicate on `requested` alone has an implicit
                // receiver, which the rule keeps.
                boolean implicit = "requested".equals(variable.get().getSimpleName());
                String receiver = implicit ? "" : "#{any()}.";
                StringBuilder rule = new StringBuilder(receiver + "useVersion(#{any(String)})");
                List<Object> values = new ArrayList<>();
                if (!implicit) {
                    values.add(variable.get().withPrefix(Space.EMPTY));
                }
                values.add(stringLiteral(groupArtifactVersionBecause.getVersion(), isKotlinDsl));
                if (groupArtifactVersionBecause.getBecause() != null) {
                    rule.append("\n").append(receiver).append("because(#{any(String)})");
                    if (!implicit) {
                        values.add(variable.get().withPrefix(Space.EMPTY));
                    }
                    values.add(stringLiteral(groupArtifactVersionBecause.getBecause(), isKotlinDsl));
                }

                J.Block block = ((J.Block) anIf.getThenPart()).withStatements(emptyList());
                JavaTemplate template = isKotlinDsl ?
                        KotlinTemplate.builder(rule.toString()).build() :
                        GroovyTemplate.builder(rule.toString()).build();
                anIf = anIf.withThenPart(template.apply(new Cursor(getCursor(), block),
                        block.getCoordinates().lastStatement(), values.toArray()));
            }
            return anIf;
        }
    }

    // A value, not a construct: the quoting is the recipe's own, so there is nothing for a parser to tell us
    private static J.Literal stringLiteral(String value, boolean kotlinDsl) {
        String quote = kotlinDsl ? "\"" : "'";
        return new J.Literal(Tree.randomId(), Space.EMPTY, Markers.EMPTY, value, quote + value + quote, null, JavaType.Primitive.String);
    }

    static class MaybeAddEachDependency extends JavaIsoVisitor<ExecutionContext> {
        boolean alreadyExists;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (isEachDependency(m) && !isInBuildscriptBlock(getCursor())) {
                alreadyExists = true;
            }
            return m;
        }

        @Override
        public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
            // Avoid wasting time if we've already found it
            if (alreadyExists) {
                return (J) tree;
            }
            if (tree instanceof JavaSourceFile) {
                JavaSourceFile sourceFile = (JavaSourceFile) super.visit(tree, ctx);
                if (alreadyExists) {
                    return sourceFile;
                }
                boolean isKotlinDsl = sourceFile instanceof K.CompilationUnit;
                List<Statement> statements = isKotlinDsl ?
                        ((J.Block) ((K.CompilationUnit) sourceFile).getStatements().get(0)).getStatements() :
                        ((G.CompilationUnit) sourceFile).getStatements();
                if (statements.isEmpty()) {
                    return sourceFile;
                }
                // Prefer to insert before the dependencies block for readability
                Statement anchor = null;
                for (Statement s : statements) {
                    if (s instanceof J.MethodInvocation && isDependenciesBlock((J.MethodInvocation) s, isKotlinDsl)) {
                        anchor = s;
                        break;
                    }
                }
                // The Kotlin DSL gives the closure the details as its receiver, and rejects a named parameter
                String snippet = "configurations.all {\n" +
                        "    resolutionStrategy.eachDependency {" + (isKotlinDsl ? "" : " details ->") + "\n" +
                        "    }\n" +
                        "}";
                JavaTemplate eachDependency = isKotlinDsl ?
                        KotlinTemplate.builder(snippet).build() :
                        GroovyTemplate.builder(snippet).build();
                JavaSourceFile added = eachDependency.apply(new Cursor(getCursor(), sourceFile), anchor == null ?
                        statements.get(statements.size() - 1).getCoordinates().after() :
                        anchor.getCoordinates().before());
                // Separated from what precedes it as the statement it is placed before is
                int index = anchor == null ? statements.size() : statements.indexOf(anchor);
                String whitespace = anchor == null ? "\n\n" : anchor.getPrefix().getWhitespace();
                return index == 0 ? added : mapStatement(added, index, s ->
                        s.withPrefix(s.getPrefix().withWhitespace(whitespace)));
            }
            return super.visit(tree, ctx);
        }
    }

    private static JavaSourceFile mapStatement(JavaSourceFile sourceFile, int index, UnaryOperator<Statement> map) {
        if (sourceFile instanceof K.CompilationUnit) {
            K.CompilationUnit k = (K.CompilationUnit) sourceFile;
            return k.withStatements(ListUtils.mapFirst(k.getStatements(), block -> block instanceof J.Block ?
                    ((J.Block) block).withStatements(ListUtils.map(((J.Block) block).getStatements(),
                            (i, s) -> i == index ? map.apply(s) : s)) : block));
        }
        G.CompilationUnit g = (G.CompilationUnit) sourceFile;
        return g.withStatements(ListUtils.map(g.getStatements(), (i, s) -> i == index ? map.apply(s) : s));
    }

    static class MaybeRemoveDependencyBlock extends JavaIsoVisitor<ExecutionContext> {
        @Override
        public J.@Nullable MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (isEmptyDependenciesBlock(m)) {
                return null;
            }
            return m;
        }
    }

    // The Kotlin DSL has no type attribution to match against, so it goes by name
    private static boolean isDependenciesBlock(J.MethodInvocation m, boolean isKotlinDsl) {
        return isKotlinDsl ? "dependencies".equals(m.getSimpleName()) : DEPENDENCIES_DSL_MATCHER.matches(m);
    }

    private static boolean isEmptyDependenciesBlock(J.MethodInvocation m) {
        if (!"dependencies".equals(m.getSimpleName())) {
            return false;
        }
        if (m.getArguments().size() != 1 || !(m.getArguments().get(0) instanceof J.Lambda)) {
            return false;
        }
        // `dependencies` should always take a single "closure"
        if (m.getArguments().size() != 1 || !(m.getArguments().get(0) instanceof J.Lambda)) {
            return false;
        }
        J.Lambda l = (J.Lambda) m.getArguments().get(0);
        if (l.getBody() instanceof J.Block) {
            J.Block b = (J.Block) l.getBody();
            if (b.getStatements().isEmpty()) {
                return true;
            }
            if (b.getStatements().size() == 1) {
                return b.getStatements().get(0) instanceof J.Return && ((J.Return) b.getStatements().get(0)).getExpression() == null;
            }
        }
        return false;
    }

    private static boolean isInDependenciesBlock(Cursor cursor) {
        Cursor c = cursor.dropParentUntil(value ->
                value == Cursor.ROOT_VALUE ||
                        (value instanceof J.MethodInvocation && "dependencies".equals(((J.MethodInvocation) value).getSimpleName())));
        if (!(c.getValue() instanceof J.MethodInvocation)) {
            return false;
        }
        // Exclude "dependencies" blocks inside of buildscripts
        // No plugins can prevent the "constraints" block from working there, as they can for regular dependencies block
        return !isInBuildscriptBlock(c);
    }

    private static boolean isInBuildscriptBlock(Cursor c) {
        Cursor maybeBuildscript = c.dropParentUntil(value -> value == Cursor.ROOT_VALUE || (value instanceof J.MethodInvocation && "buildscript".equals(((J.MethodInvocation) value).getSimpleName())));
        return maybeBuildscript.getValue() != Cursor.ROOT_VALUE;
    }

    private static boolean isEachDependency(J.MethodInvocation m) {
        return "eachDependency".equals(m.getSimpleName()) &&
                (m.getSelect() instanceof J.Identifier &&
                        "resolutionStrategy".equals(((J.Identifier) m.getSelect()).getSimpleName()));
    }

    private static boolean predicateRelatesToGav(J.If iff, GroupArtifactVersionBecause groupArtifactVersion) {
        Expression predicate = iff.getIfCondition().getTree();
        if (!(predicate instanceof J.Binary)) {
            return false;
        }
        J.Binary and = (J.Binary) predicate;
        // Looking for a comparison of group id && artifact id
        if (and.getOperator() != J.Binary.Type.And) {
            return false;
        }
        // GroupId and artifactId might be compared in either order or this could be an unrelated comparison
        AtomicBoolean groupIdCompared = new AtomicBoolean();
        AtomicBoolean artifactIdCompared = new AtomicBoolean();
        new JavaIsoVisitor<GroupArtifactVersionBecause>() {
            @Override
            public J.Binary visitBinary(J.Binary binary, GroupArtifactVersionBecause groupArtifactVersion) {
                J.Binary b = super.visitBinary(binary, groupArtifactVersion);
                if (b.getOperator() != J.Binary.Type.Equal) {
                    return b;
                }
                J.FieldAccess access = null;
                J.Literal literal = null;
                if (b.getLeft() instanceof J.FieldAccess && b.getRight() instanceof J.Literal) {
                    access = (J.FieldAccess) b.getLeft();
                    literal = (J.Literal) b.getRight();
                } else if (b.getRight() instanceof J.FieldAccess && b.getLeft() instanceof J.Literal) {
                    access = (J.FieldAccess) b.getRight();
                    literal = (J.Literal) b.getLeft();
                }
                //noinspection ConstantValue
                if (access == null || literal == null) {
                    return b;
                }
                if ("group".equals(access.getSimpleName()) && Objects.equals(groupArtifactVersion.getGroupId(), literal.getValue())) {
                    groupIdCompared.set(true);
                } else if ("name".equals(access.getSimpleName()) && Objects.equals(groupArtifactVersion.getArtifactId(), literal.getValue())) {
                    artifactIdCompared.set(true);
                }
                return b;
            }
        }.visit(and, groupArtifactVersion);

        return groupIdCompared.get() && artifactIdCompared.get();
    }
}
