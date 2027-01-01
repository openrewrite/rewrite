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

import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.tools.javac.api.MultiTaskListener;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.util.Context;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Collection;
import java.util.function.BiConsumer;

/**
 * Rewrite's own implementation of what Lombok generates. The parsers register it whenever Lombok is on the classpath,
 * rather than running Lombok as an annotation processor.
 * <p>
 * An annotation processor runs only on the files javac was asked to compile, so a file javac reads on its own, from
 * the sourcepath, would get nothing from Lombok. This instead adds what Lombok would generate to
 * every compilation unit as soon as javac has parsed it, and before javac enters it, so a file javac reads from the
 * sourcepath gets the same members as one it was asked to compile. It works on the syntax tree alone, the way
 * Lombok's handlers mostly do, and adds declarations with stub bodies, since rewrite keeps nothing of what Lombok
 * generates but its types.
 * <p>
 * What needs types, {@code @Delegate}, it does in a second pass, once javac has entered the compilation unit (see
 * {@link TypedPass}). What it does not do: {@code @ExtensionMethod}, and on javac 8, which cannot infer a local's
 * type, {@code val} and {@code var}.
 */
public final class LombokEmulation {
    private static volatile BiConsumer<JCTree.JCCompilationUnit, Throwable> failureListener = (cu, t) -> {
    };

    private LombokEmulation() {
    }

    /**
     * Emulates Lombok on every compilation unit the compiler of this context parses from now on, when Lombok is on the
     * classpath.
     */
    public static void register(Context context, @Nullable Collection<Path> classpath) {
        if (classpath != null && classpath.stream().anyMatch(it -> it.toString().contains("lombok"))) {
            register(context);
        }
    }

    /**
     * Emulates Lombok on every compilation unit the compiler of this context parses from now on.
     */
    public static void register(Context context) {
        LombokDiagnostics diagnostics = LombokDiagnostics.instance(context);
        diagnostics.installFilter();
        LombokTransformer transformer = new LombokTransformer(context);
        TypedPass typedPass = TypedPass.instance(context);
        MultiTaskListener.instance(context).add(new TaskListener() {
            @Override
            public void started(TaskEvent e) {
                if (e.getKind() == TaskEvent.Kind.ANALYZE) {
                    // for an annotation javac attributed only as it attributes a class
                    diagnostics.removeAttributedValues();
                    typedPass.attributing();
                }
            }

            @Override
            public void finished(TaskEvent e) {
                if (e.getKind() == TaskEvent.Kind.PARSE && e.getCompilationUnit() instanceof JCTree.JCCompilationUnit) {
                    transformer.transform((JCTree.JCCompilationUnit) e.getCompilationUnit());
                } else if (e.getKind() == TaskEvent.Kind.ENTER) {
                    diagnostics.removeAttributedValues();
                    typedPass.entered();
                }
            }
        });
    }

    /**
     * Puts back the trees of the user's own declarations that the handlers changed for javac, the way Lombok changes
     * them, such as a {@code @Builder.Default} field's initializer, which Lombok moves into {@code $default$x()}.
     * A parser calls it once javac has attributed the compilation unit, and before it maps it, so that the LST holds
     * the source as written with the types javac gave it. It also lets go of what the emulation still holds of the
     * compilation unit, such as work javac never got to because it did not attribute it. It does nothing for a context
     * without the emulation.
     */
    public static void restoreSourceTrees(Context context, JCTree.JCCompilationUnit cu) {
        SourceTrees.restore(context, cu);
        TypedPass.forget(context, cu);
        LombokDiagnostics.forget(context, cu);
    }

    /**
     * Receives each failure of a handler, for tests. A failing handler leaves the file without what it generates.
     */
    public static void onFailure(BiConsumer<JCTree.JCCompilationUnit, Throwable> listener) {
        failureListener = listener;
    }

    static void reportFailure(JCTree.JCCompilationUnit cu, String handler, Throwable t) {
        failureListener.accept(cu, new IllegalStateException(handler + " failed on " +
                                                             (cu.sourcefile == null ? "?" : cu.sourcefile.getName()), t));
    }
}
