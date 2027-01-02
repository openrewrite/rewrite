/*
 * Copyright 2025 the original author or authors.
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
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.util.*;

import static java.util.Collections.singletonList;

/**
 * Removes the versions that {@code resolutionStrategy.eachDependency} rules pin when a recipe finds them redundant,
 * and the rules and blocks this leaves empty.
 */
public abstract class RemoveResolutionRules extends JavaIsoVisitor<ExecutionContext> {
    private static final String METHOD_ALL = "all";
    private static final String METHOD_BECAUSE = "because";
    private static final String METHOD_BUILDSCRIPT = "buildscript";
    private static final String METHOD_CONFIGURE_EACH = "configureEach";
    private static final String METHOD_CONFIGURATIONS = "configurations";
    private static final String METHOD_EACH_DEPENDENCY = "eachDependency";
    private static final String METHOD_NAMED = "named";
    private static final String METHOD_RESOLUTION_STRATEGY = "resolutionStrategy";
    private static final String METHOD_USE_VERSION = "useVersion";

    private @Nullable GradleProject project;
    private final List<GroupArtifactVersion> removed = new ArrayList<>();
    private final List<GroupArtifactVersion> removedFromBuildscript = new ArrayList<>();

    /**
     * Whether a pin may be removed, which is asked before the more costly {@link #isRedundant}.
     */
    protected abstract boolean isCandidate(GroupArtifactVersion pin, @Nullable String because, boolean inBuildscript, ExecutionContext ctx);

    /**
     * @param versionsWithoutPin what each configuration that uses the pinned version resolves once the pin is gone.
     *                           Empty when none uses it.
     */
    protected abstract boolean isRedundant(GroupArtifactVersion pin, List<String> versionsWithoutPin);

