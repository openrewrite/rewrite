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
package org.openrewrite.java.isolated.lombok;

import com.sun.tools.javac.tree.JCTree.JCCompilationUnit;
import com.sun.tools.javac.util.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Where a handler changes a tree of the user's own declaration the way Lombok does, for javac to attribute what
 * Lombok's program holds, such as moving a field's initializer into a method Lombok generates, it records here how
 * to put the tree back. Rewrite's parsers call {@link LombokEmulation#restoreSourceTrees} once javac has attributed
 * the compilation unit and before they map it, since the LST has to print the source as written. The symbols javac
 * made keep what Lombok's trees gave them, and the trees put back keep the types javac attributed them with.
 */
final class SourceTrees {
    private static final Context.Key<SourceTrees> KEY = new Context.Key<>();

    private final Map<JCCompilationUnit, List<Runnable>> restorers = new WeakHashMap<>();

    private SourceTrees() {
    }

    static SourceTrees instance(Context context) {
        SourceTrees trees = context.get(KEY);
        if (trees == null) {
            trees = new SourceTrees();
            context.put(KEY, trees);
        }
        return trees;
    }

    /**
     * Puts the user's trees of this compilation unit back, after javac attributed them where the handler put them.
     */
    static void restoreLater(LombokContext ctx, Runnable restore) {
        instance(ctx.getJavacContext()).restorers
                .computeIfAbsent(ctx.getCompilationUnit(), k -> new ArrayList<>()).add(restore);
    }

    /**
     * Puts back every tree the handlers changed in this compilation unit, last change first.
     */
    static void restore(Context context, JCCompilationUnit cu) {
        SourceTrees trees = context.get(KEY);
        if (trees == null) {
            return;
        }
        List<Runnable> restore = trees.restorers.remove(cu);
        if (restore != null) {
            for (int i = restore.size() - 1; i >= 0; i--) {
                restore.get(i).run();
            }
        }
    }
}
