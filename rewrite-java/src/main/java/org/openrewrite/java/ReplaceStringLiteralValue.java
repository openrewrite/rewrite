/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.java;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;

@Value
@EqualsAndHashCode(callSuper = false)
public class ReplaceStringLiteralValue extends Recipe {

    @Option(displayName = "Old literal `String` value",
            description = "The `String` value to replace.",
            example = "apple")
    String oldLiteralValue;

    @Option(displayName = "New literal `String` value",
            description = "The `String` value to replace with.",
            example = "orange")
    String newLiteralValue;

    String displayName = "Replace `String` literal";

    String description = "Replace the value of a complete `String` literal.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, ExecutionContext ctx) {
                J.Literal lit = super.visitLiteral(literal, ctx);
                if (lit.getType() == JavaType.Primitive.String &&
                    oldLiteralValue.equals(lit.getValue()) && !isPartOfTemplate(lit)) {
                    return withText(lit, newLiteralValue);
                }
                return lit;
            }

            /**
             * The text between the expressions of a string template has no quotes of its own. Neither has the key of a
             * Groovy map, which is a complete literal.
             */
            private boolean isPartOfTemplate(J.Literal literal) {
                return oldLiteralValue.equals(literal.getValueSource()) &&
                       !"org.openrewrite.groovy.tree.G$MapEntry".equals(getCursor().getParentTreeCursor().getValue().getClass().getName());
            }

            /**
             * Escapes what would end the literal or, in Kotlin and Groovy, start a template. An escape in the given
             * text stays as it is.
             */
            private J.Literal withText(J.Literal literal, String text) {
                JavaSourceFile sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                String language = sourceFile == null ? "" : sourceFile.getClass().getName();
                boolean templates = language.startsWith("org.openrewrite.kotlin.") || language.startsWith("org.openrewrite.groovy.");
                StringBuilder value = new StringBuilder();
                StringBuilder source = new StringBuilder("\"");
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (text.substring(i).matches("(?s)\\\\u\\p{XDigit}{4}.*")) {
                        value.append((char) Integer.parseInt(text.substring(i + 2, i + 6), 16));
                        source.append(text, i, i + 6);
                        i += 5;
                        continue;
                    }
                    int escape = c == '\\' && i + 1 < text.length() ? (templates ? "btnfr\"'\\$" : "btnfr\"'\\").indexOf(text.charAt(i + 1)) : -1;
                    if (escape >= 0) {
                        value.append("\b\t\n\f\r\"'\\$".charAt(escape));
                        source.append(c).append(text.charAt(++i));
                        continue;
                    }
                    value.append(c);
                    if (c == '\n') {
                        source.append("\\n");
                    } else if (c == '\r') {
                        source.append("\\r");
                    } else {
                        if (c == '"' || c == '\\' || c == '$' && templates) {
                            source.append('\\');
                        }
                        source.append(c);
                    }
                }
                return literal.withValue(value.toString()).withValueSource(source.append('"').toString());
            }
        };
    }

}
