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
package org.openrewrite.gradle.trait;

import lombok.Getter;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.gradle.internal.DependencyDeclarations;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.trait.Trait;
import org.openrewrite.trait.VisitFunction2;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;

import org.openrewrite.maven.tree.Dependency;

@Value
public class GradleDependency implements Trait<J.MethodInvocation> {

    private static final MethodMatcher DEPENDENCY_DSL_MATCHER = new MethodMatcher("DependencyHandlerSpec *(..)");

    private static @Nullable GradleProject getGradleProject(Cursor cursor) {
        SourceFile sourceFile = cursor.firstEnclosing(SourceFile.class);
        if (sourceFile == null) {
            return null;
        }

        Optional<GradleProject> maybeGp = sourceFile.getMarkers().findFirst(GradleProject.class);
        return maybeGp.orElse(null);
    }

    private static boolean withinBlock(Cursor cursor, String name) {
        Cursor parentCursor = cursor.getParent();
        while (parentCursor != null) {
            if (parentCursor.getValue() instanceof J.MethodInvocation) {
                J.MethodInvocation m = parentCursor.getValue();
                if (m.getSimpleName().equals(name)) {
                    return true;
                }
            }
            parentCursor = parentCursor.getParent();
        }

        return false;
    }

    private static boolean withinDependenciesBlock(Cursor cursor) {
        return withinBlock(cursor, "dependencies");
    }

    private static boolean withinDependencyConstraintsBlock(Cursor cursor) {
        return withinBlock(cursor, "constraints") && withinDependenciesBlock(cursor);
    }

    private static @Nullable GradleDependencyConfiguration getConfiguration(@Nullable GradleProject gradleProject, J.MethodInvocation methodInvocation) {
        if (gradleProject == null) {
            return null;
        }

        String methodName = methodInvocation.getSimpleName();
        if ("classpath".equals(methodName)) {
            return gradleProject.getBuildscript().getConfiguration(methodName);
        }
        return gradleProject.getConfiguration(methodName);
    }

    public static boolean isDependencyDeclaration(Cursor cursor) {
        return isDeclaration(cursor, false);
    }

    static boolean isDeclaration(Cursor cursor, boolean constraints) {
        Object object = cursor.getValue();
        if (!(object instanceof J.MethodInvocation)) {
            return false;
        }
        J.MethodInvocation methodInvocation = (J.MethodInvocation) object;

        if (!withinDependenciesBlock(cursor) || "constraints".equals(methodInvocation.getSimpleName())) {
            return false;
        }

        GradleProject gradleProject = getGradleProject(cursor);
        GradleDependencyConfiguration gdc = getConfiguration(gradleProject, methodInvocation);
        if (withinDependencyConstraintsBlock(cursor)) {
            // A dependency constraint is different from an actual dependency
            return constraints && gdc != null;
        }

        if (gdc == null && !(DEPENDENCY_DSL_MATCHER.matches(methodInvocation) && !"project".equals(methodInvocation.getSimpleName()))) {
            return false;
        }

        // If the DSL matcher matches, this is definitely a dependency (Groovy with type attribution)
        if (DEPENDENCY_DSL_MATCHER.matches(methodInvocation)) {
            return true;
        }

        // If we have a valid configuration, this is a dependency even without type attribution (Kotlin DSL)
        // This handles cases where methodType is null but Gradle resolved the configuration
        return gdc != null;
    }

    @With
    Cursor cursor;

    /**
     * May have no transitive dependencies; use {@link #getResolvedDependencyWithTransitives()} to walk them.
     */
    @Getter
    ResolvedDependency resolvedDependency;

    /**
     * Like {@code getResolvedDependency()}, but looks up its transitive dependencies in the configuration if it has none.
     */
    public ResolvedDependency getResolvedDependencyWithTransitives() {
        if (!resolvedDependency.getDependencies().isEmpty() || resolvedDependency.getDepth() < 0) {
            return resolvedDependency;
        }
        GradleProject gradleProject = getGradleProject(cursor);
        GradleDependencyConfiguration gdc = getConfiguration(gradleProject, getTree());
        if (gradleProject == null || gdc == null) {
            return resolvedDependency;
        }
        List<GradleDependencyConfiguration> resolvable = gdc.isCanBeResolved() ?
                singletonList(gdc) : gradleProject.configurationsExtendingFrom(gdc, true);
        for (GradleDependencyConfiguration c : resolvable) {
            if (!c.isCanBeResolved()) {
                continue;
            }
            for (ResolvedDependency rd : c.getDirectResolved()) {
                if (rd.getGroupId().equals(getGroupId()) && rd.getArtifactId().equals(getArtifactId())) {
                    return rd.withRequested(resolvedDependency.getRequested());
                }
            }
        }
        return resolvedDependency;
    }

    /**
     * Gets the resolved group ID of the dependency after Gradle's dependency resolution.
     *
     * @return The resolved group ID (e.g., "com.google.guava" from "com.google.guava:guava:VERSION")
     */
    public String getGroupId() {
        return resolvedDependency.getGroupId();
    }

    /**
     * Gets the resolved artifact ID of the dependency after Gradle's dependency resolution.
     *
     * @return The resolved artifact ID (e.g., "guava" from "com.google.guava:guava:VERSION")
     */
    public String getArtifactId() {
        return resolvedDependency.getArtifactId();
    }

    /**
     * Gets the resolved version of the dependency
     *
     * @return the resolved version of the dependency, after any variable substitutions have taken place
     */
    public String getVersion() {
        return resolvedDependency.getVersion();
    }

    public GroupArtifactVersion getGav() {
        return resolvedDependency.getGav().asGroupArtifactVersion();
    }

    @SuppressWarnings("unused")
    public ResolvedGroupArtifactVersion getResolvedGav() {
        return resolvedDependency.getGav();
    }

    /**
     * Gets the configuration name for this dependency.
     * For example, "implementation", "testImplementation", "api", etc.
     * For platform dependencies wrapped in platform() or enforcedPlatform(),
     * returns the configuration name of the outer method invocation.
     *
     * @return The configuration name
     */
    public String getConfigurationName() {
        return getTree().getSimpleName();
    }

    /**
     * Gets the declared group ID from the dependency declaration.
     * This may be a literal value or a variable name/expression.
     * For platform dependencies, automatically looks at the inner dependency.
     *
     * @return The declared group ID string, or null if it cannot be determined
     */
    public @Nullable String getDeclaredGroupId() {
        // If this is a platform dependency, delegate to the inner dependency
        if (isPlatform()) {
            GradleDependency platformDep = getPlatformDependency();
            return platformDep != null ? platformDep.getDeclaredGroupId() : null;
        }

        J.MethodInvocation m = cursor.getValue();
        List<Expression> depArgs = m.getArguments();

        if (depArgs.isEmpty()) {
            return null;
        }

        Expression arg = depArgs.get(0);

        // Concatenation: "group:artifact:" + version
        String concatenationStart = concatenationStart(arg);
        if (concatenationStart != null) {
            Dependency dep = DependencyNotation.parse(concatenationStart);
            return dep != null ? dep.getGroupId() : null;
        }

        // String literal notation: "group:artifact:version"
        if (arg instanceof J.Literal && ((J.Literal) arg).getValue() instanceof String) {
            Dependency dep =
                    DependencyNotation.parse((String) ((J.Literal) arg).getValue());
            if (dep != null) {
                return dep.getGroupId();
            }
            // Multi-component form: ("group", "artifact", "version")
            if (isMultiComponentDefinition(depArgs)) {
                return (String) ((J.Literal) arg).getValue();
            }
            return null;
        }

        // GString notation: "group:artifact:$version"
        if (arg instanceof G.GString) {
            List<J> strings = ((G.GString) arg).getStrings();
            if (!strings.isEmpty() && strings.get(0) instanceof J.Literal) {
                Dependency dep =
                        DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                return dep != null ? dep.getGroupId() : null;
            }
        }

        // Kotlin string template: "group:artifact:$version"
        if (arg instanceof K.StringTemplate) {
            List<J> strings = ((K.StringTemplate) arg).getStrings();
            if (!strings.isEmpty() && strings.get(0) instanceof J.Literal) {
                Dependency dep =
                        DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                return dep != null ? dep.getGroupId() : null;
            }
        }

        // Map notation - look for "group" entry
        if (depArgs.size() >= 2) {
            for (Expression e : depArgs) {
                if (e instanceof G.MapEntry) {
                    G.MapEntry entry = (G.MapEntry) e;
                    if (entry.getKey() instanceof J.Literal &&
                            "group".equals(((J.Literal) entry.getKey()).getValue())) {
                        return extractValueAsString(entry.getValue());
                    }
                } else if (e instanceof J.Assignment) {
                    J.Assignment assignment = (J.Assignment) e;
                    if (assignment.getVariable() instanceof J.Identifier &&
                            "group".equals(((J.Identifier) assignment.getVariable()).getSimpleName())) {
                        return extractValueAsString(assignment.getAssignment());
                    }
                }
            }
        }

        // Map literal notation
        if (arg instanceof G.MapLiteral) {
            for (G.MapEntry entry : ((G.MapLiteral) arg).getElements()) {
                if (entry.getKey() instanceof J.Literal &&
                        "group".equals(((J.Literal) entry.getKey()).getValue())) {
                    return extractValueAsString(entry.getValue());
                }
            }
        }

        return null;
    }

