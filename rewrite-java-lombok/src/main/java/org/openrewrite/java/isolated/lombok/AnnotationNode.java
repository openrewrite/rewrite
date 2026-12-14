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
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * A Lombok annotation in the source, with the declaration it annotates.
 */
public final class AnnotationNode {
    private final JCTree.JCAnnotation annotation;
    private final String fqn;
    private final JCTree target;
    private final List<JCTree> ancestors;

    AnnotationNode(JCTree.JCAnnotation annotation, String fqn, JCTree target, List<JCTree> ancestors) {
        this.annotation = annotation;
        this.fqn = fqn;
        this.target = target;
        this.ancestors = ancestors;
    }

    public JCTree.JCAnnotation getAnnotation() {
        return annotation;
    }

    /**
     * The annotation's fully qualified name, such as {@code lombok.Getter} or {@code lombok.Builder.Default}.
     */
    public String getFqn() {
        return fqn;
    }

    /**
     * What the annotation annotates: a {@link JCTree.JCClassDecl}, {@link JCTree.JCVariableDecl} (a field, a
     * parameter or a local variable) or {@link JCTree.JCMethodDecl}.
     */
    public JCTree getTarget() {
        return target;
    }

    /**
     * The trees that enclose the target, the compilation unit first and the target's direct parent last.
     */
    public List<JCTree> getAncestors() {
        return ancestors;
    }

    /**
     * The type the target is, or else the nearest type that encloses it.
     */
    public JCTree.JCClassDecl getType() {
        if (target instanceof JCTree.JCClassDecl) {
            return (JCTree.JCClassDecl) target;
        }
        JCTree.JCClassDecl type = getEnclosingType();
        if (type == null) {
            throw new IllegalStateException("Annotation " + fqn + " is not inside a type");
        }
        return type;
    }

    /**
     * The nearest type that encloses the target, not counting the target itself.
     */
    public JCTree.@Nullable JCClassDecl getEnclosingType() {
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            if (ancestors.get(i) instanceof JCTree.JCClassDecl) {
                return (JCTree.JCClassDecl) ancestors.get(i);
            }
        }
        return null;
    }

    /**
     * The target's direct parent, such as the method a parameter belongs to.
     */
    public @Nullable JCTree getParent() {
        return ancestors.isEmpty() ? null : ancestors.get(ancestors.size() - 1);
    }

    /**
     * Whether the target is a field of a type, rather than a parameter or a local variable.
     */
    public boolean isField() {
        return target instanceof JCTree.JCVariableDecl && getParent() instanceof JCTree.JCClassDecl;
    }
}
