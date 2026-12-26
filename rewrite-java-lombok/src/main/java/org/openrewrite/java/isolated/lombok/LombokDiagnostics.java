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

import com.sun.tools.javac.code.Attribute;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.tree.TreeScanner;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.JCDiagnostic;
import com.sun.tools.javac.util.Log;
import com.sun.tools.javac.util.Name;
import com.sun.tools.javac.util.Pair;
import org.jspecify.annotations.Nullable;

import javax.tools.JavaFileObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/**
 * What the emulation tells javac's log: the errors Lombok's handlers report, and the diagnostics javac must not
 * report on what Lombok takes out of the source before javac attributes it.
 * <p>
 * Lombok reports an error through javac's log at the annotation that asked for what it rejects, as
 * {@code JavacAST.printMessage} does, with the message key {@code proc.messager}. It also removes the {@code onX}
 * arguments of its annotations from the tree, so javac never attributes them. The emulation keeps them, since
 * rewrite prints the source from the tree, and instead keeps javac from reporting anything on them: a deferring
 * diagnostic handler, installed before javac compiles anything, holds back each diagnostic positioned within one of
 * those arguments.
 * <p>
 * Javac's log changed between Java 8 and 25: the methods that report an error, and the diagnostic handlers' constructors.
 * This finds them by reflection, since the emulation is compiled against Java 8's javac.
 */
final class LombokDiagnostics {
    private static final Context.Key<LombokDiagnostics> KEY = new Context.Key<>();
    private static final String PROC_MESSAGER = "proc.messager";

    private final Context context;
    private final Log log;

    /**
     * Ranges of positions, as {start, end}, in each file, within which javac reports nothing.
     */
    private final Map<JavaFileObject, List<int[]>> suppressed = new WeakHashMap<>();
    private boolean filterInstalled;
    private Log.@Nullable DeferredDiagnosticHandler filter;

    /**
     * The errors of the compilation unit the handlers work on, which they report once they are done with it.
     */
    private final List<RemovedValue> removedValues = new ArrayList<>();

    private JCTree.@Nullable JCCompilationUnit pendingIn;
    private final List<PendingError> pending = new ArrayList<>();

    private LombokDiagnostics(Context context) {
        this.context = context;
        this.log = Log.instance(context);
    }

    static LombokDiagnostics instance(Context context) {
        LombokDiagnostics instance = context.get(KEY);
        if (instance == null) {
            instance = new LombokDiagnostics(context);
            context.put(KEY, instance);
        }
        return instance;
    }

