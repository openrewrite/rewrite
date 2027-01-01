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
import org.openrewrite.*;
import org.openrewrite.java.tree.J;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangePackageInStringLiteral extends Recipe {
    @Option(displayName = "Old package name",
            description = "The package name to replace.",
            example = "com.yourorg.foo")
    String oldPackageName;

    @Option(displayName = "New package name",
            description = "New package name to replace the old package name with.",
            example = "com.yourorg.bar")
    String newPackageName;

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s` to `%s`", oldPackageName, newPackageName);
    }

    String displayName = "Rename package name in String literals";

    String description = "A recipe that will rename a package name in String literals.";

    @Override
    public Validated<Object> validate() {
        return Validated.none()
                .and(Validated.notBlank("oldPackageName", oldPackageName))
                .and(Validated.required("newPackageName", newPackageName));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        // Match the package name literally, and only as a whole name: not as part of a longer
        // dotted name (`org.javax.type`, `javax.typeX`), nor a hyphenated one (`javax.type-api`, `my-javax.type`),
        // nor a Maven group ID (`javax.type:type-api`), whose new name need not match the new package.
        String notInName = "(?<![\\p{javaJavaIdentifierPart}.-])";
        String name = Pattern.quote(oldPackageName) + "(?![\\p{javaJavaIdentifierPart}:-])";
        Pattern valuePattern = Pattern.compile(notInName + name);
        // In the source the name can follow an escape such as `\n`, whose letter is not part of it
        String afterEscape = "(?<=(?<!\\\\)(?:\\\\\\\\){0,9}\\\\[btnfrs])";
        Pattern sourcePattern = Pattern.compile("(?:" + notInName + "|" + afterEscape + ")" + name);
        String replacement = Matcher.quoteReplacement(newPackageName);
        return new JavaVisitor<ExecutionContext>() {
            @Override
            public J visitLiteral(J.Literal literal, ExecutionContext ctx) {
                J.Literal lit = literal;
                if (lit.getValue() instanceof String && lit.getValueSource() != null) {
                    Matcher matcher = valuePattern.matcher((String) lit.getValue());
                    if (matcher.find()) {
                        String source = sourcePattern.matcher(lit.getValueSource()).replaceAll(replacement);
                        // The source can spell the name in a way that isn't recognized, such as with a Unicode escape
                        if (!source.equals(lit.getValueSource())) {
                            lit = lit.withValue(matcher.replaceAll(replacement)).withValueSource(source);
                        }
                    }
                }
                return super.visitLiteral(lit, ctx);
            }
        };
    }
}
