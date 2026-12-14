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

import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.util.List;

import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleValue}: a final class of private final fields, unless
 * {@code @NonFinal} or {@code @PackagePrivate} say otherwise, with getters, an all-args constructor, {@code equals},
 * {@code hashCode} and {@code toString}.
 */
public class HandleValue extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.Value", "lombok.experimental.Value");
    }

    @Override
    public int priority() {
        return -512;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        if (!(node.getTarget() instanceof JCClassDecl)) {
            return;
        }
        JCClassDecl type = (JCClassDecl) node.getTarget();
        JCAnnotation source = node.getAnnotation();
        if (!LombokContext.isClass(type)) {
            ctx.addError(source, "@Value is only supported on a class.");
            return;
        }
        String staticConstructor = ctx.stringAttribute(source, "staticConstructor", "");
        if (!ctx.hasAnnotation(type.mods, "lombok.experimental.NonFinal")) {
            type.mods.flags |= Flags.FINAL;
        }
        HandleFieldDefaults.generateFieldDefaultsForType(ctx, type, AccessLevel.PRIVATE, true, true);
        HandleConstructor.generateAllArgsConstructor(ctx, type, source, AccessLevel.PUBLIC, staticConstructor,
                HandleConstructor.SkipIfConstructorExists.YES);
        HandleConstructor.generateExtraNoArgsConstructor(ctx, type, source);
        HandleGetter.generateGetterForType(ctx, type, source, AccessLevel.PUBLIC, true, List.<JCAnnotation>nil());
        HandleEqualsAndHashCode.generateEqualsAndHashCodeForType(ctx, type, source);
        HandleToString.generateToStringForType(ctx, type, source);
    }
}
