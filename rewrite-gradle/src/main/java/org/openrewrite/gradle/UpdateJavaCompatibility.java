/*
 * Copyright 2022 the original author or authors.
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
import org.openrewrite.*;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.groovy.GroovyTemplate;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.KotlinParser;
import org.openrewrite.kotlin.KotlinTemplate;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static java.lang.Boolean.TRUE;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.Tree.randomId;

@Value
@EqualsAndHashCode(callSuper = false)
public class UpdateJavaCompatibility extends Recipe {
    private static final MethodMatcher SOURCE_COMPATIBILITY_DSL = new MethodMatcher("RewriteGradleProject setSourceCompatibility(..)", true);
    private static final MethodMatcher TARGET_COMPATIBILITY_DSL = new MethodMatcher("RewriteGradleProject setTargetCompatibility(..)", true);
    private static final MethodMatcher SOURCE_COMPATIBILITY_METHOD = new MethodMatcher("org.gradle.api.Project sourceCompatibility(..)", true);
    private static final MethodMatcher TARGET_COMPATIBILITY_METHOD = new MethodMatcher("org.gradle.api.Project targetCompatibility(..)", true);
    private static final MethodMatcher ANDROID_SOURCE_COMPATIBILITY = new MethodMatcher("com.android.build.api.dsl.CompileOptions sourceCompatibility(..)");
    private static final MethodMatcher ANDROID_TARGET_COMPATIBILITY = new MethodMatcher("com.android.build.api.dsl.CompileOptions targetCompatibility(..)");

    @Option(displayName = "Java version",
            description = "The Java version to upgrade to.",
            example = "11")
    Integer version;

    @Option(displayName = "Compatibility type",
            description = "The compatibility type to change",
            valid = {"source", "target"},
            required = false)
    @Nullable
    CompatibilityType compatibilityType;

    @Option(displayName = "Declaration style",
            description = "The desired style to write the new version as when being written to the `sourceCompatibility` " +
                    "or `targetCompatibility` variables. Default, match current source style. " +
                    "(ex. Enum: `JavaVersion.VERSION_11`, Number: 11, or String: \"11\")",
            valid = {"Enum", "Number", "String"},
            required = false)
    @Nullable
    DeclarationStyle declarationStyle;

    @Option(displayName = "Allow downgrade",
            description = "Allow downgrading the Java version.",
            required = false)
    @Nullable
    Boolean allowDowngrade;

    @Option(displayName = "Add compatibility type if missing",
            description = "Adds the specified compatibility type if one is not found.",
            required = false)
    @Nullable
    Boolean addIfMissing;

    String displayName = "Update Gradle project Java compatibility";

    String description = "Find and updates the Java compatibility for the Gradle project.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(Validated.test("version", "Version must be > 0.", version, v -> v != null && v > 0));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new IsBuildGradle<>(), new JavaIsoVisitor<ExecutionContext>() {
            boolean sourceCompatibilityFound;
            boolean targetCompatibilityFound;
            Set<String> compatibilityVariables = emptySet();
            Set<String> versionVariables = emptySet();

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof SourceFile)) {
                    return super.visit(tree, ctx);
                }
                sourceCompatibilityFound = false;
                targetCompatibilityFound = false;
                compatibilityVariables = findCompatibilityVariables(tree);
                versionVariables = findVersionVariables(tree);
                J visited = super.visit(tree, ctx);
                if (visited instanceof G.CompilationUnit) {
                    G.CompilationUnit c = (G.CompilationUnit) visited;
                    if (!sourceCompatibilityFound) {
                        c = addGroovyCompatibilityType(c, "source", getCursor());
                    }
                    if (!targetCompatibilityFound) {
                        c = addGroovyCompatibilityType(c, "target", getCursor());
                    }
                    return c;
                } else if (visited instanceof K.CompilationUnit) {
                    K.CompilationUnit c = (K.CompilationUnit) visited;
                    if (!sourceCompatibilityFound) {
                        c = addKotlinCompatibilityType(c, "source", getCursor(), ctx);
                    }
                    if (!targetCompatibilityFound) {
                        c = addKotlinCompatibilityType(c, "target", getCursor(), ctx);
                    }
                    return c;
                }
                return visited;
            }

            @Override
            public J.Assignment visitAssignment(J.Assignment assignment, ExecutionContext ctx) {
                J.Assignment a = super.visitAssignment(assignment, ctx);
                if (a.getVariable() instanceof J.Identifier) {
                    J.Identifier variable = (J.Identifier) a.getVariable();
                    if ("sourceCompatibility".equals(variable.getSimpleName())) {
                        sourceCompatibilityFound = true;
                    }
                    if ("targetCompatibility".equals(variable.getSimpleName())) {
                        targetCompatibilityFound = true;
                    }
                }
                return handleAssignment(a);
            }

            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                J.VariableDeclarations.NamedVariable v = super.visitVariable(variable, ctx);
                Expression initializer = v.getInitializer();
                if (initializer == null) {
                    return v;
                }
                if (versionVariables.contains(v.getSimpleName())) {
                    // `JavaLanguageVersion.of(javaVersion)` and the like only take the type the variable already has
                    return shouldUpdateVersion(getMajorVersion(initializer)) ?
                            v.withInitializer(changeJavaVersion(initializer, getCurrentStyle(initializer))) : v;
                }
                if (!compatibilityVariables.contains(v.getSimpleName())) {
                    return v;
                }

                DeclarationStyle currentStyle = getCurrentStyle(initializer);
                Integer currentMajor = getMajorVersion(initializer);
                if (shouldUpdateVersion(currentMajor) || shouldUpdateStyle(currentStyle)) {
                    DeclarationStyle actualStyle = declarationStyle == null ? currentStyle : declarationStyle;
                    return v.withInitializer(changeJavaVersion(initializer, actualStyle));
                }
                return v;
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                boolean matchedSourceCompatibility = SOURCE_COMPATIBILITY_DSL.matches(m) || ANDROID_SOURCE_COMPATIBILITY.matches(m);
                boolean matchedTargetCompatibility = TARGET_COMPATIBILITY_DSL.matches(m) || ANDROID_TARGET_COMPATIBILITY.matches(m);
                if (matchedSourceCompatibility || SOURCE_COMPATIBILITY_METHOD.matches(m)) {
                    sourceCompatibilityFound = true;
                }
                if (matchedTargetCompatibility || TARGET_COMPATIBILITY_METHOD.matches(m)) {
                    targetCompatibilityFound = true;
                }
                if (m.getArguments().size() == 1 && versionVariables.contains(variableName(m.getArguments().get(0))) &&
                        takesJavaVersion(m)) {
                    return m;
                }
                return handleMethodInvocation(m, matchedSourceCompatibility, matchedTargetCompatibility);
            }
        });
    }

    // Variables a compatibility assignment reads from; the version lives in their initializer, not the assignment.
    private Set<String> findCompatibilityVariables(Tree tree) {
        return new JavaIsoVisitor<Set<String>>() {
            @Override
            public J.Assignment visitAssignment(J.Assignment assignment, Set<String> names) {
                if (assignment.getAssignment() instanceof J.Identifier && isCompatibilityAssignment(assignment)) {
                    names.add(((J.Identifier) assignment.getAssignment()).getSimpleName());
                }
                return super.visitAssignment(assignment, names);
            }
        }.reduce(tree, new HashSet<>());
    }

    // Variables that hold a literal Java version and are passed to a call that selects one, as in `JavaLanguageVersion.of(javaVersion)`.
    private Set<String> findVersionVariables(Tree tree) {
        Set<String> passed = new HashSet<>();
        Set<String> declared = new HashSet<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                if (method.getArguments().size() == 1 && takesJavaVersion(method)) {
                    String name = variableName(method.getArguments().get(0));
                    if (name != null) {
                        passed.add(name);
                    }
                }
                return super.visitMethodInvocation(method, p);
            }

            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                Integer major = variable.getInitializer() == null ? null : getMajorVersion(variable.getInitializer());
                if (major != null && major > 0) {
                    declared.add(variable.getSimpleName());
                }
                return super.visitVariable(variable, p);
            }
        }.visit(tree, 0);
        passed.retainAll(declared);
        return passed;
    }

    private boolean takesJavaVersion(J.MethodInvocation m) {
        return "jvmToolchain".equals(m.getSimpleName()) ||
                isMethodInvocation(m, "JavaLanguageVersion", "of") ||
                isMethodInvocation(m, "JavaVersion", "toVersion") ||
                compatibilityType == null && "set".equals(m.getSimpleName()) &&
                        m.getSelect() instanceof J.FieldAccess && isCompilerRelease((J.FieldAccess) m.getSelect());
    }

    // The variable an argument reads, also when it is converted first, as in `javaVersion.toInt()` or `javaVersion.majorVersion`
    private static @Nullable String variableName(Expression argument) {
        if (argument instanceof J.MethodInvocation) {
            J.MethodInvocation conversion = (J.MethodInvocation) argument;
            if (!"toInt".equals(conversion.getSimpleName()) && !"toInteger".equals(conversion.getSimpleName())) {
                return null;
            }
            argument = conversion.getSelect();
        } else if (argument instanceof J.FieldAccess && "majorVersion".equals(((J.FieldAccess) argument).getSimpleName())) {
            argument = ((J.FieldAccess) argument).getTarget();
        }
        return argument instanceof J.Identifier ? ((J.Identifier) argument).getSimpleName() : null;
    }

    private G.CompilationUnit addGroovyCompatibilityType(G.CompilationUnit c, String targetCompatibilityType, Cursor scope) {
        if ((compatibilityType == null || targetCompatibilityType.equals(compatibilityType.toString())) && TRUE.equals(addIfMissing) &&
                !c.getStatements().isEmpty()) {
            Statement last = c.getStatements().get(c.getStatements().size() - 1);
            return GroovyTemplate.builder(targetCompatibilityType + "Compatibility = " + styleMissingCompatibilityVersion(declarationStyle))
                    .build()
                    .apply(new Cursor(scope, c), last.getCoordinates().after());
        }
        return c;
    }

    private K.CompilationUnit addKotlinCompatibilityType(K.CompilationUnit c, String targetCompatibilityType, Cursor scope, ExecutionContext ctx) {
        if ((compatibilityType == null || targetCompatibilityType.equals(compatibilityType.toString())) && TRUE.equals(addIfMissing)) {
            J withExistingJavaMethod = maybeAddToExistingJavaMethod(c, targetCompatibilityType, ctx);
            if (withExistingJavaMethod != c) {
                return (K.CompilationUnit) withExistingJavaMethod;
            }

            List<Statement> statements = c.getStatements().get(0) instanceof J.Block ?
                    ((J.Block) c.getStatements().get(0)).getStatements() : emptyList();
            if (statements.isEmpty()) {
                return c;
            }
            Statement last = statements.get(statements.size() - 1);
            K.CompilationUnit updated = KotlinTemplate.builder("java {\n    " + targetCompatibilityType + "Compatibility = " + styleMissingCompatibilityVersion(DeclarationStyle.Enum) + "\n}")
                    .build()
                    .apply(new Cursor(scope, c), last.getCoordinates().after());
            // Gradle scripts set their top-level blocks apart with a blank line, which a coordinate places but
            // does not style
            return updated.withStatements(ListUtils.mapFirst(updated.getStatements(), first -> first instanceof J.Block ?
                    ((J.Block) first).withStatements(ListUtils.mapLast(((J.Block) first).getStatements(),
                            s -> s.withPrefix(Space.format("\n\n")))) :
                    first));
        }
        return c;
    }

    private J maybeAddToExistingJavaMethod(K.CompilationUnit c, String compatibilityType, ExecutionContext ctx) {
        return new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                if ("java".equals(method.getSimpleName())) {
                    return new JavaIsoVisitor<ExecutionContext>() {
                        @Override
                        public J.Lambda visitLambda(J.Lambda lambda, ExecutionContext ctx) {
                            J.Block body = (J.Block) lambda.getBody();
                            List<Statement> statements = body.getStatements();
                            K.CompilationUnit sourceFile = (K.CompilationUnit) KotlinParser.builder()
                                    .isKotlinScript(true)
                                    .build().parse(ctx, "\n    " + compatibilityType + "Compatibility = " + styleMissingCompatibilityVersion(DeclarationStyle.Enum))
                                    .findFirst()
                                    .orElseThrow(() -> new IllegalStateException("Unable to parse compatibility type as a Gradle file"));
                            return lambda.withBody(body.withStatements(ListUtils.concatAll(statements, sourceFile.getStatements())));
                        }
                    }.visitMethodInvocation(method, ctx);
                }
                return super.visitMethodInvocation(method, ctx);
            }
        }.visitNonNull(c, ctx);
    }

    private boolean isCompatibilityAssignment(J.Assignment a) {
        if (a.getVariable() instanceof J.Identifier) {
            J.Identifier variable = (J.Identifier) a.getVariable();

            if (compatibilityType == null) {
                return "sourceCompatibility".equals(variable.getSimpleName()) || "targetCompatibility".equals(variable.getSimpleName());
            }
            return (compatibilityType.toString().toLowerCase() + "Compatibility").equals(variable.getSimpleName());
        } else if (a.getVariable() instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) a.getVariable();
            if (compatibilityType == null) {
                return "sourceCompatibility".equals(fieldAccess.getSimpleName()) || "targetCompatibility".equals(fieldAccess.getSimpleName()) ||
                        isCompilerRelease(fieldAccess);
            }
            return (compatibilityType.toString().toLowerCase() + "Compatibility").equals(fieldAccess.getSimpleName());
        }
        return false;
    }

    private static boolean isCompilerRelease(J.FieldAccess fieldAccess) {
        return "release".equals(fieldAccess.getSimpleName()) &&
                ((fieldAccess.getTarget() instanceof J.Identifier && "options".equals(((J.Identifier) fieldAccess.getTarget()).getSimpleName())) ||
                        (fieldAccess.getTarget() instanceof J.FieldAccess && "options".equals(((J.FieldAccess) fieldAccess.getTarget()).getSimpleName())));
    }

    private J.Assignment handleAssignment(J.Assignment a) {
        if (!isCompatibilityAssignment(a)) {
            return a;
        }

        DeclarationStyle currentStyle = getCurrentStyle(a.getAssignment());
        Integer currentMajor = getMajorVersion(a.getAssignment());
        if (shouldUpdateVersion(currentMajor) || shouldUpdateStyle(currentStyle)) {
            DeclarationStyle actualStyle = declarationStyle == null ? currentStyle : declarationStyle;
            return a.withAssignment(changeJavaVersion(a.getAssignment(), actualStyle));
        }

        return a;
    }

    private boolean shouldUpdateVersion(@Nullable Integer currentMajor) {
        return currentMajor != null && (currentMajor < version || currentMajor > version && TRUE.equals(allowDowngrade));
    }

    private boolean shouldUpdateStyle(@Nullable DeclarationStyle currentStyle) {
        return declarationStyle != null && declarationStyle != currentStyle;
    }

    private J.MethodInvocation handleMethodInvocation(J.MethodInvocation m, boolean matchedSourceCompatibility, boolean matchedTargetCompatibility) {
        if ("jvmToolchain".equals(m.getSimpleName()) || isMethodInvocation(m, "JavaLanguageVersion", "of")) {
            List<Expression> args = m.getArguments();

            if (args.size() == 1) {
                if (args.get(0) instanceof J.Literal || args.get(0) instanceof J.FieldAccess ||
                        ("jvmToolchain".equals(m.getSimpleName()) && args.get(0) instanceof J.Lambda)) {
                    DeclarationStyle currentStyle = getCurrentStyle(m.getArguments().get(0));
                    Integer currentMajor = getMajorVersion(args.get(0));
                    if (shouldUpdateVersion(currentMajor) || shouldUpdateStyle(declarationStyle)) {
                        DeclarationStyle actualStyle = declarationStyle == null ? currentStyle : declarationStyle;
                        return m.withArguments(ListUtils.mapFirst(m.getArguments(), it -> changeJavaVersion(it, actualStyle)));
                    }
                    return m;
                }
            }

            return SearchResult.found(m, "This couldn't be updated to Java " + version + " automatically. Change it by hand.");
        }

        // The property API spelling of `options.release = 8`
        if (compatibilityType == null && "set".equals(m.getSimpleName()) && m.getArguments().size() == 1 &&
                m.getSelect() instanceof J.FieldAccess && isCompilerRelease((J.FieldAccess) m.getSelect())) {
            DeclarationStyle currentStyle = getCurrentStyle(m.getArguments().get(0));
            Integer currentMajor = getMajorVersion(m.getArguments().get(0));
            if (shouldUpdateVersion(currentMajor) || shouldUpdateStyle(currentStyle)) {
                DeclarationStyle actualStyle = declarationStyle == null ? currentStyle : declarationStyle;
                return m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> changeJavaVersion(arg, actualStyle)));
            }
            return m;
        }

        if (matchedSourceCompatibility || matchedTargetCompatibility) {
            if (compatibilityType != null && (
                    (compatibilityType == CompatibilityType.source && !matchedSourceCompatibility) ||
                            (compatibilityType == CompatibilityType.target && !matchedTargetCompatibility))) {
                return m;
            }

            if (m.getArguments().size() == 1 && (m.getArguments().get(0) instanceof J.Literal || m.getArguments().get(0) instanceof J.FieldAccess)) {
                DeclarationStyle currentStyle = getCurrentStyle(m.getArguments().get(0));
                Integer currentMajor = getMajorVersion(m.getArguments().get(0));
                if (shouldUpdateVersion(currentMajor) || shouldUpdateStyle(declarationStyle)) {
                    DeclarationStyle actualStyle = declarationStyle == null ? currentStyle : declarationStyle;
                    return m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> changeJavaVersion(arg, actualStyle)));
                }
                return m;
            }

            return SearchResult.found(m, "This couldn't be updated to Java " + version + " automatically. Change it by hand.");
        }

        return m;
    }

    private int getMajorVersion(@Nullable String version) {
        if (version == null) {
            return -1;
        }
        try {
            return Integer.parseInt(normalize(version));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private @Nullable Integer getMajorVersion(Expression expression) {
        if (expression instanceof J.Literal) {
            J.Literal argument = (J.Literal) expression;
            JavaType.Primitive type = argument.getType();
            if (type == JavaType.Primitive.String) {
                return getMajorVersion((String) argument.getValue());
            } else if (type == JavaType.Primitive.Int) {
                return (int) requireNonNull(argument.getValue());
            } else if (type == JavaType.Primitive.Double) {
                return getMajorVersion(requireNonNull(argument.getValue()).toString());
            }
        } else if (expression instanceof J.FieldAccess) {
            J.FieldAccess field = (J.FieldAccess) expression;
            J.Identifier identifier = field.getName();
            if (field.getTarget() instanceof J.FieldAccess && "majorVersion".equals(identifier.getSimpleName())) {
                identifier = ((J.FieldAccess) field.getTarget()).getName();
            }
            return getMajorVersion(identifier.getSimpleName());
        } else if (isMethodInvocation(expression, "JavaVersion", "toVersion")) {
            J.MethodInvocation method = (J.MethodInvocation) expression;
            if (method.getArguments().get(0) instanceof J.Literal) {
                return getMajorVersion(method.getArguments().get(0));
            }
        }

        return null;
    }

    private @Nullable DeclarationStyle getCurrentStyle(Expression expression) {
        if (expression instanceof J.Literal) {
            J.Literal argument = (J.Literal) expression;
            JavaType.Primitive type = argument.getType();
            if (type == JavaType.Primitive.String) {
                return DeclarationStyle.String;
            } else if (type == JavaType.Primitive.Int) {
                return DeclarationStyle.Number;
            } else if (type == JavaType.Primitive.Double) {
                return DeclarationStyle.Number;
            }
        } else if (expression instanceof J.FieldAccess) {
            return DeclarationStyle.Enum;
        }

        return null;
    }

    private String normalize(String version) {
        if (version.contains("\"") || version.contains("'")) {
            version = version.replace("\"", "").replace("'", "");
        }

        if (!version.contains(".") && !version.contains("_")) {
            return version;
        }

        if (version.contains("_")) {
            String removePrefix = version.substring(version.indexOf("_") + 1);
            if (removePrefix.startsWith("1_")) {
                return removePrefix.substring(removePrefix.indexOf("_") + 1);
            }
            return removePrefix;
        }

        return version.substring(version.indexOf(".") + 1);
    }

    private static boolean isJavaVersionConstant(J.FieldAccess fieldAccess) {
        if ("majorVersion".equals(fieldAccess.getSimpleName()) && fieldAccess.getTarget() instanceof J.FieldAccess) {
            return isJavaVersionConstant((J.FieldAccess) fieldAccess.getTarget());
        }
        Expression target = fieldAccess.getTarget();
        String targetName = target instanceof J.Identifier ? ((J.Identifier) target).getSimpleName() :
                target instanceof J.FieldAccess ? ((J.FieldAccess) target).getSimpleName() : null;
        return "JavaVersion".equals(targetName) && fieldAccess.getSimpleName().startsWith("VERSION_");
    }

    private Expression changeJavaVersion(Expression expression, @Nullable DeclarationStyle style) {
        String newJavaVersion = version <= 8 ? "1." + version : String.valueOf(version);
        String newJavaVersionEnum = version <= 8 ? "VERSION_1_" + version : "VERSION_" + version;
        double newJavaVersionDouble = Double.parseDouble("1." + version);

        if (expression instanceof J.Literal) {
            J.Literal literal = (J.Literal) expression;
            if (style == null) {
                if (literal.getType() == JavaType.Primitive.String) {
                    return changeJavaVersion(literal, DeclarationStyle.String);
                } else if (literal.getType() == JavaType.Primitive.Int || literal.getType() == JavaType.Primitive.Double) {
                    return changeJavaVersion(literal, DeclarationStyle.Number);
                }
            } else if (style == DeclarationStyle.String) {
                if (literal.getType() == JavaType.Primitive.String) {
                    expression = ChangeStringLiteral.withStringValue(literal, newJavaVersion);
                } else {
                    expression = literal.withType(JavaType.Primitive.String).withValue(newJavaVersion).withValueSource("'" + newJavaVersion + "'");
                }
            } else if (style == DeclarationStyle.Enum) {
                expression = changeJavaVersion(newJavaVersionEnum, literal.getPrefix(), literal.getMarkers());
            } else if (style == DeclarationStyle.Number) {
                if (version <= 8) {
                    expression = literal.withType(JavaType.Primitive.Double).withValue(newJavaVersionDouble).withValueSource("1." + version);
                } else {
                    expression = literal.withType(JavaType.Primitive.Int).withValue(version).withValueSource(String.valueOf(version));
                }
            }
        } else if (expression instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) expression;
            if (!isJavaVersionConstant(fieldAccess)) {
                // Versions.java, rootProject.ext.javaVersion and the like are the build's own properties, whose value
                // is set elsewhere and which have no VERSION_N member to rename them to.
                return expression;
            }
            if (style == DeclarationStyle.String) {
                expression = new J.Literal(randomId(), fieldAccess.getPrefix(), fieldAccess.getMarkers(), newJavaVersion, "'" + newJavaVersion + "'", emptyList(), JavaType.Primitive.String);
            } else if (style == DeclarationStyle.Enum) {
                if (((J.FieldAccess) expression).getTarget() instanceof J.FieldAccess && "majorVersion".equals(((J.FieldAccess) expression).getName().getSimpleName())) {
                    expression = fieldAccess.withTarget(changeJavaVersion(fieldAccess.getTarget(), style));
                } else {
                    expression = fieldAccess.withName(fieldAccess.getName().withSimpleName(newJavaVersionEnum));
                }
            } else if (style == DeclarationStyle.Number) {
                expression = changeJavaVersion(newJavaVersionDouble, fieldAccess.getPrefix(), fieldAccess.getMarkers());
            }
        } else if (isMethodInvocation(expression, "JavaVersion", "toVersion")) {
            J.MethodInvocation m = (J.MethodInvocation) expression;
            if (style == null) {
                expression = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                    if (arg instanceof J.Literal) {
                        if (arg.getType() == JavaType.Primitive.String) {
                            return changeJavaVersion(arg, DeclarationStyle.String);
                        } else if (arg.getType() == JavaType.Primitive.Int || arg.getType() == JavaType.Primitive.Double) {
                            return changeJavaVersion(arg, DeclarationStyle.Number);
                        }
                    }
                    return arg;
                }));
            } else if (style == DeclarationStyle.String) {
                expression = new J.Literal(randomId(), m.getPrefix(), m.getMarkers(), newJavaVersion, "'" + newJavaVersion + "'", emptyList(), JavaType.Primitive.String);
            } else if (style == DeclarationStyle.Enum) {
                expression = changeJavaVersion(newJavaVersionEnum, m.getPrefix(), m.getMarkers());
            } else if (style == DeclarationStyle.Number) {
                expression = changeJavaVersion(newJavaVersionDouble, m.getPrefix(), m.getMarkers());
            }
        }

        return expression;
    }

    private Expression changeJavaVersion(String newJavaVersionEnum, Space prefix, Markers markers) {
        return new J.FieldAccess(
                randomId(),
                prefix,
                markers,
                new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "JavaVersion", JavaType.ShallowClass.build("org.gradle.api.JavaVersion"), null),
                new JLeftPadded<>(Space.EMPTY, new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), newJavaVersionEnum, null, null), Markers.EMPTY),
                JavaType.ShallowClass.build("org.gradle.api.JavaVersion")
        );
    }

    private Expression changeJavaVersion(double newJavaVersionDouble, Space prefix, Markers markers) {
        if (version <= 8) {
            return new J.Literal(randomId(), prefix, markers, newJavaVersionDouble, String.valueOf(newJavaVersionDouble), emptyList(), JavaType.Primitive.Double);
        }
        return new J.Literal(randomId(), prefix, markers, version, String.valueOf(version), emptyList(), JavaType.Primitive.Int);
    }

    private static boolean isMethodInvocation(J expression, String clazz, String method) {
        return expression instanceof J.MethodInvocation &&
                ((J.MethodInvocation) expression).getSimpleName().equals(method) &&
                ((J.MethodInvocation) expression).getSelect() instanceof J.Identifier &&
                ((J.Identifier) ((J.MethodInvocation) expression).getSelect()).getSimpleName().equals(clazz);
    }

    private String styleMissingCompatibilityVersion(@Nullable DeclarationStyle declarationStyle) {
        if (declarationStyle == DeclarationStyle.String) {
            return version <= 8 ? "'1." + version + "'" : "'" + version + "'";
        } else if (declarationStyle == DeclarationStyle.Enum) {
            return version <= 8 ? "JavaVersion.VERSION_1_" + version : "JavaVersion.VERSION_" + version;
        } else if (version <= 8) {
            return "1." + version;
        }
        return String.valueOf(version);
    }

    public enum CompatibilityType {
        source, target
    }

    public enum DeclarationStyle {
        Enum, Number, String
    }
}
