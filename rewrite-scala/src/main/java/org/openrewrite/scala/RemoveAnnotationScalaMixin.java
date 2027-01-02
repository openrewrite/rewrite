/*
 * Copyright 2027 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.scala;

import org.openrewrite.ExecutionContext;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.scala.marker.Implicit;
import org.openrewrite.scala.marker.ValVarKeyword;

import java.util.List;

/**
 * Replaces the declaration methods of {@code RemoveAnnotationVisitor} on Scala sources, for which it is registered in
 * {@code META-INF/rewrite/mixins}. Those give the space ahead of a removed annotation to what Java prints next, which
 * in Scala can be a modifier that prints nothing, or the type after the name.
 */
public class RemoveAnnotationScalaMixin extends ScalaIsoVisitor<ExecutionContext> {

    @Override
    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
        J.ClassDeclaration c = unwrapPlainConstructor(super.visitClassDeclaration(classDecl, ctx));
        if (!lostFirst(classDecl.getLeadingAnnotations(), c.getLeadingAnnotations())) {
            return c;
        }
        Space start = classDecl.getLeadingAnnotations().get(0).getPrefix();
        if (!c.getLeadingAnnotations().isEmpty()) {
            return c.withLeadingAnnotations(startWith(c.getLeadingAnnotations(), start));
        } else if (c.getModifiers().stream().anyMatch(RemoveAnnotationScalaMixin::isPrinted)) {
            return c.withModifiers(startWith(c.getModifiers(), start));
        }
        J.ClassDeclaration.Kind kind = c.getPadding().getKind();
        return c.getPadding().withKind(kind.withPrefix(kind.getPrefix().withWhitespace(start.getWhitespace())));
    }

    /**
     * A class holds the parameters of a constructor without annotations and modifiers itself.
     */
    private static J.ClassDeclaration unwrapPlainConstructor(J.ClassDeclaration c) {
        List<Statement> constructor = c.getPrimaryConstructor();
        if (constructor != null && constructor.size() == 1 && constructor.get(0) instanceof J.MethodDeclaration) {
            J.MethodDeclaration m = (J.MethodDeclaration) constructor.get(0);
            if (m.getLeadingAnnotations().isEmpty() && m.getModifiers().isEmpty() && m.getComments().isEmpty()) {
                return c.getPadding().withPrimaryConstructor(m.getPadding().getParameters());
            }
        }
        return c;
    }

    @Override
    public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
        J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
        if (!lostFirst(method.getLeadingAnnotations(), m.getLeadingAnnotations())) {
            return m;
        }
        Space start = method.getLeadingAnnotations().get(0).getPrefix();
        return m.getLeadingAnnotations().isEmpty() ?
                m.withModifiers(startWith(m.getModifiers(), start)) :
                m.withLeadingAnnotations(startWith(m.getLeadingAnnotations(), start));
    }

    @Override
    public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
        J.VariableDeclarations v = super.visitVariableDeclarations(multiVariable, ctx);
        if (!lostFirst(multiVariable.getLeadingAnnotations(), v.getLeadingAnnotations())) {
            return v;
        }
        Space start = multiVariable.getLeadingAnnotations().get(0).getPrefix();
        if (!v.getLeadingAnnotations().isEmpty()) {
            return v.withLeadingAnnotations(startWith(v.getLeadingAnnotations(), start));
        } else if (!v.getModifiers().isEmpty()) {
            return v.withModifiers(startWith(v.getModifiers(), start));
        } else if (isParameter()) {
            return v.withVariables(ListUtils.mapFirst(v.getVariables(), variable ->
                    variable.withName(variable.getName().withPrefix(variable.getName().getPrefix().withWhitespace(start.getWhitespace())))));
        }
        // The marker holds the space ahead of `var`
        return v.getMarkers().findFirst(ValVarKeyword.class)
                .filter(marker -> marker.beforeKeyword().trim().isEmpty())
                .map(marker -> v.withMarkers(v.getMarkers().removeByType(ValVarKeyword.class)))
                .orElse(v);
    }

    /**
     * Whether the cursor is at a parameter, which starts with its name where a field or local starts with {@code var}.
     * The parameter lists of a method after its first are those of a {@link J.Lambda}.
     */
    private boolean isParameter() {
        Object parent = getCursor().getParentTreeCursor().getValue();
        return parent instanceof J.MethodDeclaration || parent instanceof J.ClassDeclaration ||
               parent instanceof J.Lambda.Parameters;
    }

    private static boolean lostFirst(List<J.Annotation> before, List<J.Annotation> after) {
        return !before.isEmpty() && (after.isEmpty() || !after.get(0).getId().equals(before.get(0).getId()));
    }

    private static <J2 extends J> List<J2> startWith(List<J2> trees, Space start) {
        boolean[] started = {false};
        return ListUtils.map(trees, tree -> {
            if (started[0] || !isPrinted(tree)) {
                return tree;
            }
            started[0] = true;
            return tree.withPrefix(tree.getPrefix().withWhitespace(start.getWhitespace()));
        });
    }

    private static boolean isPrinted(J tree) {
        return !tree.getMarkers().findFirst(Implicit.class).isPresent();
    }
}
