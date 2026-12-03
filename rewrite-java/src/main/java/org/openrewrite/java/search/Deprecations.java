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
package org.openrewrite.java.search;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.java.AnnotationMatcher;
import org.openrewrite.java.service.AnnotationService;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Javadoc;
import org.openrewrite.java.tree.TypeUtils;

import java.util.Iterator;
import java.util.List;

final class Deprecations {
    private static final String JAVA_DEPRECATED = "java.lang.Deprecated";
    private static final String KOTLIN_DEPRECATED = "kotlin.Deprecated";
    private static final AnnotationMatcher JAVA_DEPRECATED_MATCHER = new AnnotationMatcher("@" + JAVA_DEPRECATED);
    private static final AnnotationMatcher KOTLIN_DEPRECATED_MATCHER = new AnnotationMatcher("@" + KOTLIN_DEPRECATED);

    private Deprecations() {
    }

    static boolean isDeprecated(List<JavaType.FullyQualified> annotations) {
        for (JavaType.FullyQualified annotation : annotations) {
            if (TypeUtils.isOfClassType(annotation, JAVA_DEPRECATED) ||
                TypeUtils.isOfClassType(annotation, KOTLIN_DEPRECATED)) {
                return true;
            }
        }
        return false;
    }

    static boolean isInJavadoc(Cursor cursor) {
        return cursor.firstEnclosing(Javadoc.class) != null;
    }

    // javac ignores `@Deprecated` on local variables and parameters
    static boolean isLocalVariableOrParameter(JavaType.@Nullable Variable variable) {
        return variable != null && variable.getOwner() instanceof JavaType.Method;
    }

    static boolean isWithinDeprecatedScope(Cursor cursor, AnnotationService annotationService) {
        Iterator<Cursor> cursorPath = cursor.getPathAsCursors();
        while (cursorPath.hasNext()) {
            if (isDeprecatedScope(cursorPath.next(), annotationService)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDeprecatedScope(Cursor cursor, AnnotationService annotationService) {
        Object value = cursor.getValue();
        if (value instanceof J.EnumValue) {
            for (J.Annotation annotation : ((J.EnumValue) value).getAnnotations()) {
                if (isDeprecatedAnnotation(annotation)) {
                    return true;
                }
            }
            return false;
        }
        return (value instanceof J.ClassDeclaration || value instanceof J.MethodDeclaration ||
                value instanceof J.VariableDeclarations && !declaresLocals((J.VariableDeclarations) value)) &&
               (annotationService.matches(cursor, JAVA_DEPRECATED_MATCHER) ||
                annotationService.matches(cursor, KOTLIN_DEPRECATED_MATCHER));
    }

    private static boolean declaresLocals(J.VariableDeclarations variableDeclarations) {
        List<J.VariableDeclarations.NamedVariable> variables = variableDeclarations.getVariables();
        return !variables.isEmpty() && isLocalVariableOrParameter(variables.get(0).getVariableType());
    }

    private static boolean isDeprecatedAnnotation(J.Annotation annotation) {
        return JAVA_DEPRECATED_MATCHER.matches(annotation) || KOTLIN_DEPRECATED_MATCHER.matches(annotation);
    }
}
