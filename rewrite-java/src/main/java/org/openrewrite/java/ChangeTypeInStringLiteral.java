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
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;

import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.stream.Collectors.joining;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeTypeInStringLiteral extends Recipe {

    @Option(displayName = "Old fully-qualified type name",
            description = "Fully-qualified class name of the original type.",
            example = "org.junit.Assume")
    String oldFullyQualifiedTypeName;

    @Option(displayName = "New fully-qualified type name",
            description = "Fully-qualified class name of the replacement type, or the name of a primitive such as \"int\". The `OuterClassName$NestedClassName` naming convention should be used for nested classes.",
            example = "org.junit.jupiter.api.Assumptions")
    String newFullyQualifiedTypeName;

    String displayName = "Change type in String literals";


    @Override
    public Validated<Object> validate() {
        return Validated.none()
                .and(Validated.notBlank("oldPackageName", oldFullyQualifiedTypeName))
                .and(Validated.required("newPackageName", newFullyQualifiedTypeName));
    }

    String description = "Change a given type to another when used in a String literal.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        // Match the type's name literally, and only as a whole name: not as part of a longer one (`org.javax.type.A`,
        // `javax.type.AB`). A class nested in the type or a member of it (`javax.type.A$B`, `javax.type.A.b`) moves along.
        String notInName = "(?<![\\p{javaJavaIdentifierPart}.])";
        String nameEnds = "(?![\\p{javaJavaIdentifierPart}&&[^$]])";
        Pattern valuePattern = Pattern.compile(notInName + Pattern.quote(oldFullyQualifiedTypeName) + nameEnds);
        // In the source the name can follow an escape such as `\n`, and Kotlin and Groovy write its `$` as `\$`
        String afterEscape = "(?<=(?<!\\\\)(?:\\\\\\\\){0,9}\\\\[btnfrs])";
        String sourceName = Arrays.stream(oldFullyQualifiedTypeName.split("\\$", -1))
                .map(Pattern::quote)
                .collect(joining("\\\\?\\$"));
        Pattern sourcePattern = Pattern.compile("(?:" + notInName + "|" + afterEscape + ")" + sourceName + nameEnds);
        return new JavaVisitor<ExecutionContext>() {
            @Override
            public J visitLiteral(J.Literal literal, ExecutionContext ctx) {
                J.Literal lit = literal;
                if (literal.getType() == JavaType.Primitive.String && lit.getValue() != null && lit.getValueSource() != null) {
                    Matcher matcher = valuePattern.matcher((String) lit.getValue());
                    String newName = newNameInSource(lit.getValueSource());
                    if (newName != null && matcher.find()) {
                        String source = sourcePattern.matcher(lit.getValueSource()).replaceAll(Matcher.quoteReplacement(newName));
                        // The source can spell the name in a way that isn't recognized, such as with a Unicode escape
                        if (!source.equals(lit.getValueSource())) {
                            lit = lit.withValue(matcher.replaceAll(Matcher.quoteReplacement(newFullyQualifiedTypeName)))
                                    .withValueSource(source);
                        }
                    }
                }
                return super.visitLiteral(lit, ctx);
            }

            /**
             * The new name as it has to be written in a literal, or null if the literal can't hold it. A {@code $}
             * starts a template in Kotlin and Groovy, unless it is escaped.
             */
            private @Nullable String newNameInSource(String literalSource) {
                JavaSourceFile sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
                String language = sourceFile == null ? "" : sourceFile.getClass().getName();
                boolean kotlin = language.startsWith("org.openrewrite.kotlin.");
                if (newFullyQualifiedTypeName.indexOf('$') == -1 || literalSource.startsWith("'") ||
                    !kotlin && !language.startsWith("org.openrewrite.groovy.")) {
                    return newFullyQualifiedTypeName;
                }
                return literalSource.startsWith("\"") && !(kotlin && literalSource.startsWith("\"\"\"")) ?
                        newFullyQualifiedTypeName.replace("$", "\\$") : null;
            }
        };
    }
}
