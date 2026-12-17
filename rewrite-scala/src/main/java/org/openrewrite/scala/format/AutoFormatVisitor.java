/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.scala.format;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.Tree;
import org.openrewrite.java.format.NormalizeLineBreaksVisitor;
import org.openrewrite.java.format.NormalizeTabsOrSpacesVisitor;
import org.openrewrite.java.format.RemoveTrailingWhitespaceVisitor;
import org.openrewrite.java.style.BlankLinesStyle;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.java.style.TabsAndIndentsStyle;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.style.IntelliJ;
import org.openrewrite.scala.tree.S;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.Style;

import java.util.function.Supplier;

public class AutoFormatVisitor<P> extends ScalaIsoVisitor<P> {
    @Nullable
    private final Tree stopAfter;

    @SuppressWarnings("unused")
    public AutoFormatVisitor() {
        this(null);
    }

    public AutoFormatVisitor(@Nullable Tree stopAfter) {
        this.stopAfter = stopAfter;
    }

    @Override
    public J visit(@Nullable Tree tree, P p, Cursor cursor) {
        if (tree == null) {
            tree = cursor.getValue();
        }
        JavaSourceFile cu = tree instanceof JavaSourceFile ?
                (JavaSourceFile) tree :
                cursor.firstEnclosingOrThrow(JavaSourceFile.class);
        if (!(cu instanceof S.CompilationUnit)) {
            return (J) tree;
        }

        TabsAndIndentsStyle tabsAndIndents = style(TabsAndIndentsStyle.class, cu, IntelliJ::tabsAndIndents);

        J t = new SpacesVisitor<>(style(SpacesStyle.class, cu, IntelliJ::spaces), stopAfter).visitNonNull(tree, p, cursor.fork());
        t = new BlankLinesVisitor<>(style(BlankLinesStyle.class, cu, IntelliJ::blankLines), stopAfter).visitNonNull(t, p, cursor.fork());
        t = new NormalizeTabsOrSpacesVisitor<>(tabsAndIndents, stopAfter).visitNonNull(t, p, cursor.fork());
        t = new TabsAndIndentsVisitor<>(tabsAndIndents, stopAfter).visitNonNull(t, p, cursor.fork());
        t = new NormalizeLineBreaksVisitor<>(style(GeneralFormatStyle.class, cu, () -> new GeneralFormatStyle(false)), stopAfter).visitNonNull(t, p, cursor.fork());
        return new RemoveTrailingWhitespaceVisitor<>(stopAfter).visitNonNull(t, p, cursor.fork());
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p) {
        if (tree instanceof S.CompilationUnit) {
            return visit(tree, p, getCursor());
        }
        return (J) tree;
    }

    private static <S extends Style> S style(Class<S> styleClass, JavaSourceFile cu, Supplier<S> defaultStyle) {
        S style = NamedStyles.merge(styleClass, cu.getMarkers().findAll(NamedStyles.class));
        return style == null ? defaultStyle.get() : style;
    }
}
