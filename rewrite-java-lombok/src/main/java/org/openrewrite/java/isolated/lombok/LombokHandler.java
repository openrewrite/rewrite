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

import com.sun.tools.javac.tree.JCTree;

import java.util.Collection;
import java.util.List;

/**
 * Adds what Lombok generates for one or more of its annotations, the way the Lombok javac handler of the same name
 * does, but before javac enters the compilation unit. A handler only adds declarations, and changes flags where Lombok
 * does, since rewrite's parser visitor leaves out what is marked {@code @lombok.Generated} and keeps nothing of a
 * generated body.
 * <p>
 * Handlers run in the order of their {@link #priority()}, as Lombok's {@code @HandlerPriority} orders its handlers,
 * and in the order of their annotations in the source within one priority.
 */
public abstract class LombokHandler {

    /**
     * The fully qualified names of the annotations this handler handles, such as {@code lombok.Getter}. A nested
     * annotation is named with dots, such as {@code lombok.Builder.Default}.
     */
    public abstract Collection<String> annotations();

    /**
     * Lombok's {@code @HandlerPriority} of the handler this one emulates. Lower runs first.
     */
    public int priority() {
        return 0;
    }

    public abstract void handle(AnnotationNode node, LombokContext ctx);

    /**
     * Whether this handler, like Lombok's {@code JavacASTVisitor} handlers such as {@code HandleFieldDefaults}, looks
     * at every type, annotated or not, through {@link #visitType}.
     */
    public boolean visitsTypes() {
        return false;
    }

    /**
     * Called once for every type of the compilation unit when {@link #visitsTypes()}, at this handler's priority.
     *
     * @param ancestors the trees that enclose the type, the compilation unit first
     */
    public void visitType(JCTree.JCClassDecl type, List<JCTree> ancestors, LombokContext ctx) {
    }
}
