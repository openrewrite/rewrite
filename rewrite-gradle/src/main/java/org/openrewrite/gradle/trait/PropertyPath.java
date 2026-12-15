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
package org.openrewrite.gradle.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.kotlin.marker.IndexedAccess;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Arrays.asList;
import static java.util.Collections.unmodifiableList;

/**
 * How a Gradle build script names a property, as the steps Gradle takes to look it up.
 * <p>
 * Gradle never looks up a dotted name as a whole: {@code versions.guava} finds the property {@code versions}, then
 * its {@code guava} entry, which is two steps. A name passed as a string is one step even when it contains a dot,
 * as in {@code ext['jackson.version']} or {@code property('jackson.version')}. Keeping the steps apart is what
 * tells the entry of {@code ext.jackson = [version: '2.14']} from the property {@code ext['jackson.version']},
 * which only the dependency management plugin and {@code property()} can read.
 */
@Value
public class PropertyPath {
    List<String> segments;

    public static PropertyPath of(String... segments) {
        return new PropertyPath(unmodifiableList(asList(segments)));
    }

    public PropertyPath child(String segment) {
        return new PropertyPath(unmodifiableList(ListUtils.concat(segments, segment)));
    }

    /**
     * The property an expression reads, however it is written: {@code foo}, {@code versions.foo},
     * {@code versions['foo']}, {@code property('foo')}, {@code findProperty('foo')}, {@code properties['foo']},
     * {@code ext['foo']} or Kotlin's {@code extra["foo"]}. A leading {@code project} or {@code rootProject}, and its
     * {@code ext} or {@code extra}, only say where Gradle starts looking and are left out, except in
     * {@code project.version}, which reads the project's own version rather than a property named {@code version}.
     * The extra properties of anything but {@code gradle} and {@code settings} are taken for a project's, so
     * {@code it.ext.foo} is {@code foo}, while {@code gradle.ext.foo} is {@code gradle.foo}.
     *
     * @return the property read, or null if the expression is not a reference this understands
     */
    public static @Nullable PropertyPath read(@Nullable J reference) {
        if (reference instanceof J.Identifier) {
            return of(((J.Identifier) reference).getSimpleName());
        }
        if (reference instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) reference;
            return property(fieldAccess.getTarget(), fieldAccess.getSimpleName(), false);
        }
        if (reference instanceof G.Binary) {
            G.Binary binary = (G.Binary) reference;
            return binary.getOperator() == G.Binary.Type.Access ?
                    property(binary.getLeft(), stringLiteral(binary.getRight()), true) : null;
        }
        if (reference instanceof J.MethodInvocation) {
            J.MethodInvocation method = (J.MethodInvocation) reference;
            String argument = method.getArguments().size() == 1 ? stringLiteral(method.getArguments().get(0)) : null;
            if (method.getMarkers().findFirst(IndexedAccess.class).isPresent()) {
                return property(method.getSelect(), argument, true);
            }
            if ("property".equals(method.getSimpleName()) || "findProperty".equals(method.getSimpleName())) {
                return argument == null ? null : of(argument);
            }
        }
        return null;
    }

    private static @Nullable PropertyPath property(@Nullable Expression owner, @Nullable String name, boolean subscript) {
        if (owner == null || name == null) {
            return null;
        }
        if (!subscript && "Companion".equals(name)) {
            // A companion object adds no name to its members' declarations
            return read(owner);
        }
        Expression scope = owner;
        if (isExtraProperties(owner) || "properties".equals(lastName(owner))) {
            scope = owner instanceof J.FieldAccess ? ((J.FieldAccess) owner).getTarget() : null;
            if (!isGradle(scope)) {
                // The extra properties of a project however it is reached: `it.ext.x`, `project(':lib').ext['x']`
                return of(name);
            }
        } else if (isProject(owner)) {
            return subscript || !"version".equals(name) ? of(name) : of(lastName(owner), name);
        }
        PropertyPath scopePath = read(scope);
        return scopePath == null ? null : scopePath.child(name);
    }

    /**
     * @return whether this reads the version of the project itself, {@code project.version} or
     * {@code rootProject.version}, which no property declaration sets. A bare {@code version} can be a variable
     * of the script instead.
     */
    public boolean isProjectVersion() {
        return segments.size() == 2 && "version".equals(segments.get(1)) &&
               ("project".equals(segments.get(0)) || "rootProject".equals(segments.get(0)));
    }

    /**
     * @return whether this is a key of gradle.properties that sets the project's own coordinates rather than a
     * property a dependency could read as its version
     */
    public boolean isProjectCoordinate() {
        return segments.size() == 1 && ("version".equals(segments.get(0)) || "group".equals(segments.get(0)));
    }

    /**
     * As {@link #read(J)}, with a bare name looked up in the imports of the script first: it reads a member of an
     * object the script imports, as Kotlin's {@code import Build_gradle.Versions.lib} or
     * {@code import Build_gradle.Versions.*} for {@code object Versions}, and otherwise the name itself.
     */
    static @Nullable PropertyPath read(@Nullable J reference, Cursor cursor) {
        return reference instanceof J.Identifier ? readName((J.Identifier) reference, cursor) : read(reference);
    }

    private static PropertyPath readName(J.Identifier name, Cursor cursor) {
        JavaSourceFile sourceFile = cursor.firstEnclosing(JavaSourceFile.class);
        if (sourceFile != null) {
            for (J.Import anImport : sourceFile.getImports()) {
                List<String> segments = new ArrayList<>();
                Expression qualifier = anImport.getQualid();
                while (qualifier instanceof J.FieldAccess) {
                    segments.add(0, ((J.FieldAccess) qualifier).getSimpleName());
                    qualifier = ((J.FieldAccess) qualifier).getTarget();
                }
                if (qualifier instanceof J.Identifier) {
                    segments.add(0, ((J.Identifier) qualifier).getSimpleName());
                }
                if (anImport.getAlias() != null || segments.size() < 2) {
                    continue;
                }
                if (segments.get(0).endsWith("_gradle")) {
                    segments.remove(0);
                }
                // A companion object adds no name to its members' declarations
                segments.removeIf("Companion"::equals);
                int last = segments.size() - 1;
                if ("*".equals(segments.get(last)) && last > 0 &&
                    declaresMember(sourceFile, segments.get(last - 1), name.getSimpleName())) {
                    segments.set(last, name.getSimpleName());
                }
                if (segments.get(last).equals(name.getSimpleName())) {
                    return new PropertyPath(unmodifiableList(segments));
                }
            }
        }
        return of(name.getSimpleName());
    }

    private static boolean declaresMember(JavaSourceFile sourceFile, String className, String member) {
        return new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, AtomicBoolean found) {
                if (className.equals(classDecl.getSimpleName()) && classDecl.getBody().getStatements().stream().anyMatch(
                        statement -> statement instanceof J.VariableDeclarations &&
                                     ((J.VariableDeclarations) statement).getVariables().stream().anyMatch(v -> member.equals(v.getSimpleName())))) {
                    found.set(true);
                }
                return super.visitClassDeclaration(classDecl, found);
            }

            // A class declared in a closure cannot be imported, and closures hold nearly all of a build script
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean found) {
                return method;
            }
        }.reduce(sourceFile, new AtomicBoolean()).get();
    }

    static boolean isExtraProperties(@Nullable Expression expression) {
        String name = lastName(expression);
        return "ext".equals(name) || "extra".equals(name);
    }

    static @Nullable String stringLiteral(@Nullable J tree) {
        return tree instanceof J.Literal && ((J.Literal) tree).getValue() instanceof String ?
                (String) ((J.Literal) tree).getValue() : null;
    }

    // The extra properties of the Gradle invocation or of the settings are not a project's
    private static boolean isGradle(@Nullable Expression expression) {
        String name = lastName(expression);
        return "gradle".equals(name) || "settings".equals(name);
    }

    // Whatever it is read from, as in `gradle.rootProject` or `task.project`
    private static boolean isProject(@Nullable Expression expression) {
        String name = lastName(expression);
        return "project".equals(name) || "rootProject".equals(name);
    }

    private static @Nullable String lastName(@Nullable Expression expression) {
        return expression instanceof J.Identifier ? ((J.Identifier) expression).getSimpleName() :
                expression instanceof J.FieldAccess ? ((J.FieldAccess) expression).getSimpleName() : null;
    }

    /**
     * @return the segments joined by dots, which reads well but no longer tells {@code versions.foo} from
     * {@code ext['versions.foo']}
     */
    @Override
    public String toString() {
        return String.join(".", segments);
    }
}
