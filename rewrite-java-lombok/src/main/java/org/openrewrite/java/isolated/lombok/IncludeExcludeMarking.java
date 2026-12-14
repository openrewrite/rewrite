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
import com.sun.tools.javac.tree.JCTree.*;
import org.jspecify.annotations.Nullable;

/**
 * The errors of Lombok's {@code InclusionExclusionUtils.handleIncludeExcludeMarking}, which picks the members
 * {@code @ToString} and {@code @EqualsAndHashCode} take. Which members they take changes only the bodies of what
 * they generate, which rewrite does not keep, so only the errors are emulated.
 */
final class IncludeExcludeMarking {
    private IncludeExcludeMarking() {
    }

    /**
     * Reports what Lombok reports on the members of the type and on the annotation.
     *
     * @param annotation             the annotation on the type, or {@code null} when {@code @Data} or {@code @Value}
     *                               asks for the methods
     * @param name                   the annotation's simple name, such as {@code ToString}
     * @param onlyExplicitlyIncluded whether only the members marked to be included count
     * @return {@code false} where Lombok rejects the annotation's old-style {@code exclude} or {@code of}, which then
     * generates nothing
     */
    static boolean check(LombokContext ctx, JCClassDecl type, @Nullable JCAnnotation annotation, String name,
                         boolean onlyExplicitlyIncluded) {
        String include = "lombok." + name + ".Include";
        String exclude = "lombok." + name + ".Exclude";
        boolean memberAnnotationMode = onlyExplicitlyIncluded;
        // the old-style exclusions, which Lombok ignores when the annotation also names old-style inclusions
        java.util.List<String> oldExcludes = annotation != null && ctx.isExplicit(annotation, "exclude") &&
                                             !ctx.isExplicit(annotation, "of") ?
                ctx.stringArrayAttribute(annotation, "exclude") : java.util.Collections.<String>emptyList();
        for (JCTree def : type.defs) {
            JCModifiers mods = def instanceof JCVariableDecl ? ((JCVariableDecl) def).mods :
                    def instanceof JCMethodDecl ? ((JCMethodDecl) def).mods : null;
            if (mods == null || ctx.isGenerated(def)) {
                continue;
            }
            boolean markExclude = def instanceof JCVariableDecl && ctx.hasAnnotation(mods, exclude);
            boolean markInclude = ctx.hasAnnotation(mods, include);
            if (markExclude || markInclude) {
                memberAnnotationMode = true;
            }
            if (markInclude && markExclude) {
                ctx.addError(def, "@" + name + ".Exclude and @" + name + ".Include are mutually exclusive; the " +
                                  "@Include annotation will be ignored");
                markInclude = false;
            }
            if (markExclude) {
                continue;
            }
            String memberName = def instanceof JCVariableDecl ? ((JCVariableDecl) def).name.toString() :
                    ((JCMethodDecl) def).name.toString();
            if (oldExcludes.contains(memberName)) {
                continue;
            }
            if (markInclude && def instanceof JCMethodDecl && !((JCMethodDecl) def).params.isEmpty()) {
                ctx.addError(def, "Methods included with @" + name + ".Include must have no arguments; it will " +
                                  "not be included");
            }
        }
        if (annotation != null && memberAnnotationMode &&
            (ctx.isExplicit(annotation, "exclude") || ctx.isExplicit(annotation, "of"))) {
            ctx.addError(annotation, "The old-style 'exclude/of' parameter cannot be used together with the new-style " +
                                     "@Include / @Exclude annotations.");
            return false;
        }
        return true;
    }
}
