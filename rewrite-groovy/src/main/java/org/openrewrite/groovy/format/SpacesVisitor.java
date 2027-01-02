/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.groovy.format;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Tree;
import org.openrewrite.groovy.marker.AsStyleTypeCast;
import org.openrewrite.groovy.marker.InStyleForEachLoop;
import org.openrewrite.groovy.marker.LambdaStyle;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.ToBeRemoved;
import org.openrewrite.java.style.*;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JLeftPadded;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.StyleHelper;

import java.util.List;
import java.util.function.Supplier;

public class SpacesVisitor<P> extends org.openrewrite.java.format.SpacesVisitor<P> {
    public SpacesVisitor(List<NamedStyles> styles, @Nullable Tree stopAfter) {
        this(StyleHelper.getStyle(SpacesStyle.class, styles, (Supplier<SpacesStyle>) IntelliJ::spaces), StyleHelper.getStyle(EmptyForInitializerPadStyle.class, styles), StyleHelper.getStyle(EmptyForIteratorPadStyle.class, styles), StyleHelper.getStyle(WrappingAndBracesStyle.class, styles, (Supplier<WrappingAndBracesStyle>) IntelliJ::wrappingAndBraces), stopAfter);
    }

    /// @deprecated Use [#SpacesVisitor(List, Tree)], wrapping explicit styles with `StyleHelper.fromStyles(...)`.
    @Deprecated
    public SpacesVisitor(SpacesStyle spacesStyle, @Nullable EmptyForInitializerPadStyle emptyForInitializerPadStyle, @Nullable EmptyForIteratorPadStyle emptyForIteratorPadStyle, WrappingAndBracesStyle wrappingAndBracesStyle, @Nullable Tree stopAfter) {
        super(spacesStyle, emptyForInitializerPadStyle, emptyForIteratorPadStyle, wrappingAndBracesStyle, stopAfter);
    }

    @Override
    public J.TypeCast visitTypeCast(J.TypeCast typeCast, P p) {
        if (typeCast.getMarkers().findFirst(AsStyleTypeCast.class).isPresent()) {
            // For Groovy as-style casts (e.g., "expr as Type"), the space before the "as" keyword
            // is stored in ControlParentheses -> JRightPadded.after. The Java SpacesVisitor would
            // strip this space because it treats it as within-parentheses padding for Java-style
            // casts. Skip Java's SpacesVisitor processing entirely for as-style casts to preserve
            // the required whitespace around the "as" keyword.
            return typeCast;
        }
        return super.visitTypeCast(typeCast, p);
    }

    @Override
    public J.Lambda visitLambda(J.Lambda lambda, P p) {
        J.Lambda l = super.visitLambda(lambda, p);
        List<J> parameters = lambda.getParameters().getParameters();
        if (parameters.isEmpty() || lambda.getParameters().isParenthesized() ||
            lambda.getMarkers().findFirst(LambdaStyle.class).map(LambdaStyle::isJavaStyle).orElse(false)) {
            return l;
        }
        // A closure's parameters follow `{`, so Java's rule of no padding after `(` must not eat the space there
        Space beforeFirst = parameters.get(0).getPrefix();
        return l.withParameters(l.getParameters().withParameters(ListUtils.mapFirst(l.getParameters().getParameters(),
                param -> param.withPrefix(beforeFirst))));
    }

    @Override
    public @Nullable <T> JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right, JRightPadded.Location loc, P p) {
        switch (loc) {
            case METHOD_SELECT:
                loc = JRightPadded.Location.LANGUAGE_EXTENSION;
                break;
            case FOREACH_VARIABLE:
                // The style is for the colon of `for (x : xs)`. The `in` of `for (x in xs)` can't do without its space.
                if (getCursor().firstEnclosingOrThrow(J.ForEachLoop.class).getMarkers().findFirst(InStyleForEachLoop.class).isPresent()) {
                    loc = JRightPadded.Location.LANGUAGE_EXTENSION;
                }
                break;
        }
        return super.visitRightPadded(right, loc, p);
    }

    /**
     * Without a space, the `= ~` of `pattern = ~/a+/` becomes the find operator `=~`.
     */
    @Override
    protected boolean needsSpaceAfterAssignment(Expression assigned) {
        if (assigned instanceof J.Literal) {
            String source = ((J.Literal) assigned).getValueSource();
            return source != null && source.startsWith("~");
        }
        if (assigned instanceof G.GString) {
            return ((G.GString) assigned).getDelimiter().startsWith("~");
        }
        return assigned instanceof J.Unary && ((J.Unary) assigned).getOperator() == J.Unary.Type.Complement;
    }

    @Override
    public <T> @Nullable JLeftPadded<T> visitLeftPadded(@Nullable JLeftPadded<T> left, JLeftPadded.Location loc, P p) {
        return super.visitLeftPadded(left, JLeftPadded.Location.LANGUAGE_EXTENSION, p);
    }

    @Override
    public Space visitSpace(@Nullable Space space, Space.Location loc, P ctx) {
        switch (loc) {
            case TERNARY_PREFIX:
            case TERNARY_TRUE:
            case TERNARY_FALSE:
            case UNARY_PREFIX:
            case UNARY_OPERATOR:
            case BINARY_PREFIX:
            case BINARY_OPERATOR:
            case METHOD_SELECT_SUFFIX:
            case METHOD_INVOCATION_NAME:
                loc = Space.Location.LANGUAGE_EXTENSION;
                break;
        }
        return super.visitSpace(space, loc, ctx);
    }
}
