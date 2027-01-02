/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.kotlin.cleanup;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.kotlin.KotlinIsoVisitor;
import org.openrewrite.kotlin.internal.KotlinPrinter;
import org.openrewrite.kotlin.marker.Semicolon;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Marker;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveTrailingSemicolon extends Recipe {
    String displayName = "Remove unnecessary trailing semicolon";

    String description = "Some Java programmers may mistakenly add semicolons at the end when writing Kotlin code, but in " +
               "reality, they are not necessary.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {

        return new KotlinIsoVisitor<ExecutionContext>() {
            @Nullable
            Set<Marker> semiColonRemovable;

            @Override
            public K.CompilationUnit visitCompilationUnit(K.CompilationUnit cu, ExecutionContext ctx) {
                semiColonRemovable = CollectSemicolonRemovableElements.collect(cu);
                keepSemicolonsOfEmptyBodies(cu.getPadding().getStatements());
                return super.visitCompilationUnit(cu, ctx);
            }

            @Override
            public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                keepSemicolonsOfEmptyBodies(block.getPadding().getStatements());
                return super.visitBlock(block, ctx);
            }

            /**
             * Without its semicolon, `while (next());` takes the following statement as its body.
             */
            private void keepSemicolonsOfEmptyBodies(List<JRightPadded<Statement>> statements) {
                for (JRightPadded<Statement> statement : statements) {
                    if (endsWithEmptyBody(statement.getElement())) {
                        statement.getMarkers().findFirst(Semicolon.class).ifPresent(semiColonRemovable::remove);
                    }
                }
            }

            private boolean endsWithEmptyBody(J tree) {
                if (tree instanceof J.If) {
                    J.If iff = (J.If) tree;
                    return endsWithEmptyBody(iff.getElsePart() == null ? iff.getThenPart() : iff.getElsePart().getBody());
                } else if (tree instanceof J.WhileLoop) {
                    return endsWithEmptyBody(((J.WhileLoop) tree).getBody());
                } else if (tree instanceof J.ForEachLoop) {
                    return endsWithEmptyBody(((J.ForEachLoop) tree).getBody());
                } else if (tree instanceof J.Label) {
                    return endsWithEmptyBody(((J.Label) tree).getStatement());
                }
                return tree instanceof J.Empty;
            }

            @Override
            @SuppressWarnings("DataFlowIssue")
            public <M extends Marker> @Nullable M visitMarker(Marker marker, ExecutionContext ctx) {
                return semiColonRemovable.remove(marker) ? null : super.visitMarker(marker, ctx);
            }
        };
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class CollectSemicolonRemovableElements extends KotlinPrinter<Set<Marker>> {
        Map<Marker, Integer> semicolons = new LinkedHashMap<>();
        Pattern WS = Pattern.compile("^\\s+");
        // A lambda on the next line, which may have a label or annotations, would become an argument of the call before it
        Pattern LAMBDA = Pattern.compile("^\\s+(?:(?:\\w+@|@[\\w.]+)\\s*)*+\\{");

        private class MyKotlinJavaPrinter extends KotlinPrinter.KotlinJavaPrinter<Set<Marker>> {

            MyKotlinJavaPrinter(KotlinPrinter<Set<Marker>> kp) {
                super(kp);
            }

            @SuppressWarnings("unchecked")
            @Override
            public <M extends Marker> M visitMarker(Marker marker, PrintOutputCapture<Set<Marker>> p) {
                Marker m = super.visitMarker(marker, p);
                if (marker instanceof Semicolon) {
                    semicolons.put(marker, p.out.length());
                }
                return (M) m;
            }

            @Override
            public Space visitSpace(Space space, Space.Location loc, PrintOutputCapture<Set<Marker>> p) {
                p.append(space.getWhitespace());
                return space;
            }
        }

        public static Set<Marker> collect(J j) {
            Set<Marker> removable = new HashSet<>();
            CollectSemicolonRemovableElements printer = new CollectSemicolonRemovableElements();
            PrintOutputCapture<Set<Marker>> p = new PrintOutputCapture<>(removable);
            printer.visit(j, p);
            printer.semicolons.forEach((semicolon, end) -> {
                Matcher whitespace = printer.WS.matcher(p.out).region(end, p.out.length());
                if (whitespace.find() && whitespace.group().indexOf('\n') != -1 &&
                    !printer.LAMBDA.matcher(p.out).region(end, p.out.length()).find()) {
                    removable.add(semicolon);
                }
            });
            return removable;
        }

        @Override
        protected KotlinJavaPrinter<Set<Marker>> delegate() {
            return new MyKotlinJavaPrinter(this);
        }
    }
}
