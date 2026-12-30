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
package org.openrewrite.gradle.internal;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;

import java.util.ArrayList;
import java.util.List;

/**
 * Scans with other recipes and decides for itself whether they edit, as some recipes in other modules do.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class Wrapper extends ScanningRecipe<List<Object>> {
    boolean edits;
    List<ScanningRecipe<?>> delegates;

    @Override
    public String getDisplayName() {
        return "Wrap other recipes";
    }

    @Override
    public String getDescription() {
        return "Scans with other recipes and decides for itself whether they edit.";
    }

    @Override
    public List<Object> getInitialValue(ExecutionContext ctx) {
        List<Object> acc = new ArrayList<>();
        for (ScanningRecipe<?> delegate : delegates) {
            acc.add(delegate.getInitialValue(ctx));
        }
        return acc;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(List<Object> acc) {
        return each(acc, false);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(List<Object> acc) {
        return edits ? each(acc, true) : TreeVisitor.noop();
    }

    @SuppressWarnings("unchecked")
    private TreeVisitor<?, ExecutionContext> each(List<Object> acc, boolean edit) {
        return new TreeVisitor<>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                Tree t = tree;
                for (int i = 0; i < delegates.size(); i++) {
                    ScanningRecipe<Object> delegate = (ScanningRecipe<Object>) delegates.get(i);
                    TreeVisitor<?, ExecutionContext> visitor = edit ? delegate.getVisitor(acc.get(i)) : delegate.getScanner(acc.get(i));
                    if (t instanceof SourceFile && visitor.isAcceptable((SourceFile) t, ctx)) {
                        t = visitor.visit(t, ctx);
                    }
                }
                return t;
            }
        };
    }
}
