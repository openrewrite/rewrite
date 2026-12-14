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

import com.sun.tools.javac.code.Symbol.ClassSymbol;
import com.sun.tools.javac.comp.Annotate;
import com.sun.tools.javac.comp.AttrContext;
import com.sun.tools.javac.comp.Enter;
import com.sun.tools.javac.comp.Env;
import com.sun.tools.javac.comp.MemberEnter;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.JCClassDecl;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.Log;
import org.jspecify.annotations.Nullable;

import javax.tools.JavaFileObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The second pass, for what needs types: once javac has entered a compilation unit, and so its classes and their
 * members have symbols, it runs the work the parse-time handlers left for it, such as {@code @Delegate}'s.
 * <p>
 * Javac fires {@code ENTER} when it has entered a file it read from the sourcepath on its own, but rewrite's parsers
 * enter the files they were given with {@link Enter#main} directly, which fires nothing. So the pending work also runs
 * when javac starts to attribute the first class, before any code can look for what the work adds. A file entered
 * while javac is still entering another one waits until the outermost one is entered, since its classes may not be
 * complete yet.
 */
final class TypedPass {
    private static final Context.Key<TypedPass> KEY = new Context.Key<>();

    private static final @Nullable Field ENTER_UNCOMPLETED = field(Enter.class, "uncompleted");
    private static final @Nullable Method MEMBER_ENTER = method(MemberEnter.class, "memberEnter", JCTree.class, Env.class);
    private static final @Nullable Method BLOCK_ANNOTATIONS = method(Annotate.class, "blockAnnotations", "enterStart");
    private static final @Nullable Method UNBLOCK_ANNOTATIONS = method(Annotate.class, "unblockAnnotations", "enterDone");

    private final Context context;
    private final Deque<Work> pending = new ArrayDeque<>();
    private boolean analyzing;

    private TypedPass(Context context) {
        this.context = context;
    }

    static TypedPass instance(Context context) {
        TypedPass pass = context.get(KEY);
        if (pass == null) {
            pass = new TypedPass(context);
            context.put(KEY, pass);
        }
        return pass;
    }

    /**
     * Work for once javac has entered the compilation unit it belongs to.
     */
    interface Task {
        void run(TypedPass pass) throws Exception;
    }

    void schedule(LombokHandler handler, LombokContext ctx, Task task) {
        pending.add(new Work(handler, ctx, task));
    }

    /**
     * Drops the work of a compilation unit javac is done with without having attributed it, so that it neither holds on
     * to the tree nor runs in a later compilation.
     */
    static void forget(Context context, JCTree.JCCompilationUnit cu) {
        TypedPass pass = context.get(KEY);
        if (pass != null) {
            pass.pending.removeIf(work -> work.ctx.getCompilationUnit() == cu);
        }
    }

    Context getContext() {
        return context;
    }

    /**
     * Javac has entered a compilation unit.
     */
    void entered() {
        if (pending.isEmpty() || enterInProgress()) {
            return;
        }
        runPending();
    }

    /**
     * Javac is about to attribute a class.
     */
    void attributing() {
        analyzing = true;
        if (!pending.isEmpty()) {
            runPending();
        }
    }

    private boolean enterInProgress() {
        if (ENTER_UNCOMPLETED == null) {
            return !analyzing;
        }
        try {
            return ENTER_UNCOMPLETED.get(Enter.instance(context)) != null;
        } catch (Exception e) {
            return !analyzing;
        }
    }

    private void runPending() {
        Log log = Log.instance(context);
        Work work;
        while ((work = pending.poll()) != null) {
            JavaFileObject prev = log.useSource(work.ctx.getCompilationUnit().sourcefile);
            try {
                work.task.run(this);
            } catch (Throwable t) {
                LombokEmulation.reportFailure(work.ctx.getCompilationUnit(), work.handler.getClass().getSimpleName(), t);
            } finally {
                log.useSource(prev);
            }
        }
    }

    /**
     * The environment of a class, once it is complete, or {@code null} for a class javac has not entered, such as a
     * local one.
     */
    @Nullable Env<AttrContext> classEnv(JCClassDecl type) {
        ClassSymbol sym = type.sym;
        if (sym == null) {
            return null;
        }
        sym.complete();
        return Enter.instance(context).getEnv(sym);
    }

    /**
     * Enters a member added to a class that is complete already, as Lombok's {@code EnterReflect.memberEnter} does.
     */
    void memberEnter(JCTree member, Env<AttrContext> classEnv) throws Exception {
        if (MEMBER_ENTER == null || BLOCK_ANNOTATIONS == null || UNBLOCK_ANNOTATIONS == null) {
            throw new IllegalStateException("This javac has no MemberEnter.memberEnter or Annotate.blockAnnotations");
        }
        Annotate annotate = Annotate.instance(context);
        BLOCK_ANNOTATIONS.invoke(annotate);
        try {
            MEMBER_ENTER.invoke(MemberEnter.instance(context), member, classEnv);
        } finally {
            UNBLOCK_ANNOTATIONS.invoke(annotate);
        }
    }

    private static @Nullable Field field(Class<?> type, String name) {
        try {
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    private static @Nullable Method method(Class<?> type, String name, Class<?>... params) {
        try {
            Method m = type.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    private static @Nullable Method method(Class<?> type, String name, String orElse) {
        Method m = method(type, name);
        return m == null ? method(type, orElse) : m;
    }

    private static final class Work {
        final LombokHandler handler;
        final LombokContext ctx;
        final Task task;

        Work(LombokHandler handler, LombokContext ctx, Task task) {
            this.handler = handler;
            this.ctx = ctx;
            this.task = task;
        }
    }
}
