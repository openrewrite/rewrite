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
package org.openrewrite.java.style;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.With;
import lombok.experimental.FieldDefaults;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.JavaStyle;
import org.openrewrite.style.Style;
import org.openrewrite.style.StyleHelper;

@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
@Value
@With
@AllArgsConstructor(onConstructor_ = @__({@JsonCreator}))
public class TabsAndIndentsStyle implements JavaStyle {
    Boolean useTabCharacter;
    Integer tabSize;
    Integer indentSize;
    Integer continuationIndent;
    Boolean indentsRelativeToExpressionStart;

    /**
     * When a method chain is broken over several lines, the arguments of its first call (such as
     * {@code Stream.concat(} in {@code Stream.concat(a, b).collect(c)}) are indented from the
     * chained calls that follow it, one more continuation indent than the statement's own. The same goes for the
     * arguments of a call, or a constructor, that is the first operand of a binary expression whose operator starts a line.
     * This is how palantir-java-format lays them out.
     */
    @Nullable
    Boolean indentChainStarterArgumentsFromChain;

    /**
     * Continuation lines of a broken binary or ternary expression are indented one continuation indent from
     * the line the expression starts on, so one nested in another, or in parentheses, is indented further than
     * the outer one, and so are the names of a broken {@code implements}, {@code permits} or {@code throws} list and a method name that starts a line after a wrapped return type. This is how
     * palantir-java-format lays them out.
     */
    @Nullable
    Boolean indentNestedExpressionsFromLine;

    /**
     * The elements of an array initializer that is broken over several lines are indented by the indent size
     * from the line the initializer starts on, not by the continuation indent.
     * This is how palantir-java-format lays them out.
     */
    @Nullable
    Boolean indentArrayInitializerElementsByIndentSize;

    public TabsAndIndentsStyle(Boolean useTabCharacter, Integer tabSize, Integer indentSize, Integer continuationIndent,
                               Boolean indentsRelativeToExpressionStart) {
        this(useTabCharacter, tabSize, indentSize, continuationIndent, indentsRelativeToExpressionStart, null, null, null);
    }

    @Override
    public Style applyDefaults() {
        return StyleHelper.merge(IntelliJ.tabsAndIndents(), this);
    }
}
