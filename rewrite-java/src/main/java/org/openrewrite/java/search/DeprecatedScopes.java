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

import org.openrewrite.Cursor;
import org.openrewrite.java.AnnotationMatcher;
import org.openrewrite.java.service.AnnotationService;
import org.openrewrite.java.tree.J;

import java.util.Iterator;

final class DeprecatedScopes {
    private static final AnnotationMatcher DEPRECATED_MATCHER = new AnnotationMatcher("@java.lang.Deprecated");

    private DeprecatedScopes() {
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
                if (DEPRECATED_MATCHER.matches(annotation)) {
                    return true;
                }
            }
            return false;
        }
        return (value instanceof J.ClassDeclaration || value instanceof J.MethodDeclaration ||
                value instanceof J.VariableDeclarations) &&
               annotationService.matches(cursor, DEPRECATED_MATCHER);
    }
}
