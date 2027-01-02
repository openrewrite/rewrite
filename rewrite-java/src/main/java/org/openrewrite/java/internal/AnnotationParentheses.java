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
package org.openrewrite.java.internal;

import org.openrewrite.Cursor;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Markers;

import static java.util.Collections.singletonList;

/**
 * Java needs no space behind the closing parenthesis of an annotation, as in {@code @A("x")class B}. Where an annotation
 * loses its arguments there, it keeps empty parentheses, or {@code @Aclass B} would be left.
 */
public final class AnnotationParentheses {
    private AnnotationParentheses() {
    }

    /**
     * @param before the annotation in the source
     * @param after  the annotation that takes its place
     * @param cursor the cursor of the annotation in the source
     * @return {@code after}, with empty parentheses if a word follows it directly
     */
    public static J.Annotation keepApart(J.Annotation before, J.Annotation after, Cursor cursor) {
        if (before.getPadding().getArguments() == null || after.getPadding().getArguments() != null ||
            cursor.firstEnclosing(J.CompilationUnit.class) == null || !isFollowedByWord(before, cursor)) {
            return after;
        }
        // It had empty parentheses already, and a recipe may not change it in every cycle
        if (before.getAnnotationType() == after.getAnnotationType() && before.getPadding().getArguments().getElements().get(0) instanceof J.Empty) {
            return before;
        }
        JContainer<Expression> none = JContainer.build(singletonList(
                JRightPadded.build(new J.Empty(Tree.randomId(), Space.EMPTY, Markers.EMPTY))));
        return after.getPadding().withArguments(none);
    }

    private static boolean isFollowedByWord(J.Annotation annotation, Cursor cursor) {
        Cursor parent = cursor.getParentTreeCursor();
        int[] end = {-1};
        PrintOutputCapture<Integer> out = new PrintOutputCapture<>(0);
        new JavaPrinter<Integer>() {
            @Override
            public J visitAnnotation(J.Annotation a, PrintOutputCapture<Integer> p) {
                super.visitAnnotation(a, p);
                if (a.isScope(annotation)) {
                    end[0] = p.getOut().length();
                }
                return a;
            }

            @Override
            public J visitBlock(J.Block block, PrintOutputCapture<Integer> p) {
                // The annotations of a declaration are before its body
                return block;
            }
        }.visit((J) parent.getValue(), out, parent.getParentOrThrow());
        String source = out.getOut();
        return end[0] >= 0 && end[0] < source.length() && Character.isJavaIdentifierPart(source.charAt(end[0]));
    }
}