    /**
     * Gets the declared artifact ID from the dependency declaration.
     * This may be a literal value or a variable name/expression.
     * For platform dependencies, automatically looks at the inner dependency.
     *
     * @return The declared artifact ID string, or null if it cannot be determined
     */
    public @Nullable String getDeclaredArtifactId() {
        // If this is a platform dependency, delegate to the inner dependency
        if (isPlatform()) {
            GradleDependency platformDep = getPlatformDependency();
            return platformDep != null ? platformDep.getDeclaredArtifactId() : null;
        }

        J.MethodInvocation m = cursor.getValue();
        List<Expression> depArgs = m.getArguments();

        if (depArgs.isEmpty()) {
            return null;
        }

        Expression arg = depArgs.get(0);

        // Concatenation: "group:artifact:" + version
        String concatenationStart = concatenationStart(arg);
        if (concatenationStart != null) {
            Dependency dep = DependencyNotation.parse(concatenationStart);
            return dep != null ? dep.getArtifactId() : null;
        }

        // String literal notation: "group:artifact:version"
        if (arg instanceof J.Literal && ((J.Literal) arg).getValue() instanceof String) {
            Dependency dep = DependencyNotation.parse((String) ((J.Literal) arg).getValue());
            if (dep != null) {
                return dep.getArtifactId();
            }
            // Multi-component form: ("group", "artifact", "version")
            if (isMultiComponentDefinition(depArgs) && depArgs.size() >= 2) {
                return (String) ((J.Literal) depArgs.get(1)).getValue();
            }
            return null;
        }

        // GString notation: "group:artifact:$version"
        if (arg instanceof G.GString) {
            List<J> strings = ((G.GString) arg).getStrings();
            if (!strings.isEmpty() && strings.get(0) instanceof J.Literal) {
                Dependency dep = DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                return dep != null ? dep.getArtifactId() : null;
            }
        }

        // Kotlin string template: "group:artifact:$version"
        if (arg instanceof K.StringTemplate) {
            List<J> strings = ((K.StringTemplate) arg).getStrings();
            if (!strings.isEmpty() && strings.get(0) instanceof J.Literal) {
                Dependency dep = DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                return dep != null ? dep.getArtifactId() : null;
            }
        }

        // Map notation - look for "name" or "artifact" entry
        if (depArgs.size() >= 2) {
            for (Expression e : depArgs) {
                if (e instanceof G.MapEntry) {
                    G.MapEntry entry = (G.MapEntry) e;
                    if (entry.getKey() instanceof J.Literal) {
                        String key = (String) ((J.Literal) entry.getKey()).getValue();
                        if ("name".equals(key) || "artifact".equals(key)) {
                            return extractValueAsString(entry.getValue());
                        }
                    }
                } else if (e instanceof J.Assignment) {
                    J.Assignment assignment = (J.Assignment) e;
                    if (assignment.getVariable() instanceof J.Identifier) {
                        String key = ((J.Identifier) assignment.getVariable()).getSimpleName();
                        if ("name".equals(key) || "artifact".equals(key)) {
                            return extractValueAsString(assignment.getAssignment());
                        }
                    }
                }
            }
        }

        // Map literal notation
        if (arg instanceof G.MapLiteral) {
            for (G.MapEntry entry : ((G.MapLiteral) arg).getElements()) {
                if (entry.getKey() instanceof J.Literal) {
                    String key = (String) ((J.Literal) entry.getKey()).getValue();
                    if ("name".equals(key) || "artifact".equals(key)) {
                        return extractValueAsString(entry.getValue());
                    }
                }
            }
        }

        return null;
    }

    /**
     * Whether this is declared in a {@code constraints} block. Only found by matchers that ask for constraints.
     */
    public boolean isConstraint() {
        return withinDependencyConstraintsBlock(cursor);
    }

    /**
     * Gets the declared version from the dependency declaration.
     * This may be a literal value or a variable name/expression.
     * For platform dependencies, automatically looks at the inner dependency.
     * For a constraint, a {@code version} block takes precedence. If it holds more than one version, or one that isn't
     * a literal, the version is null.
     *
     * @return The declared version string (literal or variable name), or null if it cannot be determined
     */
    public @Nullable String getDeclaredVersion() {
        // For version variables, getVersionVariable() already handles this
        String versionVar = getVersionVariable();
        if (versionVar != null) {
            return versionVar;
        }

        // If this is a platform dependency, delegate to the inner dependency
        if (isPlatform()) {
            GradleDependency platformDep = getPlatformDependency();
            return platformDep != null ? platformDep.getDeclaredVersion() : null;
        }

        if (isConstraint()) {
            Set<@Nullable String> versions = versionBlockVersions();
            if (!versions.isEmpty()) {
                return versions.size() == 1 ? versions.iterator().next() : null;
            }
        }
        return notationVersion();
    }

