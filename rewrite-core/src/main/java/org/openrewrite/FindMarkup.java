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
package org.openrewrite;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.marker.Markup;
import org.openrewrite.table.SourceFileMarkup;

import java.util.Locale;

@Value
@EqualsAndHashCode(callSuper = false)
public class FindMarkup extends Recipe {

    @Option(displayName = "Level",
            description = "Only list markup of this level. Every level is listed when omitted.",
            valid = {"debug", "info", "warn", "error"},
            example = "warn",
            required = false)
    @Nullable
    String level;

    @Option(displayName = "Message",
            description = "Only list markup whose message contains this text.",
            example = "dependencies are not resolved",
            required = false)
    @Nullable
    String message;

    transient SourceFileMarkup markup = new SourceFileMarkup(this);

    String displayName = "Find source files with `Markup` markers";

    String description = "Lists what a parser or build tool noted on a source file as a whole while the LST was " +
                         "built, such as why the dependencies of a build file could not be resolved. " +
                         "Markup on an element inside a file is not listed.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    SourceFile sourceFile = (SourceFile) tree;
                    for (Markup m : sourceFile.getMarkers().findAll(Markup.class)) {
                        String markupLevel = m.getClass().getSimpleName().toLowerCase(Locale.ROOT);
                        if ((level == null || level.equalsIgnoreCase(markupLevel)) &&
                            (message == null || m.getMessage() != null && m.getMessage().contains(message))) {
                            markup.insertRow(ctx, new SourceFileMarkup.Row(sourceFile.getSourcePath().toString(),
                                    markupLevel, m.getMessage(), m.getDetail()));
                        }
                    }
                }
                return tree;
            }
        };
    }
}
