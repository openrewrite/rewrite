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

import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;

/**
 * Lombok's {@code onMethod}, {@code onParam} and {@code onConstructor}: annotations that Lombok puts on what it
 * generates.
 */
final class OnX {
    private OnX() {
    }

    /**
     * Lombok's {@code JavacHandlerUtil.unboxAndRemoveAnnotationParameter}: the annotations an {@code onX} argument
     * of the annotation names, in any of its forms: {@code onMethod_=@X}, {@code onMethod_={@X, @Y}},
     * {@code onMethod=@__(@X)} and {@code onMethod=@__({@X, @Y})}.
     * <p>
     * Lombok removes the argument from the annotation, so javac never attributes it. The emulation leaves it, since
     * rewrite prints the source from the tree, and keeps javac from reporting anything on it instead.
     *
     * @param parameterName such as {@code onMethod}
     * @param errorName     how Lombok names the argument in its error, such as {@code @Getter(onMethod}
     * @return the annotations as written in the source, for the handler to copy onto each member it generates
     */
    static List<JCAnnotation> unbox(LombokContext ctx, JCAnnotation ast, String parameterName, String errorName) {
        ListBuffer<JCAnnotation> result = new ListBuffer<>();
        outer:
        for (JCExpression param : ast.args) {
            String nameOfParam = "value";
            JCExpression valueOfParam = null;
            if (param instanceof JCAssign) {
                JCAssign assign = (JCAssign) param;
                if (assign.lhs instanceof JCIdent) {
                    nameOfParam = ((JCIdent) assign.lhs).name.toString();
                }
                valueOfParam = assign.rhs;
            }

            int lastIdx;
            for (lastIdx = nameOfParam.length(); lastIdx > 0; lastIdx--) {
                if (nameOfParam.charAt(lastIdx - 1) != '_') {
                    break;
                }
            }
            boolean allowRaw = lastIdx < nameOfParam.length();
            nameOfParam = nameOfParam.substring(0, lastIdx);
            if (!parameterName.equals(nameOfParam)) {
                continue;
            }

            ctx.removeArgument(ast, param);

            if (valueOfParam instanceof JCAnnotation) {
                String dummyAnnotationName = ((JCAnnotation) valueOfParam).annotationType.toString()
                        .replace("_", "").replace("$", "").replace("x", "").replace("X", "");
                if (!dummyAnnotationName.isEmpty()) {
                    if (allowRaw) {
                        result.append((JCAnnotation) valueOfParam);
                    } else {
                        addError(ctx, ast, errorName);
                    }
                    continue;
                }
                for (JCExpression expr : ((JCAnnotation) valueOfParam).args) {
                    if (expr instanceof JCAssign && ((JCAssign) expr).lhs instanceof JCIdent) {
                        JCIdent id = (JCIdent) ((JCAssign) expr).lhs;
                        if ("value".equals(id.name.toString())) {
                            expr = ((JCAssign) expr).rhs;
                        } else {
                            addError(ctx, ast, errorName);
                        }
                    }

                    if (expr instanceof JCAnnotation) {
                        result.append((JCAnnotation) expr);
                    } else if (expr instanceof JCNewArray) {
                        for (JCExpression expr2 : ((JCNewArray) expr).elems) {
                            if (expr2 instanceof JCAnnotation) {
                                result.append((JCAnnotation) expr2);
                            } else {
                                addError(ctx, ast, errorName);
                                continue outer;
                            }
                        }
                    } else {
                        addError(ctx, ast, errorName);
                        continue outer;
                    }
                }
            } else if (valueOfParam instanceof JCNewArray) {
                JCNewArray arr = (JCNewArray) valueOfParam;
                if (arr.elems.isEmpty()) {
                    // just removed, which is always fine
                } else if (allowRaw) {
                    for (JCExpression jce : arr.elems) {
                        if (jce instanceof JCAnnotation) {
                            result.append((JCAnnotation) jce);
                        } else {
                            addError(ctx, ast, errorName);
                        }
                    }
                } else {
                    addError(ctx, ast, errorName);
                }
            } else {
                addError(ctx, ast, errorName);
            }
        }
        return result.toList();
    }

    private static void addError(LombokContext ctx, JCAnnotation ast, String errorName) {
        // every javac the emulation runs on supports Java 8 or later
        ctx.addError(ast, "The correct format for JDK8+ is " + errorName + "_={@SomeAnnotation, @SomeOtherAnnotation})");
    }
}
