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
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleFieldDefaults}, which visits every type, since
 * {@code lombok.fieldDefaults.defaultPrivate} and {@code lombok.fieldDefaults.defaultFinal} apply to types without
 * {@code @FieldDefaults} too.
 */
public class HandleFieldDefaults extends LombokHandler {
    private static final String FIELD_DEFAULTS = "lombok.experimental.FieldDefaults";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList(FIELD_DEFAULTS);
    }

    @Override
    public int priority() {
        return -2048;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        // all the work happens in visitType, which sees the annotation too
    }

    @Override
    public boolean visitsTypes() {
        return true;
    }

    @Override
    public void visitType(JCClassDecl type, List<JCTree> ancestors, LombokContext ctx) {
        JCAnnotation fieldDefaults = null;
        boolean levelIsExplicit = false;
        boolean makeFinalIsExplicit = false;
        for (JCAnnotation annotation : type.mods.annotations) {
            String typeName = annotation.annotationType.toString();
            if (!"FieldDefaults".equals(typeName) && !FIELD_DEFAULTS.equals(typeName)) {
                continue;
            }
            if (!ctx.typeMatches(FIELD_DEFAULTS, annotation.annotationType)) {
                continue;
            }
            fieldDefaults = annotation;
            levelIsExplicit = ctx.isExplicit(annotation, "level");
            makeFinalIsExplicit = ctx.isExplicit(annotation, "makeFinal");
            if (!levelIsExplicit && !makeFinalIsExplicit) {
                ctx.addError(annotation, "This does nothing; provide either level or makeFinal or both.");
            }
            if (levelIsExplicit && ctx.accessLevel(annotation, "level", AccessLevel.NONE) == AccessLevel.NONE) {
                ctx.addError(annotation, "AccessLevel.NONE doesn't mean anything here. Pick another value.");
                levelIsExplicit = false;
            }
            break;
        }

        if (fieldDefaults == null && (type.mods.flags & (Flags.INTERFACE | Flags.ANNOTATION)) != 0) {
            return;
        }

        boolean defaultToPrivate = !levelIsExplicit && ctx.getConfig().getBoolean("lombok.fieldDefaults.defaultPrivate", false);
        boolean defaultToFinal = !makeFinalIsExplicit && ctx.getConfig().getBoolean("lombok.fieldDefaults.defaultFinal", false);

        if (!defaultToPrivate && !defaultToFinal && fieldDefaults == null) {
            return;
        }
        if (fieldDefaults == null && !HandleConstructor.isClassOrEnum(type)) {
            return;
        }
        AccessLevel level = fieldDefaults != null && levelIsExplicit ? ctx.accessLevel(fieldDefaults, "level", AccessLevel.NONE) :
                defaultToPrivate ? AccessLevel.PRIVATE : null;
        boolean makeFinal = fieldDefaults != null && makeFinalIsExplicit ?
                ctx.booleanAttribute(fieldDefaults, "makeFinal", false) : defaultToFinal;
        if (fieldDefaults != null && !HandleConstructor.isClassOrEnum(type)) {
            ctx.addError(fieldDefaults, "@FieldDefaults is only supported on a class or an enum.");
            return;
        }

        generateFieldDefaultsForType(ctx, type, level, makeFinal, false);
    }

    /**
     * Lombok's {@code HandleFieldDefaults.generateFieldDefaultsForType}, as {@code @Value} asks for it.
     *
     * @return whether the type is one field defaults apply to
     */
    public static boolean generateFieldDefaultsForType(LombokContext ctx, JCClassDecl type, @Nullable AccessLevel level,
                                                       boolean makeFinal, boolean checkForTypeLevelFieldDefaults) {
        if (checkForTypeLevelFieldDefaults && ctx.hasAnnotation(type.mods, FIELD_DEFAULTS)) {
            // the annotation makes it happen
            return true;
        }
        if (!HandleConstructor.isClassOrEnum(type)) {
            return false;
        }
        for (JCTree def : type.defs) {
            if (!(def instanceof JCVariableDecl)) {
                continue;
            }
            JCVariableDecl field = (JCVariableDecl) def;
            if (field.name.toString().startsWith("$")) {
                continue;
            }
            setFieldDefaultsForField(ctx, field, level, makeFinal);
        }
        return true;
    }

    /**
     * Lombok's {@code HandleFieldDefaults.setFieldDefaultsForField}: gives a field without an access modifier the
     * access level, unless it is {@code @PackagePrivate}, and makes it final, unless it is {@code @NonFinal}. Static
     * fields are left alone.
     */
    public static void setFieldDefaultsForField(LombokContext ctx, JCVariableDecl field, @Nullable AccessLevel level,
                                                boolean makeFinal) {
        if (level != null && level != AccessLevel.NONE) {
            if ((field.mods.flags & (Flags.PUBLIC | Flags.PRIVATE | Flags.PROTECTED)) == 0 &&
                !ctx.hasAnnotation(field.mods, "lombok.experimental.PackagePrivate") &&
                (field.mods.flags & Flags.STATIC) == 0) {
                field.mods.flags |= level.toFlags();
            }
        }
        if (makeFinal && (field.mods.flags & Flags.FINAL) == 0 &&
            !ctx.hasAnnotation(field.mods, "lombok.experimental.NonFinal") &&
            (field.mods.flags & Flags.STATIC) == 0) {
            field.mods.flags |= Flags.FINAL;
        }
    }
}