    /**
     * What a {@code version} block sets, with null for anything that isn't a string literal.
     */
    private Set<@Nullable String> versionBlockVersions() {
        Set<@Nullable String> versions = new LinkedHashSet<>();
        new JavaVisitor<Integer>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, Integer i) {
                if (isVersionBlockCall(method, getCursor())) {
                    for (Expression arg : method.getArguments()) {
                        Object value = arg instanceof J.Literal ? ((J.Literal) arg).getValue() : null;
                        versions.add(value instanceof String ? (String) value : null);
                    }
                }
                return super.visitMethodInvocation(method, i);
            }
        }.visit(getTree(), 0);
        return versions;
    }

    private static boolean isVersionBlockCall(J.MethodInvocation method, Cursor cursor) {
        String name = method.getSimpleName();
        return ("strictly".equals(name) || "require".equals(name) || "prefer".equals(name)) && withinBlock(cursor, "version");
    }

    private @Nullable String notationVersion() {
        J.MethodInvocation m = cursor.getValue();
        List<Expression> depArgs = m.getArguments();

        if (depArgs.isEmpty()) {
            return null;
        }

        Expression arg = depArgs.get(0);

        // String literal notation: "group:artifact:version"
        if (arg instanceof J.Literal && ((J.Literal) arg).getValue() instanceof String) {
            Dependency dep =
                    DependencyNotation.parse((String) ((J.Literal) arg).getValue());
            if (dep != null) {
                return dep.getVersion();
            }
            // Multi-component form: ("group", "artifact", "version") or ("group", "artifact", versionVar)
            if (isMultiComponentDefinition(depArgs) && depArgs.size() >= 3) {
                return extractValueAsString(depArgs.get(2));
            }
            return null;
        }

        // Interpolated or concatenated notation with the version written out: "group:artifact:version:$classifier"
        if (arg instanceof G.GString || arg instanceof K.StringTemplate || arg instanceof J.Binary) {
            List<? extends J> parts = arg instanceof G.GString ? ((G.GString) arg).getStrings() :
                    arg instanceof K.StringTemplate ? ((K.StringTemplate) arg).getStrings() : operands(arg);
            String start = leadingText(parts);
            if (endsAfterVersion(start) || parts.stream().allMatch(GradleDependency::isText)) {
                Dependency dep = DependencyNotation.parse(start);
                return dep == null || StringUtils.isBlank(dep.getVersion()) ? null : dep.getVersion();
            }
            return null;
        }

        // Map notation - look for "version" entry
        if (depArgs.size() >= 3) {
            for (Expression e : depArgs) {
                if (e instanceof G.MapEntry) {
                    G.MapEntry entry = (G.MapEntry) e;
                    if (entry.getKey() instanceof J.Literal &&
                            "version".equals(((J.Literal) entry.getKey()).getValue())) {
                        return extractValueAsString(entry.getValue());
                    }
                } else if (e instanceof J.Assignment) {
                    J.Assignment assignment = (J.Assignment) e;
                    if (assignment.getVariable() instanceof J.Identifier &&
                            "version".equals(((J.Identifier) assignment.getVariable()).getSimpleName())) {
                        return extractValueAsString(assignment.getAssignment());
                    }
                }
            }
        }

        // Map literal notation
        if (arg instanceof G.MapLiteral) {
            for (G.MapEntry entry : ((G.MapLiteral) arg).getElements()) {
                if (entry.getKey() instanceof J.Literal &&
                        "version".equals(((J.Literal) entry.getKey()).getValue())) {
                    return extractValueAsString(entry.getValue());
                }
            }
        }

        return null;
    }

    /**
     * Helper method to extract a string v from various expression types.
     * Handles literals, identifiers, field access, method invocations, and GStrings.
     */
    private @Nullable String extractValueAsString(Expression value) {
        if (value instanceof J.Literal) {
            Object literalValue = ((J.Literal) value).getValue();
            return literalValue instanceof String ? (String) literalValue : null;
        }
        if (value instanceof J.Identifier) {
            return ((J.Identifier) value).getSimpleName();
        }
        // Normalize markers only for branches that use printTrimmed
        Expression v = value.withMarkers(Markers.EMPTY);
        if (v instanceof J.FieldAccess) {
            return v.printTrimmed(cursor);
        }
        if (v instanceof J.MethodInvocation) {
            // Handle property('name') or findProperty('name') patterns
            J.MethodInvocation mi = (J.MethodInvocation) v;
            String methodName = mi.getSimpleName();
            if (("property".equals(methodName) || "findProperty".equals(methodName)) &&
                    mi.getArguments().size() == 1 &&
                    mi.getArguments().get(0) instanceof J.Literal) {
                Object arg = ((J.Literal) mi.getArguments().get(0)).getValue();
                if (arg instanceof String) {
                    return (String) arg;
                }
            }

            // Also handle project.property('name') and project.findProperty('name')
            if (mi.getSelect() instanceof J.Identifier &&
                    "project".equals(((J.Identifier) mi.getSelect()).getSimpleName()) &&
                    ("property".equals(methodName) || "findProperty".equals(methodName)) &&
                    mi.getArguments().size() == 1 &&
                    mi.getArguments().get(0) instanceof J.Literal) {
                Object arg = ((J.Literal) mi.getArguments().get(0)).getValue();
                if (arg instanceof String) {
                    return (String) arg;
                }
            }
            // For other method invocations, return the full expression
            return v.printTrimmed(cursor);
        } else if (v instanceof G.Binary) {
            G.Binary binary = (G.Binary) v;
            // Handle project.properties['name'] pattern (G.Binary with Access operator)
            if (binary.getOperator() == G.Binary.Type.Access && binary.getRight() instanceof J.Literal) {
                J.Literal right = (J.Literal) binary.getRight();
                if (right.getValue() instanceof String) {
                    return (String) right.getValue();
                }
            }
            // Handle binary expressions like "$guavaVersion" + "-jre"
            if (binary.getLeft() instanceof G.GString) {
                G.GString left = (G.GString) binary.getLeft();
                List<J> strings = left.getStrings();
                if (strings.size() == 1 && strings.get(0) instanceof G.GString.Value) {
                    G.GString.Value gStringValue = (G.GString.Value) strings.get(0);
                    Tree tree = gStringValue.getTree();
                    if (tree instanceof J.Identifier) {
                        return ((J.Identifier) tree).getSimpleName();
                    }
                }
            } else if (binary.getLeft() instanceof J.Identifier) {
                return ((J.Identifier) binary.getLeft()).getSimpleName();
            }
            // For other binary expressions, return the full expression
            return v.printTrimmed(cursor);
        } else if (v instanceof G.GString) {
            G.GString gString = (G.GString) v;
            List<J> strings = gString.getStrings();
            if (!strings.isEmpty() && strings.get(0) instanceof G.GString.Value) {
                G.GString.Value gStringValue = (G.GString.Value) strings.get(0);
                Tree tree = gStringValue.getTree();
                if (tree instanceof J.Identifier) {
                    return ((J.Identifier) tree).getSimpleName();
                }
                if (tree instanceof J.FieldAccess) {
                    return tree.printTrimmed(cursor);
                }
                if (tree instanceof J.MethodInvocation) {
                    // Recursively handle method invocations within GString
                    return extractValueAsString((J.MethodInvocation) tree);
                }
                if (tree instanceof G.Binary) {
                    // Recursively handle binary expressions within GString
                    return extractValueAsString((G.Binary) tree);
                }
            }
        } else if (v instanceof K.StringTemplate) {
            K.StringTemplate template = (K.StringTemplate) v;
            List<J> strings = template.getStrings();
            if (!strings.isEmpty() && strings.get(0) instanceof K.StringTemplate.Expression) {
                K.StringTemplate.Expression templateExp = (K.StringTemplate.Expression) strings.get(0);
                Tree tree = templateExp.getTree();
                if (tree instanceof J.Identifier) {
                    return ((J.Identifier) tree).getSimpleName();
                }
            }
        }
        return null;
    }

    /**
     * Checks if this dependency declaration uses platform() or enforcedPlatform().
     *
     * @return true if the dependency is wrapped in platform() or enforcedPlatform()
     */
    public boolean isPlatform() {
        J.MethodInvocation m = cursor.getValue();
        if (m.getArguments().isEmpty()) {
            return false;
        }
        Expression firstArg = m.getArguments().get(0);
        if (!(firstArg instanceof J.MethodInvocation)) {
            return false;
        }
        String methodName = ((J.MethodInvocation) firstArg).getSimpleName();
        return "platform".equals(methodName) || "enforcedPlatform".equals(methodName);
    }

    /**
     * Gets the inner dependency if this dependency uses platform() or enforcedPlatform().
     * For example, for {@code implementation platform("com.example:bom:1.0")}, this returns
     * the GradleDependency representing {@code platform("com.example:bom:1.0")}.
     *
     * @return The inner GradleDependency if this is a platform dependency, or null otherwise
     */
    public @Nullable GradleDependency getPlatformDependency() {
        J.MethodInvocation m = cursor.getValue();
        if (m.getArguments().isEmpty()) {
            return null;
        }
        Expression firstArg = m.getArguments().get(0);
        if (!(firstArg instanceof J.MethodInvocation)) {
            return null;
        }
        J.MethodInvocation platformMethod = (J.MethodInvocation) firstArg;
        String methodName = platformMethod.getSimpleName();
        if (!"platform".equals(methodName) && !"enforcedPlatform".equals(methodName)) {
            return null;
        }

        // Create a GradleDependency for the inner platform() method invocation
        // We can reuse the same ResolvedDependency since it represents the same actual dependency
        // The cursor should point to the platform() method itself
        Cursor platformCursor = new Cursor(cursor, platformMethod);
        return new GradleDependency(platformCursor, resolvedDependency);
    }

    /**
     * Gets the version variable name if the dependency's version is specified via a variable reference
     * rather than a literal value. Handles various dependency notation formats.
     * If this dependency uses platform() or enforcedPlatform(), this method automatically
     * looks at the inner dependency declaration.
     *
     * @return The variable name used for the version, or null if the version is a literal or cannot be determined
     */
    public @Nullable String getVersionVariable() {
        // If this is a platform dependency, delegate to the inner dependency
        if (isPlatform()) {
            GradleDependency platformDep = getPlatformDependency();
            return platformDep != null ? platformDep.getVersionVariable() : null;
        }

        J.MethodInvocation m = cursor.getValue();
        List<Expression> depArgs = m.getArguments();

        if (depArgs.isEmpty()) {
            return null;
        }

        // Handle multi-component definition with variable reference: ("group", "artifact", versionVar)
        if (depArgs.size() >= 3 && depArgs.get(2) instanceof J.Identifier && isMultiComponentDefinition(depArgs)) {
            return ((J.Identifier) depArgs.get(2)).getSimpleName();
        }

        Expression arg = depArgs.get(0);

        // Handle concatenation: "group:artifact:" + version
        String concatenationStart = concatenationStart(arg);
        if (concatenationStart != null && ((J.Binary) arg).getLeft() instanceof J.Literal &&
                versionStart(concatenationStart) == concatenationStart.length()) {
            Expression version = ((J.Binary) arg).getRight();
            if (version instanceof J.Identifier) {
                return ((J.Identifier) version).getSimpleName();
            }
            if (version instanceof J.FieldAccess) {
                return version.printTrimmed(cursor);
            }
            if (version instanceof J.MethodInvocation) {
                return extractPropertyNameFromMethodInvocation((J.MethodInvocation) version);
            }
            if (version instanceof G.Binary) {
                return extractPropertyNameFromGBinary((G.Binary) version);
            }
        }

        // Handle "group:artifact:$version" patterns with GString
        if (arg instanceof G.GString) {
            List<J> strings = ((G.GString) arg).getStrings();
            if (strings.size() == 2 && strings.get(0) instanceof J.Literal && strings.get(1) instanceof G.GString.Value &&
                    !endsAfterVersion(String.valueOf(((J.Literal) strings.get(0)).getValue()))) {
                Object versionTree = ((G.GString.Value) strings.get(1)).getTree();
                if (versionTree instanceof J.Identifier) {
                    return ((J.Identifier) versionTree).getSimpleName();
                }
                if (versionTree instanceof J.FieldAccess) {
                    return ((J.FieldAccess) versionTree).printTrimmed(cursor);
                }
                if (versionTree instanceof J.MethodInvocation) {
                    // Handle property('version') or findProperty('version')
                    String propName = extractPropertyNameFromMethodInvocation((J.MethodInvocation) versionTree);
                    if (propName != null) {
                        return propName;
                    }
                } else if (versionTree instanceof G.Binary) {
                    // Handle properties['version']
                    String propName = extractPropertyNameFromGBinary((G.Binary) versionTree);
                    if (propName != null) {
                        return propName;
                    }
                }
            }
        }

        // Handle "group:artifact:$version" patterns with Kotlin StringTemplate
        if (arg instanceof K.StringTemplate) {
            List<J> strings = ((K.StringTemplate) arg).getStrings();
            if (strings.size() == 2 && strings.get(0) instanceof J.Literal && strings.get(1) instanceof K.StringTemplate.Expression &&
                    !endsAfterVersion(String.valueOf(((J.Literal) strings.get(0)).getValue()))) {
                Object versionTree = ((K.StringTemplate.Expression) strings.get(1)).getTree();
                if (versionTree instanceof J.Identifier) {
                    return ((J.Identifier) versionTree).getSimpleName();
                }
                if (versionTree instanceof J.MethodInvocation) {
                    String propName = extractPropertyNameFromMethodInvocation((J.MethodInvocation) versionTree);
                    if (propName != null) {
                        return propName;
                    }
                }
            }
        }

        // Handle map notation, with the version in any position: group: 'x', name: 'y', version: variableName
        Expression versionExp = mapNotationVersion(depArgs);
        if (versionExp != null) {
            if (versionExp instanceof J.Identifier) {
                return ((J.Identifier) versionExp).getSimpleName();
            }
            if (versionExp instanceof J.FieldAccess) {
                return versionExp.printTrimmed(cursor);
            }
            if (versionExp instanceof J.MethodInvocation) {
                // Handle property('version') or findProperty('version')
                return extractPropertyNameFromMethodInvocation((J.MethodInvocation) versionExp);
            }
            if (versionExp instanceof G.Binary) {
                // Handle properties['version']
                return extractPropertyNameFromGBinary((G.Binary) versionExp);
            } else if (versionExp instanceof G.GString) {
                // Handle GString in map notation
                G.GString gString = (G.GString) versionExp;
                List<J> strings = gString.getStrings();
                if (!strings.isEmpty() && strings.get(0) instanceof G.GString.Value) {
                    G.GString.Value versionGStringValue = (G.GString.Value) strings.get(0);
                    Object tree = versionGStringValue.getTree();
                    if (tree instanceof J.Identifier) {
                        return ((J.Identifier) tree).getSimpleName();
                    }
                    if (tree instanceof J.FieldAccess) {
                        return ((J.FieldAccess) tree).printTrimmed(cursor);
                    }
                    if (tree instanceof J.MethodInvocation) {
                        String propName = extractPropertyNameFromMethodInvocation((J.MethodInvocation) tree);
                        if (propName != null) {
                            return propName;
                        }
                    } else if (tree instanceof G.Binary) {
                        String propName = extractPropertyNameFromGBinary((G.Binary) tree);
                        if (propName != null) {
                            return propName;
                        }
                    }
                }
            } else if (versionExp instanceof K.StringTemplate) {
                // Handle Kotlin StringTemplate in map notation
                K.StringTemplate template = (K.StringTemplate) versionExp;
                List<J> strings = template.getStrings();
                if (!strings.isEmpty() && strings.get(0) instanceof K.StringTemplate.Expression) {
                    K.StringTemplate.Expression versionTemplateExpr = (K.StringTemplate.Expression) strings.get(0);
                    Object tree = versionTemplateExpr.getTree();
                    if (tree instanceof J.Identifier) {
                        return ((J.Identifier) tree).getSimpleName();
                    }
                    if (tree instanceof J.FieldAccess) {
                        return ((J.FieldAccess) tree).printTrimmed(cursor);
                    }
                }
            }
        }

        return null;
    }

    /**
     * Checks if this dependency matches the given DependencyMatcher.
     * This is a convenience method that extracts the declared group and artifact IDs
     * and passes them to the matcher.
     *
     * @param matcher The DependencyMatcher to check against
     * @return true if this dependency matches the matcher's patterns
     */
    public boolean matches(DependencyMatcher matcher) {
        String groupId = getDeclaredGroupId();
        String artifactId = getDeclaredArtifactId();

        if (groupId == null || artifactId == null) {
            return false;
        }

        return matcher.matches(getDeclaredGroupId(), getDeclaredArtifactId());
    }

    /**
     * Extract property name from method invocation patterns like property('guavaVersion')
     * or findProperty('guavaVersion').
     */
    private static @Nullable String extractPropertyNameFromMethodInvocation(J.MethodInvocation mi) {
        if ("property".equals(mi.getSimpleName()) || "findProperty".equals(mi.getSimpleName())) {
            if (!mi.getArguments().isEmpty() && mi.getArguments().get(0) instanceof J.Literal) {
                J.Literal literal = (J.Literal) mi.getArguments().get(0);
                if (literal.getValue() instanceof String) {
                    return (String) literal.getValue();
                }
            }
        }
        return null;
    }

    /**
     * Handle Groovy binary access like project.properties['guavaVersion']
     * where the binary operator is Access (bracket notation).
     */
    private static @Nullable String extractPropertyNameFromGBinary(G.Binary binary) {
        if (binary.getOperator() == G.Binary.Type.Access && binary.getRight() instanceof J.Literal) {
            J.Literal right = (J.Literal) binary.getRight();
            if (right.getValue() instanceof String) {
                return (String) right.getValue();
            }
        }
        return null;
    }

    /**
     * Removes the version from a dependency declaration.
     * This method handles various dependency notation formats including string literals,
     * map literals, and map entries.
     * If this dependency uses platform() or enforcedPlatform(), this method automatically
     * operates on the inner dependency declaration.
     *
     * @return A new GradleDependency with the version removed from the cursor's method invocation,
     * or the original GradleDependency if the version cannot be removed
     */
    public GradleDependency removeVersion() {
        J.MethodInvocation m = cursor.getValue();
        J.MethodInvocation updated = m;

        // If this is a platform dependency, we need to update the inner dependency
        if (isPlatform() && m.getArguments().get(0) instanceof J.MethodInvocation) {
            J.MethodInvocation platformMethod = (J.MethodInvocation) m.getArguments().get(0);
            GradleDependency platformDep = getPlatformDependency();
            if (platformDep != null) {
                GradleDependency updatedPlatformDep = platformDep.removeVersion();
                if (updatedPlatformDep != platformDep) {
                    // The inner dependency was modified, so update the outer method invocation
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                            platformMethod.withArguments(updatedPlatformDep.getTree().getArguments())
                    ));
                    return new GradleDependency(new Cursor(cursor.getParent(), updated), resolvedDependency);
                }
            }
            return this;
        }

        if (m.getArguments().get(0) instanceof J.Literal) {
            J.Literal l = (J.Literal) m.getArguments().get(0);
            if (l.getType() == JavaType.Primitive.String) {
                Dependency dep = DependencyNotation.parse((String) l.getValue());
                if (dep != null) {
                    if (dep.getClassifier() != null || (dep.getType() != null && !"jar".equals(dep.getType()))) {
                        return this;
                    }
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                            ChangeStringLiteral.withStringValue(l, DependencyNotation.toStringNotation(dep.withGav(dep.getGav().withVersion(null))))
                    ));
                } else if (isMultiComponentDefinition(m.getArguments()) && m.getArguments().size() >= 3) {
                    // Multi-component form: remove the version (3rd) argument
                    List<Expression> newArgs = new ArrayList<>(m.getArguments().subList(0, 2));
                    if (m.getArguments().size() > 3) {
                        newArgs.addAll(m.getArguments().subList(3, m.getArguments().size()));
                    }
                    updated = m.withArguments(newArgs);
                }
            }
        } else if (m.getArguments().get(0) instanceof G.MapLiteral) {
            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                G.MapLiteral mapLiteral = (G.MapLiteral) arg;
                return mapLiteral.withElements(ListUtils.filter(mapLiteral.getElements(), entry ->
                  !(entry.getKey() instanceof J.Literal && "version".equals(((J.Literal) entry.getKey()).getValue()))));
            }));
        } else if (m.getArguments().get(0) instanceof G.MapEntry) {
            updated = m.withArguments(ListUtils.map(m.getArguments(), arg -> {
                if (!(arg instanceof G.MapEntry)) {
                    return arg;
                }
                G.MapEntry entry = (G.MapEntry) arg;
                if (entry.getKey() instanceof J.Literal && "version".equals(((J.Literal) entry.getKey()).getValue())) {
                    //noinspection DataFlowIssue
                    return null;
                }
                return entry;
            }));
        }

        if (updated == m) {
            return this;
        }

        return new GradleDependency(new Cursor(cursor.getParent(), updated), resolvedDependency);
    }

    /**
     * Updates the declared group ID of a dependency.
     * This method handles various dependency notation formats including string literals,
     * GStrings, map entries, map literals, assignments, and Kotlin string templates.
     * If this dependency uses platform() or enforcedPlatform(), this method automatically
     * operates on the inner dependency declaration.
     *
     * @param newGroupId The new group ID to set
     * @return A new GradleDependency with the updated group ID, or the original if no change was made
     */
    public GradleDependency withDeclaredGroupId(String newGroupId) {
        if (StringUtils.isBlank(newGroupId)) {
            return this;
        }

        J.MethodInvocation m = getTree();

        // Handle platform dependencies
        if (isPlatform() && m.getArguments().get(0) instanceof J.MethodInvocation) {
            GradleDependency platformDep = getPlatformDependency();
            if (platformDep != null) {
                GradleDependency updated = platformDep.withDeclaredGroupId(newGroupId);
                if (updated != platformDep) {
                    return new GradleDependency(new Cursor(cursor.getParent(),
                            m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updated.getTree()))),
                            resolvedDependency);
                }
            }
            return this;
        }

        J.MethodInvocation updated = m;
        Expression firstArg = m.getArguments().get(0);

        if (firstArg instanceof J.Literal) {
            String gav = (String) ((J.Literal) firstArg).getValue();
            if (gav != null) {
                Dependency dep = DependencyNotation.parse(gav);
                if (dep != null && !newGroupId.equals(dep.getGroupId())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withGroupId(newGroupId));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(),
                            arg -> ChangeStringLiteral.withStringValue((J.Literal) arg, DependencyNotation.toStringNotation(updatedDep))));
                } else if (dep == null && isMultiComponentDefinition(m.getArguments())) {
                    // Multi-component form: ("group", "artifact", "version")
                    String currentGroup = (String) ((J.Literal) firstArg).getValue();
                    if (!newGroupId.equals(currentGroup)) {
                        updated = m.withArguments(ListUtils.mapFirst(m.getArguments(),
                                arg -> ChangeStringLiteral.withStringValue((J.Literal) arg, newGroupId)));
                    }
                }
            }
        } else if (firstArg instanceof G.GString) {
            G.GString gstring = (G.GString) firstArg;
            List<J> strings = gstring.getStrings();
            if (strings.size() >= 2 && strings.get(0) instanceof J.Literal) {
                J.Literal literal = (J.Literal) strings.get(0);
                String originalValue = (String) literal.getValue();
                Dependency dep = DependencyNotation.parse(originalValue);
                if (dep != null && !newGroupId.equals(dep.getGroupId())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withGroupId(newGroupId));
                    String replacement = DependencyNotation.toStringNotation(updatedDep);
                    // Preserve trailing colon if present (for version interpolation)
                    if (originalValue.endsWith(":")) {
                        replacement = replacement + ":";
                    }
                    // Update only the literal part, preserve the GString structure with the rest of the elements
                    J.Literal newLiteral = literal.withValue(replacement)
                            .withValueSource(replacement);
                    G.GString updatedGString = gstring.withStrings(ListUtils.mapFirst(strings, s -> newLiteral));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updatedGString));
                }
            }
        } else if (firstArg instanceof G.MapEntry || firstArg instanceof G.MapLiteral) {
            List<G.MapEntry> entries = firstArg instanceof G.MapLiteral ?
                    ((G.MapLiteral) firstArg).getElements() : m.getArguments().stream()
                    .filter(G.MapEntry.class::isInstance)
                    .map(G.MapEntry.class::cast)
                    .collect(toList());

            for (G.MapEntry entry : entries) {
                if (entry.getKey() instanceof J.Literal &&
                        "group".equals(((J.Literal) entry.getKey()).getValue()) &&
                        entry.getValue() instanceof J.Literal) {
                    String currentGroup = (String) ((J.Literal) entry.getValue()).getValue();
                    if (!newGroupId.equals(currentGroup)) {
                        G.MapEntry updatedEntry = entry.withValue(
                                ChangeStringLiteral.withStringValue((J.Literal) entry.getValue(), newGroupId));

                        if (firstArg instanceof G.MapLiteral) {
                            G.MapLiteral mapLiteral = (G.MapLiteral) firstArg;
                            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                                    mapLiteral.withElements(ListUtils.map(mapLiteral.getElements(),
                                            e -> e == entry ? updatedEntry : e))));
                        } else {
                            updated = m.withArguments(ListUtils.map(m.getArguments(),
                                    arg -> arg == entry ? updatedEntry : arg));
                        }
                    }
                    break;
                }
            }
        } else if (firstArg instanceof J.Assignment) {
            List<Expression> updatedArgs = m.getArguments();
            for (Expression updatedArg : updatedArgs) {
                if (updatedArg instanceof J.Assignment) {
                    J.Assignment assignment = (J.Assignment) updatedArg;
                    if (assignment.getVariable() instanceof J.Identifier &&
                            "group".equals(((J.Identifier) assignment.getVariable()).getSimpleName()) &&
                            assignment.getAssignment() instanceof J.Literal) {
                        String currentGroup = (String) ((J.Literal) assignment.getAssignment()).getValue();
                        if (!newGroupId.equals(currentGroup)) {
                            J.Assignment updatedAssignment = assignment.withAssignment(
                                    ChangeStringLiteral.withStringValue((J.Literal) assignment.getAssignment(), newGroupId));
                            updated = m.withArguments(ListUtils.map(m.getArguments(),
                                    arg -> arg == assignment ? updatedAssignment : arg));
                        }
                        break;
                    }
                }
            }
        } else if (firstArg instanceof K.StringTemplate) {
            K.StringTemplate template = (K.StringTemplate) firstArg;
            List<J> strings = template.getStrings();
            if (strings.size() >= 2 && strings.get(0) instanceof J.Literal) {
                J.Literal literal = (J.Literal) strings.get(0);
                String originalValue = (String) literal.getValue();
                Dependency dep = DependencyNotation.parse(originalValue);
                if (dep != null && !newGroupId.equals(dep.getGroupId())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withGroupId(newGroupId));
                    String replacement = DependencyNotation.toStringNotation(updatedDep);
                    if (originalValue.endsWith(":")) {
                        replacement = replacement + ":";
                    }
                    J.Literal newLiteral = literal.withValue(replacement)
                            .withValueSource(replacement);
                    K.StringTemplate updatedTemplate = template.withStrings(ListUtils.mapFirst(strings, s -> newLiteral));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updatedTemplate));
                }
            }
        } else if (concatenationStart(firstArg) != null) {
            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                    mapCoordinates(arg, dep -> dep.withGav(dep.getGav().withGroupId(newGroupId)))));
        }

        return updated == m ? this :
                new GradleDependency(new Cursor(cursor.getParent(), updated), resolvedDependency);
    }

    /**
     * Updates the declared artifact ID of a dependency.
     * This method handles various dependency notation formats including string literals,
     * GStrings, map entries, map literals, assignments, and Kotlin string templates.
     * If this dependency uses platform() or enforcedPlatform(), this method automatically
     * operates on the inner dependency declaration.
     *
     * @param newArtifactId The new artifact ID to set
     * @return A new GradleDependency with the updated artifact ID, or the original if no change was made
     */
    public GradleDependency withDeclaredArtifactId(String newArtifactId) {
        if (StringUtils.isBlank(newArtifactId)) {
            return this;
        }

        J.MethodInvocation m = getTree();

        // Handle platform dependencies
        if (isPlatform() && m.getArguments().get(0) instanceof J.MethodInvocation) {
            GradleDependency platformDep = getPlatformDependency();
            if (platformDep != null) {
                GradleDependency updated = platformDep.withDeclaredArtifactId(newArtifactId);
                if (updated != platformDep) {
                    return new GradleDependency(new Cursor(cursor.getParent(),
                            m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updated.getTree()))),
                            resolvedDependency);
                }
            }
            return this;
        }

        J.MethodInvocation updated = m;
        Expression firstArg = m.getArguments().get(0);

        if (firstArg instanceof J.Literal) {
            String gav = (String) ((J.Literal) firstArg).getValue();
            if (gav != null) {
                Dependency dep = DependencyNotation.parse(gav);
                if (dep != null && !newArtifactId.equals(dep.getArtifactId())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withArtifactId(newArtifactId));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(),
                            arg -> ChangeStringLiteral.withStringValue((J.Literal) arg, DependencyNotation.toStringNotation(updatedDep))));
                } else if (dep == null && isMultiComponentDefinition(m.getArguments()) && m.getArguments().size() >= 2) {
                    // Multi-component form: ("group", "artifact", "version")
                    String currentArtifact = (String) ((J.Literal) m.getArguments().get(1)).getValue();
                    if (!newArtifactId.equals(currentArtifact)) {
                        updated = m.withArguments(ListUtils.map(m.getArguments(), (i, arg) ->
                                i == 1 ? ChangeStringLiteral.withStringValue((J.Literal) arg, newArtifactId) : arg));
                    }
                }
            }
        } else if (firstArg instanceof G.GString) {
            G.GString gstring = (G.GString) firstArg;
            List<J> strings = gstring.getStrings();
            if (strings.size() >= 2 && strings.get(0) instanceof J.Literal) {
                J.Literal literal = (J.Literal) strings.get(0);
                String originalValue = (String) literal.getValue();
                Dependency dep = DependencyNotation.parse(originalValue);
                if (dep != null && !newArtifactId.equals(dep.getArtifactId())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withArtifactId(newArtifactId));
                    String replacement = DependencyNotation.toStringNotation(updatedDep);
                    // Preserve trailing colon if present (for version interpolation)
                    if (originalValue.endsWith(":")) {
                        replacement = replacement + ":";
                    }
                    // Update only the literal part, preserve the GString structure with the rest of the elements
                    J.Literal newLiteral = literal.withValue(replacement)
                            .withValueSource(replacement);
                    G.GString updatedGString = gstring.withStrings(ListUtils.mapFirst(strings, s -> newLiteral));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updatedGString));
                }
            }
        } else if (firstArg instanceof G.MapEntry || firstArg instanceof G.MapLiteral) {
            List<G.MapEntry> entries = firstArg instanceof G.MapLiteral ?
                    ((G.MapLiteral) firstArg).getElements() : m.getArguments().stream()
                    .filter(G.MapEntry.class::isInstance)
                    .map(G.MapEntry.class::cast)
                    .collect(toList());

            for (G.MapEntry entry : entries) {
                if (entry.getKey() instanceof J.Literal &&
                        "name".equals(((J.Literal) entry.getKey()).getValue()) &&
                        entry.getValue() instanceof J.Literal) {
                    String currentArtifact = (String) ((J.Literal) entry.getValue()).getValue();
                    if (!newArtifactId.equals(currentArtifact)) {
                        G.MapEntry updatedEntry = entry.withValue(
                                ChangeStringLiteral.withStringValue((J.Literal) entry.getValue(), newArtifactId));

                        if (firstArg instanceof G.MapLiteral) {
                            G.MapLiteral mapLiteral = (G.MapLiteral) firstArg;
                            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                                    mapLiteral.withElements(ListUtils.map(mapLiteral.getElements(),
                                            e -> e == entry ? updatedEntry : e))));
                        } else {
                            updated = m.withArguments(ListUtils.map(m.getArguments(),
                                    arg -> arg == entry ? updatedEntry : arg));
                        }
                    }
                    break;
                }
            }
        } else if (firstArg instanceof J.Assignment) {
            List<Expression> updatedArgs = m.getArguments();
            for (Expression updatedArg : updatedArgs) {
                if (updatedArg instanceof J.Assignment) {
                    J.Assignment assignment = (J.Assignment) updatedArg;
                    if (assignment.getVariable() instanceof J.Identifier &&
                            "name".equals(((J.Identifier) assignment.getVariable()).getSimpleName()) &&
                            assignment.getAssignment() instanceof J.Literal) {
                        String currentArtifact = (String) ((J.Literal) assignment.getAssignment()).getValue();
                        if (!newArtifactId.equals(currentArtifact)) {
                            J.Assignment updatedAssignment = assignment.withAssignment(
                                    ChangeStringLiteral.withStringValue((J.Literal) assignment.getAssignment(), newArtifactId));
                            updated = m.withArguments(ListUtils.map(m.getArguments(),
                                    arg -> arg == assignment ? updatedAssignment : arg));
                        }
                        break;
                    }
                }
            }
        } else if (firstArg instanceof K.StringTemplate) {
            K.StringTemplate template = (K.StringTemplate) firstArg;
            List<J> strings = template.getStrings();
            if (strings.size() >= 2 && strings.get(0) instanceof J.Literal) {
                J.Literal literal = (J.Literal) strings.get(0);
                String originalValue = (String) literal.getValue();
                Dependency dep = DependencyNotation.parse(originalValue);
                if (dep != null && !newArtifactId.equals(dep.getArtifactId())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withArtifactId(newArtifactId));
                    String replacement = DependencyNotation.toStringNotation(updatedDep);
                    if (originalValue.endsWith(":")) {
                        replacement = replacement + ":";
                    }
                    J.Literal newLiteral = literal.withValue(replacement)
                            .withValueSource(replacement);
                    K.StringTemplate updatedTemplate = template.withStrings(ListUtils.mapFirst(strings, s -> newLiteral));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updatedTemplate));
                }
            }
        } else if (concatenationStart(firstArg) != null) {
            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                    mapCoordinates(arg, dep -> dep.withGav(dep.getGav().withArtifactId(newArtifactId)))));
        }

        return updated == m ? this :
                new GradleDependency(new Cursor(cursor.getParent(), updated), resolvedDependency);
    }

    /**
     * Updates the declared version of a dependency.
     * This method handles various dependency notation formats including string literals,
     * GStrings, map entries, map literals, assignments, and Kotlin string templates.
     * If this dependency uses platform() or enforcedPlatform(), this method automatically
     * operates on the inner dependency declaration.
     *
     * @param newVersion The new version to set (can be null to remove version)
     * @return A new GradleDependency with the updated version, or the original if no change was made
     */
    public GradleDependency withDeclaredVersion(@Nullable String newVersion) {
        if (newVersion == null || newVersion.isEmpty()) {
            return removeVersion();
        }

        J.MethodInvocation m = getTree();

        // Handle platform dependencies
        if (isPlatform() && m.getArguments().get(0) instanceof J.MethodInvocation) {
            GradleDependency platformDep = getPlatformDependency();
            if (platformDep != null) {
                GradleDependency updated = platformDep.withDeclaredVersion(newVersion);
                if (updated != platformDep) {
                    return new GradleDependency(new Cursor(cursor.getParent(),
                            m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> updated.getTree()))),
                            resolvedDependency);
                }
            }
            return this;
        }

        J.MethodInvocation updated = m;
        Expression firstArg = m.getArguments().get(0);

        //noinspection StatementWithEmptyBody
        if (isConstraint() && notationVersion() == null && !versionBlockVersions().isEmpty()) {
            // The version is only written in the version block, which is updated below
        } else if (firstArg instanceof J.Literal) {
            String gav = (String) ((J.Literal) firstArg).getValue();
            if (gav != null) {
                Dependency dep = DependencyNotation.parse(gav);
                if (dep != null && !newVersion.equals(dep.getVersion())) {
                    Dependency updatedDep = dep.withGav(dep.getGav().withVersion(newVersion));
                    updated = m.withArguments(ListUtils.mapFirst(m.getArguments(),
                            arg -> ChangeStringLiteral.withStringValue((J.Literal) arg, DependencyNotation.toStringNotation(updatedDep))));
                } else if (dep == null && isMultiComponentDefinition(m.getArguments())) {
                    if (m.getArguments().size() >= 3) {
                        Expression versionArg = m.getArguments().get(2);
                        J.Literal replacement = versionReplacement(versionArg, newVersion, m.getArguments());
                        if (replacement != null) {
                            updated = m.withArguments(ListUtils.map(m.getArguments(), (i, arg) ->
                                    i == 2 ? replacement : arg));
                        }
                    }
                }
            }
        } else if (firstArg instanceof G.GString) {
            // For GString, we convert to a simple string literal unless an expression follows the version
            G.GString gstring = (G.GString) firstArg;
            List<J> strings = withVersion(gstring.getStrings(), newVersion);
            if (strings != null) {
                Expression replacement = strings.size() > 1 ? gstring.withStrings(strings) :
                        ChangeStringLiteral.withoutInterpolation(gstring, (J.Literal) strings.get(0));
                updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> replacement));
            }
        } else if (firstArg instanceof G.MapEntry || firstArg instanceof G.MapLiteral) {
            List<G.MapEntry> entries = firstArg instanceof G.MapLiteral ?
                    new ArrayList<>(((G.MapLiteral) firstArg).getElements()) :
                    m.getArguments().stream()
                            .filter(G.MapEntry.class::isInstance)
                            .map(G.MapEntry.class::cast)
                            .collect(toList());

            boolean versionFound = false;
            for (G.MapEntry entry : entries) {
                if (entry.getKey() instanceof J.Literal &&
                        "version".equals(((J.Literal) entry.getKey()).getValue())) {
                    J.Literal replacement = versionReplacement(entry.getValue(), newVersion, entries);
                    if (replacement != null) {
                        G.MapEntry updatedEntry = entry.withValue(replacement);
                        if (firstArg instanceof G.MapLiteral) {
                            G.MapLiteral mapLiteral = (G.MapLiteral) firstArg;
                            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                                    mapLiteral.withElements(ListUtils.map(mapLiteral.getElements(),
                                            e -> e == entry ? updatedEntry : e))));
                        } else {
                            updated = m.withArguments(ListUtils.map(m.getArguments(),
                                    arg -> arg == entry ? updatedEntry : arg));
                        }
                    }
                    versionFound = true;
                    break;
                }
            }

            if (!versionFound) {
                // Add a new version entry
                if (!entries.isEmpty()) {
                    G.MapEntry templateEntry = entries.get(entries.size() - 1);
                    G.MapEntry versionEntry = createVersionMapEntry(newVersion, templateEntry);

                    if (firstArg instanceof G.MapLiteral) {
                        G.MapLiteral mapLiteral = (G.MapLiteral) firstArg;
                        updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg ->
                                mapLiteral.withElements(ListUtils.concat(mapLiteral.getElements(), versionEntry))));
                    } else {
                        // Map entries as separate arguments
                        updated = m.withArguments(insertBeforeTrailingClosure(m.getArguments(), versionEntry));
                    }
                }
            }
        } else if (firstArg instanceof J.Assignment) {
            List<Expression> updatedArgs = m.getArguments();
            boolean versionFound = false;
            for (Expression updatedArg : updatedArgs) {
                if (updatedArg instanceof J.Assignment) {
                    J.Assignment assignment = (J.Assignment) updatedArg;
                    if (assignment.getVariable() instanceof J.Identifier &&
                            "version".equals(((J.Identifier) assignment.getVariable()).getSimpleName())) {
                        J.Literal replacement = versionReplacement(assignment.getAssignment(), newVersion, updatedArgs);
                        if (replacement != null) {
                            J.Assignment updatedAssignment = assignment.withAssignment(replacement);
                            updated = m.withArguments(ListUtils.map(m.getArguments(),
                                    arg -> arg == assignment ? updatedAssignment : arg));
                        }
                        versionFound = true;
                        break;
                    }
                }
            }
            if (!versionFound) {
                // Add a new version assignment
                J.Assignment versionAssignment = createVersionAssignment(newVersion);
                updated = m.withArguments(insertBeforeTrailingClosure(m.getArguments(), versionAssignment));
            }
        } else if (firstArg instanceof K.StringTemplate) {
            // For StringTemplate, we convert to a simple string literal unless an expression follows the version
            K.StringTemplate template = (K.StringTemplate) firstArg;
            List<J> strings = withVersion(template.getStrings(), newVersion);
            if (strings != null && strings.size() > 1) {
                updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> template.withStrings(strings)));
            } else if (strings != null) {
                J.Literal literal = (J.Literal) strings.get(0);
                J.Literal newLiteral = literal
                        .withValueSource(template.getDelimiter() + literal.getValueSource() + template.getDelimiter())
                        .withPrefix(template.getPrefix());
                updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> newLiteral));
            }
        } else if (concatenationStart(firstArg) != null) {
            updated = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> withConcatenatedVersion(arg, newVersion)));
        }

        // Sync rich version constraints inside any trailing `version { ... }` closure
        // so that calls like `strictly(...)`, `require(...)`, `prefer(...)` reference the new version.
        J.MethodInvocation withSyncedConstraints = (J.MethodInvocation) new JavaVisitor<Integer>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, Integer i) {
                J.MethodInvocation mi = (J.MethodInvocation) super.visitMethodInvocation(method, i);
                if (isVersionBlockCall(mi, getCursor())) {
                    return mi.withArguments(ListUtils.map(mi.getArguments(), arg ->
                            arg instanceof J.Literal ?
                                    ChangeStringLiteral.withStringValue((J.Literal) arg, newVersion) :
                                    arg));
                }
                return mi;
            }
        }.visitNonNull(updated, 0);

        if (withSyncedConstraints != updated) {
            updated = withSyncedConstraints;
        }

        return updated == m ? this : new GradleDependency(new Cursor(cursor.getParent(), updated), resolvedDependency);
    }

    /**
     * @return the parts of an interpolated {@code "group:artifact:version:classifier@extension"} with the new version,
     * or null when the group and artifact aren't written out.
     */
    private static @Nullable List<J> withVersion(List<J> parts, String newVersion) {
        if (parts.isEmpty() || !(parts.get(0) instanceof J.Literal) ||
                !(((J.Literal) parts.get(0)).getValue() instanceof String)) {
            return null;
        }
        J.Literal first = (J.Literal) parts.get(0);
        String coordinates = (String) first.getValue();
        int versionStart = versionStart(coordinates);
        if (versionStart < 0) {
            return null;
        }

        String afterVersion = "";
        String afterVersionSource = "";
        List<J> remaining = emptyList();
        for (int i = 0; i < parts.size(); i++) {
            Object value = parts.get(i) instanceof J.Literal ? ((J.Literal) parts.get(i)).getValue() : null;
            if (value instanceof String) {
                String text = i == 0 ? coordinates.substring(versionStart) : (String) value;
                int versionEnd = versionEnd(text);
                if (versionEnd >= 0) {
                    afterVersion = text.substring(versionEnd);
                    String source = ((J.Literal) parts.get(i)).getValueSource();
                    // The source keeps escapes, such as the one in "\$"
                    afterVersionSource = source == null ? afterVersion :
                            source.substring((i == 0 ? versionStart : 0) + versionEnd);
                    remaining = parts.subList(i + 1, parts.size());
                    break;
                }
            }
        }
        String upToVersion = coordinates.substring(0, versionStart) + newVersion;
        return ListUtils.concat(first.withValue(upToVersion + afterVersion)
                .withValueSource(upToVersion + afterVersionSource), remaining);
    }

    /**
     * @return the string literal that a concatenation like {@code "group:artifact:" + version} starts with,
     * or null for any other expression.
     */
    static @Nullable String concatenationStart(Expression expression) {
        if (!(expression instanceof J.Binary)) {
            return null;
        }
        Expression start = operands(expression).get(0);
        Object value = start instanceof J.Literal ? ((J.Literal) start).getValue() : null;
        return value instanceof String ? (String) value : null;
    }

    /**
     * @return the string literals that an interpolated or concatenated notation starts with, as one text.
     */
    private static String leadingText(List<? extends J> parts) {
        StringBuilder text = new StringBuilder();
        for (J part : parts) {
            if (!isText(part)) {
                break;
            }
            text.append(((J.Literal) part).getValue());
        }
        return text.toString();
    }

    private static boolean isText(J part) {
        return part instanceof J.Literal && ((J.Literal) part).getValue() instanceof String;
    }

    private static List<Expression> operands(Expression expression) {
        if (!(expression instanceof J.Binary) || ((J.Binary) expression).getOperator() != J.Binary.Type.Addition) {
            return singletonList(expression);
        }
        List<Expression> operands = new ArrayList<>(operands(((J.Binary) expression).getLeft()));
        operands.add(((J.Binary) expression).getRight());
        return operands;
    }

    private static Expression mapCoordinates(Expression concatenation, UnaryOperator<Dependency> change) {
        String coordinates = requireNonNull(concatenationStart(concatenation));
        Dependency dep = DependencyNotation.parse(coordinates);
        // Without a colon after it, the artifact can continue in the next operand, like "group:artifact_" + scalaVersion
        if (dep == null || versionStart(coordinates) < 0) {
            return concatenation;
        }
        List<Expression> operands = operands(concatenation);
        String updated = DependencyNotation.toStringNotation(change.apply(dep)) + (coordinates.endsWith(":") ? ":" : "");
        return withStart(concatenation, operands.size() - 1,
                ChangeStringLiteral.withStringValue((J.Literal) operands.get(0), updated));
    }

    private static Expression withConcatenatedVersion(Expression concatenation, String newVersion) {
        List<Expression> operands = operands(concatenation);
        List<J> updated = withVersion(new ArrayList<>(operands), newVersion);
        String start = updated == null ? null : (String) ((J.Literal) updated.get(0)).getValue();
        // Text that was in single quotes could start to interpolate in the double quotes it is moved into
        if (start == null || start.contains("$") ||
                operands.subList(1, operands.size() - updated.size() + 1).stream().anyMatch(GradleDependency::nestsVersionEnd)) {
            return concatenation;
        }
        return withStart(concatenation, updated.size() - 1,
                ChangeStringLiteral.withStringValue((J.Literal) operands.get(0), start));
    }

    /**
     * @return true when an operand like {@code "$version:$classifier"} holds more than (part of) the version.
     */
    private static boolean nestsVersionEnd(Expression operand) {
        return (operand instanceof G.GString || operand instanceof K.StringTemplate || operand instanceof J.Parentheses) &&
                new JavaVisitor<AtomicBoolean>() {
                    @Override
                    public J visitLiteral(J.Literal literal, AtomicBoolean found) {
                        if (literal.getValue() instanceof String && versionEnd((String) literal.getValue()) >= 0) {
                            found.set(true);
                        }
                        return literal;
                    }
                }.reduce(operand, new AtomicBoolean()).get();
    }

    /**
     * Replaces all but the last {@code remaining} operands of a concatenation.
     */
    private static Expression withStart(Expression concatenation, int remaining, J.Literal start) {
        if (remaining == 0) {
            return start.withPrefix(concatenation.getPrefix()).withMarkers(concatenation.getMarkers());
        }
        J.Binary binary = (J.Binary) concatenation;
        return binary.withLeft(withStart(binary.getLeft(), remaining - 1, start));
    }

    private static int versionStart(String notation) {
        int artifactEnd = notation.indexOf(':', notation.indexOf(':') + 1);
        return artifactEnd < 0 ? -1 : artifactEnd + 1;
    }

    private static int versionEnd(String fromVersion) {
        return StringUtils.indexOf(fromVersion, c -> c == ':' || c == '@');
    }

    /**
     * @return true when an expression after this start of a string notation belongs to the classifier or extension.
     */
    private static boolean endsAfterVersion(String notationStart) {
        int versionStart = versionStart(notationStart);
        return versionStart >= 0 && versionEnd(notationStart.substring(versionStart)) >= 0;
    }

    private static J.@Nullable Literal versionReplacement(Expression declaredVersion, String newVersion,
                                                          List<? extends Expression> quoteFrom) {
        if (declaredVersion instanceof J.Literal) {
            J.Literal literal = (J.Literal) declaredVersion;
            J.Literal updated = ChangeStringLiteral.withStringValue(literal, newVersion);
            return updated == literal ? null : updated;
        }
        String quote = quoteOf(quoteFrom);
        String quotedVersion = quote + newVersion + quote;
        return new J.Literal(randomId(), declaredVersion.getPrefix(), declaredVersion.getMarkers(),
                newVersion, quotedVersion, null, JavaType.Primitive.String);
    }

    private static List<Expression> insertBeforeTrailingClosure(List<Expression> arguments, Expression argument) {
        int last = arguments.size() - 1;
        return ListUtils.insert(arguments, argument, arguments.get(last) instanceof J.Lambda ? last : last + 1);
    }

    private static String quoteOf(List<? extends Expression> arguments) {
        for (Expression argument : arguments) {
            Expression value = argument instanceof G.MapEntry ? ((G.MapEntry) argument).getValue() :
                    argument instanceof J.Assignment ? ((J.Assignment) argument).getAssignment() : argument;
            if (value instanceof J.Literal && ((J.Literal) value).getValue() instanceof String) {
                String source = ((J.Literal) value).getValueSource();
                return source != null && source.startsWith("'") ? "'" : "\"";
            }
        }
        return "\"";
    }

    /**
     * Creates a new G.MapEntry for version based on a template entry's style.
     */
    private static G.MapEntry createVersionMapEntry(String version, G.MapEntry template) {
        // Determine the key style from template
        Expression keyExpr;
        if (template.getKey() instanceof J.Literal) {
            J.Literal templateKey = (J.Literal) template.getKey();
            String templateKeySource = templateKey.getValueSource();
            String keySource;
            if (templateKeySource != null && (templateKeySource.startsWith("'") || templateKeySource.startsWith("\""))) {
                // Template uses quoted keys - use same quote style
                char quote = templateKeySource.charAt(0);
                keySource = quote + "version" + quote;
            } else {
                // Template uses unquoted keys
                keySource = "version";
            }
            keyExpr = new J.Literal(randomId(), Space.EMPTY.withWhitespace(template.getKey().getPrefix().getLastWhitespace()), Markers.EMPTY, "version", keySource, null, JavaType.Primitive.String);
        } else {
            keyExpr = new J.Literal(randomId(), Space.EMPTY.withWhitespace(template.getKey().getPrefix().getLastWhitespace()), Markers.EMPTY, "version", "version", null, JavaType.Primitive.String);
        }

        // Determine value quote style from template
        String valueSource = "'" + version + "'";
        if (template.getValue() instanceof J.Literal) {
            J.Literal templateValue = (J.Literal) template.getValue();
            String templateValueSource = templateValue.getValueSource();
            if (templateValueSource != null && templateValueSource.startsWith("\"")) {
                valueSource = "\"" + version + "\"";
            }
        }
        J.Literal valueExpr = new J.Literal(randomId(), Space.EMPTY.withWhitespace(template.getValue().getPrefix().getLastWhitespace()), Markers.EMPTY, version, valueSource, null, JavaType.Primitive.String);

        return new G.MapEntry(randomId(), template.getPrefix().withWhitespace(" "), template.getMarkers(), template.getPadding().getKey().withElement(keyExpr), valueExpr, null);
    }

    /**
     * Creates a new J.Assignment for version (Kotlin DSL style).
     */
    private static J.Assignment createVersionAssignment(String version) {
        J.Identifier variable = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "version", null, null);
        J.Literal valueExpr = new J.Literal(randomId(), Space.SINGLE_SPACE, Markers.EMPTY, version, "\"" + version + "\"", null, JavaType.Primitive.String);

        return new J.Assignment(randomId(), Space.format(" "), Markers.EMPTY, variable, new JLeftPadded<>(Space.SINGLE_SPACE, valueExpr, Markers.EMPTY), null);
    }

    public static class Matcher extends GradleTraitMatcher<GradleDependency> {

        @Nullable
        protected String configuration;

        @Nullable
        protected DependencyMatcher matcher;

        protected boolean constraints;

        public Matcher() {}

        /**
         * Whether to also match what a {@code constraints} block declares. Off by default.
         */
        public Matcher constraints(boolean constraints) {
            this.constraints = constraints;
            return this;
        }

        /**
         * Only match dependencies declared in this configuration. In a JVM test suite's {@code dependencies} block,
         * {@code implementation} declares in the suite's own configuration, such as {@code integrationTestImplementation}.
         */
        public Matcher configuration(@Nullable String configuration) {
            this.configuration = configuration;
            return this;
        }

        public Matcher groupId(@Nullable String groupPattern) {
            if (matcher == null) {
                matcher = new DependencyMatcher(groupPattern, null, null);
            } else {
                matcher = matcher.withGroupPattern(groupPattern);
            }
            return this;
        }

        public Matcher artifactId(@Nullable String artifactPattern) {
            if (matcher == null) {
                matcher = new DependencyMatcher(null, artifactPattern, null);
            } else {
                matcher = matcher.withArtifactPattern(artifactPattern);
            }
            return this;
        }

        public Matcher matcher(@Nullable DependencyMatcher matcher) {
            this.matcher = matcher;
            return this;
        }

        @Override
        public <P> TreeVisitor<? extends Tree, P> asVisitor(VisitFunction2<GradleDependency, P> visitor) {
            return new JavaVisitor<P>() {
                @Override
                public J visitMethodInvocation(J.MethodInvocation method, P p) {
                    GradleDependency dependency = test(getCursor());
                    return dependency != null ?
                            (J) visitor.visit(dependency, p) :
                            super.visitMethodInvocation(method, p);
                }
            };
        }

        @Override
        protected @Nullable GradleDependency test(Cursor cursor) {
            if (!isDeclaration(cursor, constraints)) {
                return null;
            }
            J.MethodInvocation methodInvocation = cursor.getValue();
            GradleProject gradleProject = getGradleProject(cursor);
            GradleDependencyConfiguration gdc = getConfiguration(gradleProject, methodInvocation);

            if (!StringUtils.isBlank(configuration) && !configuration.equals(DependencyDeclarations.configuration(cursor, methodInvocation.getSimpleName()))) {
                return null;
            }

            Dependency dependency = null;
            Expression argument = methodInvocation.getArguments().get(0);
            if (argument instanceof J.Literal || argument instanceof G.GString || argument instanceof G.MapEntry || argument instanceof G.MapLiteral || argument instanceof J.Assignment || argument instanceof K.StringTemplate || argument instanceof J.Binary) {
                dependency = parseDependency(methodInvocation.getArguments());
            } else if (argument instanceof J.MethodInvocation) {
                J.MethodInvocation helper = (J.MethodInvocation) argument;
                if ("platform".equals(helper.getSimpleName()) ||
                        "enforcedPlatform".equals(helper.getSimpleName())) {
                    dependency = parseDependency(helper.getArguments());
                } else if ("kotlin".equals(helper.getSimpleName())) {
                    dependency = parseKotlinHelperDependency(helper);
                } else if ("project".equals(helper.getSimpleName())) {
                    // project dependencies are not yet supported
                    return null;
                }
            }

            if (dependency == null) {
                return null;
            }

            if (gdc != null) {
                if (gdc.isCanBeResolved()) {
                    for (ResolvedDependency resolvedDependency : gdc.getDirectResolved()) {
                        if (matcher == null || matcher.matches(resolvedDependency.getGroupId(), resolvedDependency.getArtifactId())) {
                            Dependency req = resolvedDependency.getRequested();
                            if ((req.getGroupId() == null || req.getGroupId().equals(dependency.getGroupId())) &&
                                    req.getArtifactId().equals(dependency.getArtifactId())) {
                                return new GradleDependency(cursor, withRequested(resolvedDependency, dependency));
                            }
                        }
                    }
                } else {
                    for (GradleDependencyConfiguration transitiveConfiguration : gradleProject.configurationsExtendingFrom(gdc, true)) {
                        if (transitiveConfiguration.isCanBeResolved()) {
                            for (ResolvedDependency resolvedDependency : transitiveConfiguration.getDirectResolved()) {
                                if (matcher == null || matcher.matches(resolvedDependency.getGroupId(), resolvedDependency.getArtifactId())) {
                                    Dependency req = resolvedDependency.getRequested();
                                    if ((req.getGroupId() == null || req.getGroupId().equals(dependency.getGroupId())) &&
                                            req.getArtifactId().equals(dependency.getArtifactId())) {
                                        return new GradleDependency(cursor, withRequested(resolvedDependency, dependency));
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (matcher == null || matcher.matches(dependency.getGroupId(), dependency.getArtifactId())) {
                // Couldn't find the actual resolved dependency, return a synthetic one instead
                ResolvedDependency resolvedDependency = ResolvedDependency.builder()
                        .depth(-1)
                        .gav(new ResolvedGroupArtifactVersion(null, dependency.getGroupId() == null ? "" : dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion() != null ? dependency.getVersion() : "", null))
                        .classifier(dependency.getClassifier())
                        .type(dependency.getType())
                        .requested(Dependency.builder()
                                .scope(methodInvocation.getSimpleName())
                                .type(dependency.getType())
                                .gav(dependency.getGav())
                                .classifier(dependency.getClassifier())
                                .build())
                        .build();
                return new GradleDependency(cursor, withRequested(resolvedDependency, dependency));
            }

            return null;
        }

        /**
         * Our Gradle model doesn't truly know the requested versions as it isn't able to get that from the Gradle API.
         * So if this Trait has figured out which declaration made the request resulting in a particular resolved dependency
         * use that more-accurate information instead.
         */
        private static ResolvedDependency withRequested(ResolvedDependency resolved, Dependency requested) {
            return resolved.withRequested(resolved.getRequested().withGav(requested.getGav()));
        }

        private @Nullable Dependency parseKotlinHelperDependency(J.MethodInvocation helper) {
            List<Expression> arguments = helper.getArguments();
            if (arguments.isEmpty() || !(arguments.get(0) instanceof J.Literal) ||
                    !(((J.Literal) arguments.get(0)).getValue() instanceof String)) {
                return null;
            }
            String module = (String) ((J.Literal) arguments.get(0)).getValue();

            String version = null;
            if (arguments.size() > 1 && arguments.get(1) instanceof J.Literal &&
                    ((J.Literal) arguments.get(1)).getValue() instanceof String) {
                version = (String) ((J.Literal) arguments.get(1)).getValue();
            }
            return Dependency.builder()
                    .gav(new GroupArtifactVersion("org.jetbrains.kotlin", "kotlin-" + module, version))
                    .build();
        }

        private @Nullable Dependency parseDependency(List<Expression> arguments) {
            Expression argument = arguments.get(0);
            if (argument instanceof J.Literal) {
                Dependency dep = DependencyNotation.parse((String) ((J.Literal) argument).getValue());
                if (dep != null) {
                    return dep;
                }
                // Multi-component form: ("group", "artifact") or ("group", "artifact", "version")
                if (isMultiComponentDefinition(arguments)) {
                    return parseMultiComponentLiterals(arguments);
                }
                return null;
            }
            if (argument instanceof G.GString) {
                G.GString gstring = (G.GString) argument;
                List<J> strings = gstring.getStrings();
                if (strings.size() >= 2 && strings.get(0) instanceof J.Literal && ((J.Literal) strings.get(0)).getValue() != null) {
                    return DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                }
            } else if (argument instanceof G.MapLiteral) {
                List<Expression> mapEntryExpressions = ((G.MapLiteral) argument).getElements()
                        .stream()
                        .map(e -> (Expression) e)
                        .collect(toList());
                return getMapEntriesDependency(mapEntryExpressions);
            } else if (argument instanceof G.MapEntry) {
                return getMapEntriesDependency(arguments);
            } else if (argument instanceof J.Assignment) {
                String group = null;
                String artifact = null;
                String version = null;

                for (Expression e : arguments) {
                    if (!(e instanceof J.Assignment)) {
                        continue;
                    }
                    J.Assignment arg = (J.Assignment) e;
                    if (!(arg.getVariable() instanceof J.Identifier) || !(arg.getAssignment() instanceof J.Literal)) {
                        continue;
                    }
                    J.Identifier identifier = (J.Identifier) arg.getVariable();
                    J.Literal value = (J.Literal) arg.getAssignment();
                    if (!(value.getValue() instanceof String)) {
                        continue;
                    }
                    String name = identifier.getSimpleName();
                    if ("group".equals(name)) {
                        group = (String) value.getValue();
                    } else if ("name".equals(name)) {
                        artifact = (String) value.getValue();
                    } else if ("version".equals(name)) {
                        version = (String) value.getValue();
                    }
                }

                if (group == null || artifact == null) {
                    return null;
                }

                return Dependency.builder()
                        .gav(new GroupArtifactVersion(group, artifact, version))
                        .build();
            } else if (argument instanceof K.StringTemplate) {
                K.StringTemplate template = (K.StringTemplate) argument;
                List<J> strings = template.getStrings();
                if (!strings.isEmpty() && strings.get(0) instanceof J.Literal && ((J.Literal) strings.get(0)).getValue() != null) {
                    return DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                }
            } else if (argument instanceof J.Binary) {
                String start = concatenationStart(argument);
                // The artifact's name could continue in the next operand
                return start != null && versionStart(start) < 0 && ((J.Binary) argument).getLeft() instanceof J.Binary ?
                        null : DependencyNotation.parse(start);
            }

            return null;
        }

        private static @Nullable Dependency getMapEntriesDependency(List<Expression> arguments) {
            String group = null;
            String artifact = null;
            String version = null;

            for (Expression e : arguments) {
                if (!(e instanceof G.MapEntry)) {
                    continue;
                }
                G.MapEntry arg = (G.MapEntry) e;
                if (!(arg.getKey() instanceof J.Literal) || !(arg.getValue() instanceof J.Literal)) {
                    continue;
                }
                J.Literal key = (J.Literal) arg.getKey();
                J.Literal value = (J.Literal) arg.getValue();
                if (!(key.getValue() instanceof String) || !(value.getValue() instanceof String)) {
                    continue;
                }
                String keyValue = (String) key.getValue();
                if ("group".equals(keyValue)) {
                    group = (String) value.getValue();
                } else if ("name".equals(keyValue)) {
                    artifact = (String) value.getValue();
                } else if ("version".equals(keyValue)) {
                    version = (String) value.getValue();
                }
            }

            if (group == null || artifact == null) {
                return null;
            }

            return Dependency.builder()
                    .gav(new GroupArtifactVersion(group, artifact, version))
                    .build();
        }
    }

    private static @Nullable Expression mapNotationVersion(List<Expression> depArgs) {
        List<? extends Expression> entries = depArgs.get(0) instanceof G.MapLiteral ?
                ((G.MapLiteral) depArgs.get(0)).getElements() : depArgs;
        for (Expression entry : entries) {
            if (entry instanceof G.MapEntry && isVersionKey(((G.MapEntry) entry).getKey())) {
                return ((G.MapEntry) entry).getValue();
            }
            if (entry instanceof J.Assignment && isVersionKey(((J.Assignment) entry).getVariable())) {
                return ((J.Assignment) entry).getAssignment();
            }
        }
        return null;
    }

    private static boolean isVersionKey(Expression key) {
        return key instanceof J.Literal && "version".equals(((J.Literal) key).getValue()) ||
               key instanceof J.Identifier && "version".equals(((J.Identifier) key).getSimpleName());
    }

    /**
     * Checks if the arguments represent a multi-component literal dependency declaration
     * like {@code implementation("group", "artifact", "version")} or
     * {@code implementation("group", "artifact", myVersionVariable)}.
     * The first two arguments (group, artifact) must be string literals.
     * The optional third argument (version) can be a string literal or a variable reference (identifier).
     * The first argument must not contain a colon (to distinguish from colon-separated notation).
     */
    private static boolean isMultiComponentDefinition(List<Expression> arguments) {
        if (arguments.size() < 2 || arguments.size() > 4) {
            return false;
        }
        for (int i = 0; i < arguments.size(); i++) {
            Expression arg = arguments.get(i);
            // Version (3rd) and classifier (4th) args can also be variable references
            if (i >= 2 && arg instanceof J.Identifier) {
                continue;
            }
            if (!(arg instanceof J.Literal) || !(((J.Literal) arg).getValue() instanceof String)) {
                return false;
            }
        }
        String first = (String) ((J.Literal) arguments.get(0)).getValue();
        return first != null && !first.contains(":");
    }

    /**
     * Parses a multi-component dependency declaration into a Dependency.
     * Expects 2-4 arguments: group (literal), artifact (literal), [version], [classifier].
     * Version and classifier can be string literals or variable references (identifiers).
     * When a variable reference is used, that component is set to null in the returned Dependency.
     */
    private static @Nullable Dependency parseMultiComponentLiterals(List<Expression> arguments) {
        String group = (String) ((J.Literal) arguments.get(0)).getValue();
        String artifact = (String) ((J.Literal) arguments.get(1)).getValue();
        String version = arguments.size() >= 3 && arguments.get(2) instanceof J.Literal ?
                (String) ((J.Literal) arguments.get(2)).getValue() : null;
        String classifier = arguments.size() >= 4 && arguments.get(3) instanceof J.Literal ?
                (String) ((J.Literal) arguments.get(3)).getValue() : null;
        if (group == null || group.isEmpty() || artifact == null || artifact.isEmpty()) {
            return null;
        }
        return Dependency.builder()
                .gav(new GroupArtifactVersion(group, artifact, version))
                .classifier(classifier)
                .build();
    }
}