    /**
     * Installs the handler that holds back what javac reports within the ranges {@link #suppress} names. Call it
     * before javac compiles anything, so that it stays below the handlers javac installs and removes as it goes.
     */
    synchronized void installFilter() {
        if (filterInstalled) {
            return;
        }
        filterInstalled = true;
        try {
            for (Constructor<?> constructor : Log.DeferredDiagnosticHandler.class.getConstructors()) {
                Class<?>[] params = constructor.getParameterTypes();
                // (Log, Filter) on Java 8 to 15, (Log, Predicate) since, where the Log is the outer instance on Java 25
                if (params.length == 2 && params[0].isInstance(log) && params[1].isInterface()) {
                    Object predicate = params[1] == Predicate.class ?
                            (Predicate<JCDiagnostic>) this::isSuppressed :
                            FilterAdapter.create(this);
                    this.filter = (Log.DeferredDiagnosticHandler) constructor.newInstance(log, predicate);
                    return;
                }
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            // without the filter, javac reports on the onX arguments what Lombok's run does not
        }
    }

    /**
     * Lets go of what is held of a compilation unit javac is done with: the values of removed arguments javac never
     * attributed, and the diagnostics the filter held back.
     */
    static void forget(Context context, JCTree.JCCompilationUnit cu) {
        LombokDiagnostics diagnostics = context.get(KEY);
        if (diagnostics != null) {
            diagnostics.forget(cu.sourcefile);
        }
    }

    private synchronized void forget(@Nullable JavaFileObject file) {
        removedValues.removeIf(removed -> removed.file == file);
        if (filter != null) {
            try {
                Object held = filter.getClass().getMethod("getDiagnostics").invoke(filter);
                if (held instanceof java.util.Collection) {
                    ((java.util.Collection<?>) held).clear();
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // the held diagnostics stay
            }
        }
    }

    /**
     * Forgets what was suppressed in a file, as it is parsed again.
     */
    synchronized void reset(@Nullable JavaFileObject file) {
        if (file != null) {
            suppressed.remove(file);
        }
    }

    /**
     * Keeps javac from reporting anything on an argument of an annotation, which Lombok would have removed from the
     * source, and takes its value out of what javac makes of the annotation once javac attributed it.
     */
    synchronized void removeArgument(@Nullable JavaFileObject file, JCTree.JCAnnotation annotation,
                                     JCTree.JCExpression argument) {
        if (file != null) {
            suppressed.computeIfAbsent(file, f -> new ArrayList<>()).add(range(argument));
        }
        if (argument instanceof JCTree.JCAssign && ((JCTree.JCAssign) argument).lhs instanceof JCTree.JCIdent) {
            removedValues.add(new RemovedValue(file, annotation, ((JCTree.JCIdent) ((JCTree.JCAssign) argument).lhs).name));
        }
    }

    /**
     * Takes the values of the removed arguments out of the annotations javac has attributed by now. Lombok's
     * annotations keep source retention, yet javac records them, with their values, on what they annotate.
     */
    synchronized void removeAttributedValues() {
        Iterator<RemovedValue> it = removedValues.iterator();
        while (it.hasNext()) {
            RemovedValue removed = it.next();
            Attribute.Compound attribute = removed.annotation.attribute;
            if (attribute == null) {
                continue;
            }
            it.remove();
            // javac's lists are immutable by convention only: unlink each pair of the argument
            com.sun.tools.javac.util.List<Pair<Symbol.MethodSymbol, Attribute>> values = attribute.values;
            while (values.nonEmpty()) {
                if (values.head.fst.name == removed.name) {
                    com.sun.tools.javac.util.List<Pair<Symbol.MethodSymbol, Attribute>> next = values.tail;
                    values.head = next.head;
                    // the list's end has no tail, so this node becomes its end when the pair was the last
                    values.tail = next.tail;
                } else {
                    values = values.tail;
                }
            }
        }
    }

    /**
     * The positions a tree spans, as {start, end}, the end being the last position of any tree within it, since
     * javac records where trees end only when asked to.
     */
    private static int[] range(JCTree tree) {
        int[] range = {TreeInfo.getStartPos(tree), tree.pos};
        new TreeScanner() {
            @Override
            public void scan(@Nullable JCTree t) {
                if (t != null) {
                    // empty modifiers have no position
                    int start = TreeInfo.getStartPos(t);
                    if (start >= 0) {
                        range[0] = range[0] < 0 ? start : Math.min(range[0], start);
                    }
                    range[1] = Math.max(range[1], t.pos);
                }
                super.scan(t);
            }
        }.scan(tree);
        return range;
    }

    private static final class RemovedValue {
        final @Nullable JavaFileObject file;
        final JCTree.JCAnnotation annotation;
        final Name name;

        RemovedValue(@Nullable JavaFileObject file, JCTree.JCAnnotation annotation, Name name) {
            this.file = file;
            this.annotation = annotation;
            this.name = name;
        }
    }

    private static final class PendingError {
        final JCTree tree;
        final String message;

        PendingError(JCTree tree, String message) {
            this.tree = tree;
            this.message = message;
        }
    }

    private synchronized boolean isSuppressed(JCDiagnostic diagnostic) {
        JavaFileObject file = diagnostic.getSource();
        List<int[]> ranges = file == null ? null : suppressed.get(file);
        if (ranges == null) {
            return false;
        }
        long pos = diagnostic.getPosition();
        for (int[] range : ranges) {
            if (pos >= range[0] && pos <= range[1]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Holds back the errors reported on the compilation unit until {@link #reportPending()}.
     */
    void holdErrors(JCTree.JCCompilationUnit cu) {
        pendingIn = cu;
        pending.clear();
    }

    /**
     * Reports the errors held back since {@link #holdErrors}.
     */
    void reportPending() {
        JCTree.JCCompilationUnit cu = pendingIn;
        pendingIn = null;
        if (cu != null) {
            for (PendingError error : pending) {
                report(cu, error.tree, error.message);
            }
        }
        pending.clear();
    }

    /**
     * Reports an error at a tree of the compilation unit, as Lombok's {@code JavacNode.addError} does. Lombok's
     * errors are deferred while its handlers run, and each takes back the errors reported before it within the tree
     * it is reported on, so of two errors on one annotation only the second is reported. The emulation holds its
     * errors back while the handlers work on the compilation unit to do the same.
     */
    void error(JCTree.JCCompilationUnit cu, JCTree tree, String message) {
        if (pendingIn != cu) {
            report(cu, tree, message);
            return;
        }
        int[] range = range(tree);
        pending.removeIf(error -> {
            int here = TreeInfo.getStartPos(error.tree);
            return here >= range[0] && here <= range[1];
        });
        pending.add(new PendingError(tree, message));
    }

    private void report(JCTree.JCCompilationUnit cu, JCTree tree, String message) {
        JavaFileObject previous = cu.sourcefile == null ? null : log.useSource(cu.sourcefile);
        try {
            if (Java9Plus.ERROR != null) {
                Java9Plus.error(context, log, tree, message);
            } else {
                errorJava8(tree, message);
            }
        } finally {
            if (cu.sourcefile != null) {
                log.useSource(previous);
            }
        }
    }

    private void errorJava8(JCTree tree, String message) {
        boolean previous = log.multipleErrors;
        log.multipleErrors = true;
        try {
            log.error(tree.pos(), PROC_MESSAGER, message);
        } finally {
            log.multipleErrors = previous;
        }
    }

    /**
     * Javac's log on Java 9 and later, where a diagnostic is made from a key object first.
     */
    private static final class Java9Plus {
        static final @Nullable Method ERROR_KEY;
        static final @Nullable Method ERROR;
        static final @Nullable Method ERROR_WITH_FLAG;
        static final @Nullable Object MULTIPLE;

        static {
            Method errorKey = null;
            Method error = null;
            Method errorWithFlag = null;
            Object multiple = null;
            try {
                Class<?> errorClass = Class.forName("com.sun.tools.javac.util.JCDiagnostic$Error");
                errorKey = JCDiagnostic.Factory.class.getMethod("errorKey", String.class, Object[].class);
                error = Log.class.getMethod("error", JCDiagnostic.DiagnosticPosition.class, errorClass);
                errorWithFlag = Log.class.getMethod("error", JCDiagnostic.DiagnosticFlag.class,
                        JCDiagnostic.DiagnosticPosition.class, errorClass);
                for (JCDiagnostic.DiagnosticFlag flag : JCDiagnostic.DiagnosticFlag.values()) {
                    // gone in later versions, where javac reports one error per position
                    if ("MULTIPLE".equals(flag.name())) {
                        multiple = flag;
                    }
                }
            } catch (ClassNotFoundException | NoSuchMethodException e) {
                errorKey = null;
                error = null;
                errorWithFlag = null;
            }
            ERROR_KEY = errorKey;
            ERROR = error;
            ERROR_WITH_FLAG = errorWithFlag;
            MULTIPLE = multiple;
        }

        static void error(Context context, Log log, JCTree tree, String message) {
            try {
                Object key = ERROR_KEY.invoke(JCDiagnostic.Factory.instance(context), PROC_MESSAGER, new Object[]{message});
                if (MULTIPLE != null) {
                    ERROR_WITH_FLAG.invoke(log, MULTIPLE, tree.pos(), key);
                } else {
                    ERROR.invoke(log, tree.pos(), key);
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot report " + message, e);
            }
        }
    }

    /**
     * Javac's own {@code Filter} interface, which the deferring handler took before Java 16. Loaded only there.
     */
    private static final class FilterAdapter implements com.sun.tools.javac.util.Filter<JCDiagnostic> {
        private final LombokDiagnostics diagnostics;

        private FilterAdapter(LombokDiagnostics diagnostics) {
            this.diagnostics = diagnostics;
        }

        static Object create(LombokDiagnostics diagnostics) {
            return new FilterAdapter(diagnostics);
        }

        @Override
        public boolean accepts(JCDiagnostic diagnostic) {
            return diagnostics.isSuppressed(diagnostic);
        }
    }
}