    @Override
    public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
        if (!(tree instanceof JavaSourceFile)) {
            return super.visit(tree, ctx);
        }
        project = tree.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (project == null) {
            return (J) tree;
        }
        removed.clear();
        removedFromBuildscript.clear();
        J after = super.visit(tree, ctx);
        if (after == null || removed.isEmpty() && removedFromBuildscript.isEmpty()) {
            return after;
        }
        J marked = after.withMarkers(after.getMarkers().setByType(update(project, removed, removedFromBuildscript, ctx)));
        return new RemoveEmptyConfigurations().visit(marked, ctx);
    }

    /**
     * The marker of the visited file's project once its pins are gone.
     */
    protected GradleProject update(GradleProject project, List<GroupArtifactVersion> removed,
                                   List<GroupArtifactVersion> removedFromBuildscript, ExecutionContext ctx) {
        GradleProject updated = withoutPins(project, removed, ctx);
        return removedFromBuildscript.isEmpty() ? updated :
                updated.withBuildscript(withoutPins(updated.getBuildscript(), removedFromBuildscript, ctx));
    }

    @Override
    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
        if (!isEachDependency(m, getCursor()) || m.getArguments().size() != 1 || !(m.getArguments().get(0) instanceof J.Lambda)) {
            return m;
        }
        J.Lambda closure = (J.Lambda) m.getArguments().get(0);
        if (!(closure.getBody() instanceof J.Block)) {
            return m;
        }
        J.Block body = (J.Block) closure.getBody();
        boolean inBuildscript = isInside(getCursor(), METHOD_BUILDSCRIPT);
        List<Statement> statements = ListUtils.map(body.getStatements(), s ->
                s instanceof J.If ? withoutRedundantPins((J.If) s, inBuildscript, ctx) : s);
        if (statements == body.getStatements()) {
            return m;
        }
        J.Block remaining = body.withStatements(statements);
        //noinspection DataFlowIssue
        return isEmpty(remaining) ? null : m.withArguments(singletonList(closure.withBody(remaining)));
    }

    /**
     * @return the chain of rules without its redundant pins, or null when none of its rules is left.
     */
    private J.@Nullable If withoutRedundantPins(J.If rule, boolean inBuildscript, ExecutionContext ctx) {
        J.If r = rule;
        J.If.Else otherwise = r.getElsePart();
        if (otherwise != null && otherwise.getBody() instanceof J.If) {
            J.If next = withoutRedundantPins((J.If) otherwise.getBody(), inBuildscript, ctx);
            if (next != otherwise.getBody()) {
                r = r.withElsePart(next == null ? null : otherwise.withBody(next));
            }
        }

        Pins pins = Pins.of(r);
        if (pins == null) {
            return r;
        }
        Set<String> redundant = redundantNames(pins, r.getElsePart(), inBuildscript, ctx);
        if (redundant.isEmpty()) {
            return r;
        }
        Expression names = pins.getNames() == null ? null : without(pins.getNames(), redundant);
        if (names != null) {
            J.Binary condition = (J.Binary) r.getIfCondition().getTree();
            condition = condition.getLeft() == pins.getNames() ? condition.withLeft(names) : condition.withRight(names);
            return r.withIfCondition(r.getIfCondition().withTree(condition));
        }
        return r.getElsePart() == null ? null : ((J.If) r.getElsePart().getBody()).withPrefix(r.getPrefix());
    }

    private Set<String> redundantNames(Pins pins, J.If.@Nullable Else otherwise, boolean inBuildscript, ExecutionContext ctx) {
        GradleProject gp = Objects.requireNonNull(project);
        GradleBuildscript buildscript = gp.getBuildscript();
        if (inBuildscript && buildscript == null) {
            return Collections.emptySet();
        }

        // A rule that names no artifact pins all that the group has
        Collection<String> names = pins.getNames() == null ? pinnedNames(pins.getGroup(), pins.getVersion(), inBuildscript) : pins.names();
        List<GroupArtifactVersion> candidates = new ArrayList<>();
        for (String name : names) {
            GroupArtifactVersion pin = new GroupArtifactVersion(pins.getGroup(), name, pins.getVersion());
            // Without this pin, a later branch would apply to the artifact
            if (!mayMatch(otherwise, pin) && isCandidate(pin, pins.getBecause(), inBuildscript, ctx)) {
                candidates.add(pin);
            }
        }
        if (candidates.isEmpty()) {
            return Collections.emptySet();
        }

        List<GroupArtifactVersion> redundant = redundantPins(candidates, inBuildscript, ctx);
        if (pins.getNames() == null && redundant.size() < names.size()) {
            return Collections.emptySet();
        }
        (inBuildscript ? removedFromBuildscript : removed).addAll(redundant);
        Set<String> redundantNames = new LinkedHashSet<>();
        for (GroupArtifactVersion pin : redundant) {
            redundantNames.add(pin.getArtifactId());
        }
        return redundantNames;
    }

    /**
     * The artifacts that a rule for a whole group pins.
     */
    protected Collection<String> pinnedNames(String group, String version, boolean inBuildscript) {
        return resolvedNames(configurations(inBuildscript), group);
    }

    protected List<GroupArtifactVersion> redundantPins(List<GroupArtifactVersion> candidates, boolean inBuildscript, ExecutionContext ctx) {
        GradleProject gp = Objects.requireNonNull(project);
        List<GradleDependencyConfiguration> without = inBuildscript ?
                withoutPins(gp.getBuildscript(), candidates, ctx).getConfigurations() :
                withoutPins(gp, candidates, ctx).getConfigurations();
        List<GroupArtifactVersion> redundant = new ArrayList<>();
        for (GroupArtifactVersion pin : candidates) {
            if (isRedundant(pin, versionsWithoutPin(pin, configurations(inBuildscript), without))) {
                redundant.add(pin);
            }
        }
        return redundant;
    }

    private List<GradleDependencyConfiguration> configurations(boolean inBuildscript) {
        GradleProject gp = Objects.requireNonNull(project);
        return inBuildscript ? gp.getBuildscript().getConfigurations() : gp.getConfigurations();
    }

    private static Set<String> resolvedNames(List<GradleDependencyConfiguration> configurations, String group) {
        Set<String> names = new LinkedHashSet<>();
        for (GradleDependencyConfiguration conf : configurations) {
            if (conf.isCanBeResolved()) {
                for (ResolvedDependency resolved : conf.getResolved()) {
                    if (group.equals(resolved.getGroupId())) {
                        names.add(resolved.getArtifactId());
                    }
                }
            }
        }
        return names;
    }

    public static List<String> versionsWithoutPin(GroupArtifactVersion pin, List<GradleDependencyConfiguration> before,
                                                   List<GradleDependencyConfiguration> after) {
        Map<String, GradleDependencyConfiguration> afterByName = new HashMap<>();
        for (GradleDependencyConfiguration conf : after) {
            afterByName.put(conf.getName(), conf);
        }
        List<String> versions = new ArrayList<>();
        for (GradleDependencyConfiguration conf : before) {
            if (resolvesTo(conf, pin)) {
                ResolvedDependency resolved = afterByName.get(conf.getName()).findResolvedDependency(pin.getGroupId(), pin.getArtifactId());
                // Nothing else gives the dependency a version Gradle can resolve
                versions.add(resolved == null ? "" : resolved.getVersion());
            }
        }
        return versions;
    }

    private static boolean resolvesTo(GradleDependencyConfiguration conf, GroupArtifactVersion pin) {
        if (!conf.isCanBeResolved()) {
            return false;
        }
        ResolvedDependency resolved = conf.findResolvedDependency(pin.getGroupId(), pin.getArtifactId());
        return resolved != null && resolved.getVersion().equals(pin.getVersion());
    }

    private static boolean mayMatch(J.If.@Nullable Else otherwise, GroupArtifactVersion pin) {
        if (otherwise == null) {
            return false;
        }
        if (!(otherwise.getBody() instanceof J.If)) {
            return true;
        }
        J.If next = (J.If) otherwise.getBody();
        Pins pins = Pins.of(next);
        return pins == null ||
               pins.getGroup().equals(pin.getGroupId()) && (pins.getNames() == null || pins.names().contains(pin.getArtifactId())) ||
               mayMatch(next.getElsePart(), pin);
    }

    /**
     * The marker records each version a rule picks as a strict constraint. This drops the ones of the given pins, and
     * resolves again each configuration that resolves a pinned version.
     */
    public static GradleProject withoutPins(GradleProject project, List<GroupArtifactVersion> pins, ExecutionContext ctx) {
        return project.mapConfigurations(conf -> withoutPins(conf, pins, project.getMavenRepositories(), ctx), ctx);
    }

    private static GradleBuildscript withoutPins(GradleBuildscript buildscript, List<GroupArtifactVersion> pins, ExecutionContext ctx) {
        return buildscript.mapConfigurations(conf -> withoutPins(conf, pins, buildscript.getMavenRepositories(), ctx), ctx);
    }

    private static GradleDependencyConfiguration withoutPins(GradleDependencyConfiguration conf, List<GroupArtifactVersion> pins,
                                                             List<MavenRepository> repositories, ExecutionContext ctx) {
        GradleDependencyConfiguration updated = conf.mapConstraints(c -> {
            for (GroupArtifactVersion pin : pins) {
                if (Objects.equals(pin.getGroupId(), c.getGroupId()) && pin.getArtifactId().equals(c.getArtifactId()) &&
                    Objects.equals(pin.getVersion(), c.getStrictVersion())) {
                    return null;
                }
            }
            return c;
        }, repositories, ctx);
        if (updated != conf || !conf.isCanBeResolved()) {
            return updated;
        }
        // A rule on one configuration isn't recorded, since a configuration that extends it doesn't run it
        for (GroupArtifactVersion pin : pins) {
            if (resolvesTo(conf, pin)) {
                // A changed copy, so that the project resolves it again
                return conf.withRequested(new ArrayList<>(conf.getRequested()));
            }
        }
        return conf;
    }

    /**
     * A version that a rule in a block like {@code subprojects} pins for every configuration of the block's projects.
     */
    @Value
    public static class SharedPin {
        String block;
        String group;

        /**
         * Null when the rule is for the whole group.
         */
        @Nullable
        Set<String> names;

        String version;
    }

    /**
     * The pins in a build file that apply to other projects. Pins with a reason, and those a later rule would replace
     * once they are gone, are left out.
     */
    public static List<SharedPin> sharedPins(JavaSourceFile buildFile) {
        List<SharedPin> shared = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.If visitIf(J.If rule, Integer p) {
                String block = DependencyDeclarations.block(getCursor());
                Pins pins = block == null || !isInside(getCursor(), METHOD_EACH_DEPENDENCY) || isInside(getCursor(), METHOD_BUILDSCRIPT) ||
                            !isInside(getCursor(), METHOD_ALL) && !isInside(getCursor(), METHOD_CONFIGURE_EACH) ? null : Pins.of(rule);
                if (pins != null && pins.getBecause() == null) {
                    if (pins.getNames() == null) {
                        if (rule.getElsePart() == null) {
                            shared.add(new SharedPin(block, pins.getGroup(), null, pins.getVersion()));
                        }
                    } else {
                        Set<String> names = pins.names();
                        names.removeIf(name -> mayMatch(rule.getElsePart(), new GroupArtifactVersion(pins.getGroup(), name, pins.getVersion())));
                        shared.add(new SharedPin(block, pins.getGroup(), names, pins.getVersion()));
                    }
                }
                return super.visitIf(rule, p);
            }
        }.visit(buildFile, 0);
        return shared;
    }

    /**
     * What a rule such as {@code if (requested.group == 'g' && requested.name == 'a') { useVersion '1' }} pins.
     */
    @Value
    static class Pins {
        String group;

        /**
         * The part of the condition that names the artifacts, or null when the rule is for the whole group.
         */
        @Nullable
        Expression names;

        Expression useVersion;

        @Nullable
        String because;

        String getVersion() {
            return Objects.requireNonNull(string(useVersion));
        }

        Set<String> names() {
            Set<String> found = new LinkedHashSet<>();
            collectNames(Objects.requireNonNull(names), found);
            return found;
        }

        static @Nullable Pins of(J.If rule) {
            Pins pins = ofAnyVersion(rule);
            return pins == null || string(pins.useVersion) == null ? null : pins;
        }

        /**
         * Also finds a version that isn't a string literal.
         */
        static @Nullable Pins ofAnyVersion(J.If rule) {
            Expression condition = rule.getIfCondition().getTree();
            String group = comparedTo(condition, "group");
            Expression names = null;
            if (group == null) {
                if (!(condition instanceof J.Binary) || ((J.Binary) condition).getOperator() != J.Binary.Type.And) {
                    return null;
                }
                J.Binary and = (J.Binary) condition;
                group = comparedTo(and.getLeft(), "group");
                names = and.getRight();
                if (group == null) {
                    group = comparedTo(and.getRight(), "group");
                    names = and.getLeft();
                }
                if (group == null || !collectNames(names, new HashSet<>())) {
                    return null;
                }
            }

            Expression version = null;
            String because = null;
            Statement then = rule.getThenPart();
            for (Statement s : then instanceof J.Block ? ((J.Block) then).getStatements() : singletonList(then)) {
                J statement = s instanceof J.Return ? ((J.Return) s).getExpression() : s;
                if (!(statement instanceof J.MethodInvocation) || ((J.MethodInvocation) statement).getArguments().size() != 1) {
                    return null;
                }
                J.MethodInvocation call = (J.MethodInvocation) statement;
                if (METHOD_USE_VERSION.equals(call.getSimpleName()) && version == null) {
                    version = call.getArguments().get(0);
                } else if (METHOD_BECAUSE.equals(call.getSimpleName())) {
                    because = string(call.getArguments().get(0));
                    because = because == null ? "" : because;
                } else {
                    return null;
                }
            }
            return version == null ? null : new Pins(group, names, version, because);
        }
    }

    /**
     * @return false when the condition is not only about which names match.
     */
    private static boolean collectNames(Expression condition, Set<String> names) {
        if (condition instanceof J.Parentheses && ((J.Parentheses<?>) condition).getTree() instanceof Expression) {
            return collectNames((Expression) ((J.Parentheses<?>) condition).getTree(), names);
        }
        if (condition instanceof J.Binary && ((J.Binary) condition).getOperator() == J.Binary.Type.Or) {
            return collectNames(((J.Binary) condition).getLeft(), names) && collectNames(((J.Binary) condition).getRight(), names);
        }
        List<Expression> elements = listElements(condition);
        if (elements != null) {
            for (Expression element : elements) {
                String name = string(element);
                if (name == null) {
                    return false;
                }
                names.add(name);
            }
            return !elements.isEmpty();
        }
        String name = comparedTo(condition, "name");
        if (name != null) {
            names.add(name);
        }
        return name != null;
    }

    /**
     * @return the elements of {@code name in ['a', 'b']} or {@code name in listOf("a", "b")}.
     */
    private static @Nullable List<Expression> listElements(Expression condition) {
        if (condition instanceof G.Binary) {
            G.Binary in = (G.Binary) condition;
            return in.getOperator() == G.Binary.Type.In && isField(in.getLeft(), "name") && in.getRight() instanceof G.ListLiteral ?
                    ((G.ListLiteral) in.getRight()).getElements() : null;
        }
        if (condition instanceof K.Binary) {
            K.Binary in = (K.Binary) condition;
            return in.getOperator() == K.Binary.Type.Contains && isField(in.getLeft(), "name") && in.getRight() instanceof J.MethodInvocation &&
                   isListOf((J.MethodInvocation) in.getRight()) ?
                    ((J.MethodInvocation) in.getRight()).getArguments() : null;
        }
        return null;
    }

    private static boolean isListOf(J.MethodInvocation method) {
        return method.getSelect() == null && ("listOf".equals(method.getSimpleName()) || "setOf".equals(method.getSimpleName()));
    }

    private static @Nullable Expression without(Expression condition, Set<String> names) {
        if (condition instanceof J.Parentheses) {
            //noinspection unchecked
            J.Parentheses<Expression> parentheses = (J.Parentheses<Expression>) condition;
            Expression tree = without(parentheses.getTree(), names);
            return tree == null ? null :
                    tree instanceof J.Binary && ((J.Binary) tree).getOperator() == J.Binary.Type.Or ? parentheses.withTree(tree) :
                            tree.withPrefix(parentheses.getPrefix());
        }
        if (condition instanceof J.Binary && ((J.Binary) condition).getOperator() == J.Binary.Type.Or) {
            J.Binary or = (J.Binary) condition;
            Expression left = without(or.getLeft(), names);
            Expression right = without(or.getRight(), names);
            if (left != null && right != null) {
                return or.withLeft(left).withRight(right);
            }
            return left == null && right == null ? null : (left == null ? right : left).withPrefix(or.getPrefix());
        }
        if (condition instanceof G.Binary) {
            G.ListLiteral list = (G.ListLiteral) ((G.Binary) condition).getRight();
            JContainer<Expression> elements = without(list.getPadding().getElements(), names);
            return elements == null ? null : ((G.Binary) condition).withRight(list.getPadding().withElements(elements));
        }
        if (condition instanceof K.Binary) {
            J.MethodInvocation listOf = (J.MethodInvocation) ((K.Binary) condition).getRight();
            JContainer<Expression> elements = without(listOf.getPadding().getArguments(), names);
            return elements == null ? null : ((K.Binary) condition).withRight(listOf.getPadding().withArguments(elements));
        }
        return names.contains(comparedTo(condition, "name")) ? null : condition;
    }

    private static @Nullable JContainer<Expression> without(JContainer<Expression> container, Set<String> names) {
        List<JRightPadded<Expression>> before = container.getPadding().getElements();
        List<JRightPadded<Expression>> after = ListUtils.map(before, e -> names.contains(string(e.getElement())) ? null : e);
        if (after.isEmpty()) {
            return null;
        }
        after = ListUtils.mapFirst(after, e -> e.withElement(e.getElement().withPrefix(before.get(0).getElement().getPrefix())));
        after = ListUtils.mapLast(after, e -> e.withAfter(before.get(before.size() - 1).getAfter()));
        return container.getPadding().withElements(after);
    }

    /**
     * @return {@code x} for {@code requested.field == 'x'}, either way around.
     */
    private static @Nullable String comparedTo(Expression condition, String field) {
        if (!(condition instanceof J.Binary) || ((J.Binary) condition).getOperator() != J.Binary.Type.Equal) {
            return null;
        }
        J.Binary equal = (J.Binary) condition;
        return isField(equal.getLeft(), field) ? string(equal.getRight()) :
                isField(equal.getRight(), field) ? string(equal.getLeft()) : null;
    }

    private static boolean isField(Expression expression, String name) {
        return expression instanceof J.FieldAccess && name.equals(((J.FieldAccess) expression).getSimpleName());
    }

    private static @Nullable String string(Expression expression) {
        return expression instanceof J.Literal && ((J.Literal) expression).getValue() instanceof String ?
                (String) ((J.Literal) expression).getValue() : null;
    }

    private static boolean isEachDependency(J.MethodInvocation m, Cursor cursor) {
        if (!METHOD_EACH_DEPENDENCY.equals(m.getSimpleName())) {
            return false;
        }
        return m.getSelect() == null ? isInside(cursor, METHOD_RESOLUTION_STRATEGY) :
                m.getSelect() instanceof J.Identifier &&
                METHOD_RESOLUTION_STRATEGY.equals(((J.Identifier) m.getSelect()).getSimpleName());
    }

    static boolean isInside(Cursor cursor, String methodName) {
        return cursor.dropParentUntil(value -> value == Cursor.ROOT_VALUE ||
                                               value instanceof J.MethodInvocation &&
                                               methodName.equals(((J.MethodInvocation) value).getSimpleName()))
                       .getValue() != Cursor.ROOT_VALUE;
    }

    private static boolean isEmpty(J.Block block) {
        for (Statement s : block.getStatements()) {
            if (!(s instanceof J.Return) || ((J.Return) s).getExpression() != null) {
                return false;
            }
        }
        return true;
    }

    private static class RemoveEmptyConfigurations extends JavaIsoVisitor<ExecutionContext> {
        @Override
        public J.@Nullable MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            // Track original statement count for configurations { } blocks
            int originalSize = -1;
            boolean shared = "subprojects".equals(method.getSimpleName()) || "allprojects".equals(method.getSimpleName()) ||
                             "project".equals(method.getSimpleName()) && method.getSelect() == null;
            int body = method.getArguments().size() - 1;
            if ((METHOD_CONFIGURATIONS.equals(method.getSimpleName()) || shared) &&
                (shared ? body >= 0 : body == 0) && method.getArguments().get(body) instanceof J.Lambda) {

                J.Lambda lambda = (J.Lambda) method.getArguments().get(body);
                if (lambda.getBody() instanceof J.Block) {
                    originalSize = ((J.Block) lambda.getBody()).getStatements().size();
                }
            }

            // Visit children first
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

            // Handle removal of empty blocks:
            // 1. configurations.all { } or configurations.<configName> { }
            // 2. resolutionStrategy { } blocks
            // 3. Nested configuration blocks inside configurations { }
            // 4. Empty configurations { } block itself
            // 5. configurations.named("...") { } (Kotlin DSL)
            if (isEmptyConfigurationsAll(m, getCursor()) || isEmptyConfigurationsBlock(m) ||
                isEmptyResolutionStrategyBlock(m) || isEmptyNestedConfigurationBlock(m, getCursor()) ||
                isEmptyConfigurationsMethodBlock(m) || isEmptyNamedConfigurationBlock(m, getCursor())) {
                return null;
            }

            if (shared && originalSize > 0 && m != method) {
                J.Block remaining = getBlockFromLambdaArg(m, body);
                if (remaining == null || isEmpty(remaining)) {
                    return null;
                }
                // What is left of a last statement, which a closure returns
                J.Block nonEmpty = remaining.withStatements(ListUtils.map(remaining.getStatements(), s ->
                        s instanceof J.Return && ((J.Return) s).getExpression() == null ? null : s));
                m = m.withArguments(ListUtils.mapLast(m.getArguments(), a -> ((J.Lambda) a).withBody(nonEmpty)));
            }

            // For configurations { }, clean up whitespace if statements were removed
            if (originalSize > 0 && m.getArguments().get(body) instanceof J.Lambda) {

                J.Lambda newLambda = (J.Lambda) m.getArguments().get(body);
                if (newLambda.getBody() instanceof J.Block) {
                    J.Block newBlock = (J.Block) newLambda.getBody();
                    int newSize = newBlock.getStatements().size();

                    if (newSize < originalSize && newSize > 0) {
                        // Statements were removed - clean up whitespace
                        newBlock = cleanupBlockWhitespace(newBlock);
                        J.Lambda cleaned = newLambda.withBody(newBlock);
                        m = m.withArguments(ListUtils.mapLast(m.getArguments(), a -> cleaned));
                    }
                }
            }

            return m;
        }

        private static J.Block cleanupBlockWhitespace(J.Block block) {
            // Clean up the block's end space
            Space endSpace = block.getEnd();
            String endWs = endSpace.getWhitespace();
            int endNewlineCount = endWs.length() - endWs.replace("\n", "").length();
            if (endNewlineCount > 1) {
                int lastNewline = endWs.lastIndexOf('\n');
                block = block.withEnd(endSpace.withWhitespace(endWs.substring(lastNewline)));
            }

            // Also clean up the after-space of the last remaining statement
            List<JRightPadded<Statement>> stmts = block.getPadding().getStatements();
            if (!stmts.isEmpty()) {
                int lastIdx = stmts.size() - 1;
                JRightPadded<Statement> lastStmt = stmts.get(lastIdx);
                Space afterSpace = lastStmt.getAfter();
                String afterWs = afterSpace.getWhitespace();
                int afterNewlineCount = afterWs.length() - afterWs.replace("\n", "").length();
                if (afterNewlineCount > 1) {
                    // Keep only the first newline
                    int firstNewline = afterWs.indexOf('\n');
                    List<JRightPadded<Statement>> newStmts = new ArrayList<>(stmts);
                    newStmts.set(lastIdx, lastStmt.withAfter(afterSpace.withWhitespace(afterWs.substring(0, firstNewline + 1))));
                    block = block.getPadding().withStatements(newStmts);
                }
            }

            return block;
        }

        /**
         * Checks if this is an empty resolutionStrategy { } block.
         */
        private static boolean isEmptyResolutionStrategyBlock(J.MethodInvocation m) {
            if (!METHOD_RESOLUTION_STRATEGY.equals(m.getSimpleName())) {
                return false;
            }
            J.Block block = getBlockFromLambdaArg(m, 0);
            return block != null && isEmpty(block);
        }

        /**
         * Checks if this is an empty configuration block inside configurations { } (e.g., compileClasspath { }).
         */
        private static boolean isEmptyNestedConfigurationBlock(J.MethodInvocation m, Cursor cursor) {
            // Check if we're inside a configurations { } block
            if (!isInside(cursor, METHOD_CONFIGURATIONS)) {
                return false;
            }
            // Skip "all" - handled separately
            if (METHOD_ALL.equals(m.getSimpleName())) {
                return false;
            }
            J.Block block = getBlockFromLambdaArg(m, 0);
            return block != null && isEmpty(block);
        }

        /**
         * Checks if this is an empty configurations.<configName> { } block (e.g., configurations.compileClasspath { }).
         * This handles cases where the resolution strategy was on a specific configuration rather than configurations.all.
         */
        private static boolean isEmptyConfigurationsBlock(J.MethodInvocation m) {
            // Check if select is "configurations" identifier (e.g., configurations.compileClasspath { })
            if (!(m.getSelect() instanceof J.Identifier) ||
                !METHOD_CONFIGURATIONS.equals(((J.Identifier) m.getSelect()).getSimpleName())) {
                return false;
            }
            // Don't handle "all" here - that's handled by isEmptyConfigurationsAll
            if (METHOD_ALL.equals(m.getSimpleName())) {
                return false;
            }
            J.Block block = getBlockFromLambdaArg(m, 0);
            return block != null && isEmpty(block);
        }

        private static boolean isEmptyConfigurationsAll(J.MethodInvocation m, Cursor cursor) {
            if (!METHOD_ALL.equals(m.getSimpleName())) {
                return false;
            }
            // Check for two patterns:
            // 1. configurations.all { } - select is "configurations" identifier
            // 2. all { } inside configurations { } block - select is null
            boolean isConfigurationsAll = false;
            if (m.getSelect() instanceof J.Identifier &&
                METHOD_CONFIGURATIONS.equals(((J.Identifier) m.getSelect()).getSimpleName())) {
                isConfigurationsAll = true;
            } else if (m.getSelect() == null) {
                // Check if we're inside a configurations { } block
                isConfigurationsAll = isInside(cursor, METHOD_CONFIGURATIONS);
            }
            if (!isConfigurationsAll) {
                return false;
            }
            J.Block block = getBlockFromLambdaArg(m, 0);
            return block != null && isEmpty(block);
        }

        /**
         * Checks if this is an empty configurations.named("...") { } block (Kotlin DSL pattern).
         * Also handles named("...") { } inside a configurations { } block.
         */
        private static boolean isEmptyNamedConfigurationBlock(J.MethodInvocation m, Cursor cursor) {
            if (!METHOD_NAMED.equals(m.getSimpleName())) {
                return false;
            }
            // Check for two patterns:
            // 1. configurations.named("...") { } - select is "configurations" identifier
            // 2. named("...") { } inside configurations { } block - select is null
            boolean isConfigurationsNamed = false;
            if (m.getSelect() instanceof J.Identifier &&
                METHOD_CONFIGURATIONS.equals(((J.Identifier) m.getSelect()).getSimpleName())) {
                isConfigurationsNamed = true;
            } else if (m.getSelect() == null) {
                isConfigurationsNamed = isInside(cursor, METHOD_CONFIGURATIONS);
            }
            if (!isConfigurationsNamed) {
                return false;
            }
            // named() takes a string argument and a lambda: named("configName") { }
            J.Block block = getBlockFromLambdaArg(m, 1);
            return block != null && isEmpty(block);
        }

        /**
         * Checks if this is an empty configurations { } block (method name is "configurations" with no select).
         */
        private static boolean isEmptyConfigurationsMethodBlock(J.MethodInvocation m) {
            if (!METHOD_CONFIGURATIONS.equals(m.getSimpleName())) {
                return false;
            }
            // Only for configurations { } block (no select)
            if (m.getSelect() != null) {
                return false;
            }
            J.Block block = getBlockFromLambdaArg(m, 0);
            return block != null && isEmpty(block);
        }

        /**
         * Extracts a J.Block from a lambda argument at the specified index.
         * Returns null if the argument is not a lambda with a block body.
         */
        private static J.@Nullable Block getBlockFromLambdaArg(J.MethodInvocation m, int argIndex) {
            if (m.getArguments().size() <= argIndex) {
                return null;
            }
            Expression arg = m.getArguments().get(argIndex);
            if (!(arg instanceof J.Lambda)) {
                return null;
            }
            J.Lambda lambda = (J.Lambda) arg;
            if (!(lambda.getBody() instanceof J.Block)) {
                return null;
            }
            return (J.Block) lambda.getBody();
        }
    }
}
