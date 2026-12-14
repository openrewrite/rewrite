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
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import javax.lang.model.SourceVersion;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleFieldNameConstants}.
 */
public class HandleFieldNameConstants extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.experimental.FieldNameConstants");
    }

    @Override
    public int priority() {
        return 0;
    }

    /**
     * Whether this javac has the {@code TypeEnter} of Java 9 and later, which gives a type Lombok adds its own default
     * constructor.
     */
    private static final boolean JAVAC_ADDS_DEFAULT_CONSTRUCTOR = hasTypeEnter();

    private static boolean hasTypeEnter() {
        try {
            Class.forName("com.sun.tools.javac.comp.TypeEnter", false, TreeMaker.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    private static final String INCLUDE = "lombok.experimental.FieldNameConstants.Include";
    private static final String EXCLUDE = "lombok.experimental.FieldNameConstants.Exclude";

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        JCAnnotation source = node.getAnnotation();
        if (node.isField() || ctx.isExplicit(source, "prefix") || ctx.isExplicit(source, "suffix")) {
            ctx.addError(source, "@FieldNameConstants has been redesigned in lombok v1.18.4; please upgrade your " +
                                 "project dependency on lombok. See https://projectlombok.org/features/experimental/FieldNameConstants " +
                                 "for more information.");
            return;
        }
        if (!(node.getTarget() instanceof JCClassDecl)) {
            return;
        }
        JCClassDecl type = (JCClassDecl) node.getTarget();
        AccessLevel level = ctx.accessLevel(source, "level", AccessLevel.PUBLIC);
        if (level == AccessLevel.NONE) {
            return;
        }
        boolean asEnum = ctx.booleanAttribute(source, "asEnum", false);
        String innerTypeName = ctx.stringAttribute(source, "innerTypeName", "");
        innerTypeName = innerTypeName == null ? "" : innerTypeName.trim();
        if (!innerTypeName.isEmpty() && !SourceVersion.isName(innerTypeName)) {
            ctx.addError(source, "InnerTypeName " + ctx.stringAttribute(source, "innerTypeName", "") +
                                 " is not a valid Java identifier.");
            return;
        }
        if (innerTypeName.isEmpty()) {
            String configured = ctx.getConfig().get("lombok.fieldNameConstants.innerTypeName");
            if (configured != null && !configured.trim().isEmpty()) {
                if (!SourceVersion.isName(configured.trim())) {
                    return;
                }
                innerTypeName = configured.trim();
            }
        }
        if (innerTypeName.isEmpty()) {
            innerTypeName = "Fields";
        }
        boolean uppercase = ctx.getConfig().getBoolean("lombok.fieldNameConstants.uppercase", false);
        boolean onlyExplicit = ctx.booleanAttribute(source, "onlyExplicitlyIncluded", false);

        if (LombokContext.isInterface(type) || LombokContext.isAnnotationType(type)) {
            ctx.addError(source, "@FieldNameConstants is only supported on a class, an enum or a record.");
            return;
        }
        if (!isStaticAllowed(type, node.getParent())) {
            ctx.addError(source, "@FieldNameConstants is not supported on non-static nested classes.");
            return;
        }

        java.util.List<JCVariableDecl> qualified = new ArrayList<>();
        for (JCTree def : type.defs) {
            if (def instanceof JCVariableDecl && qualifies(ctx, (JCVariableDecl) def, onlyExplicit)) {
                qualified.add((JCVariableDecl) def);
            }
        }
        if (!qualified.isEmpty()) {
            createInnerType(ctx, type, source, level, qualified, asEnum, innerTypeName, uppercase);
        }
    }

    private static boolean isStaticAllowed(JCClassDecl type, @Nullable JCTree parent) {
        if ((type.mods.flags & (Flags.INTERFACE | Flags.ENUM)) != 0 || LombokContext.isRecord(type)) {
            return true;
        }
        if (parent == null || parent instanceof JCCompilationUnit) {
            return true;
        }
        if (!(parent instanceof JCClassDecl)) {
            return false;
        }
        if ((((JCClassDecl) parent).mods.flags & (Flags.INTERFACE | Flags.ENUM)) != 0) {
            return true;
        }
        return (type.mods.flags & Flags.STATIC) != 0;
    }

    private static boolean qualifies(LombokContext ctx, JCVariableDecl field, boolean onlyExplicit) {
        if (ctx.hasAnnotation(field.mods, EXCLUDE)) {
            return false;
        }
        if (ctx.hasAnnotation(field.mods, INCLUDE)) {
            return true;
        }
        if (onlyExplicit) {
            return false;
        }
        return !field.name.toString().startsWith("$") && (field.mods.flags & Flags.STATIC) == 0;
    }

    private static void createInnerType(LombokContext ctx, JCClassDecl type, JCAnnotation source, AccessLevel level,
                                        java.util.List<JCVariableDecl> fields, boolean asEnum, String innerTypeName,
                                        boolean uppercase) {
        TreeMaker m = ctx.maker(source);
        Name fieldsName = ctx.toName(innerTypeName);

        JCClassDecl fieldsType = null;
        for (JCTree def : type.defs) {
            if (def instanceof JCClassDecl && ((JCClassDecl) def).name.contentEquals(innerTypeName)) {
                fieldsType = (JCClassDecl) def;
                break;
            }
        }
        boolean userType = fieldsType != null;
        if (fieldsType == null) {
            JCModifiers mods = m.Modifiers(level.toFlags() | (asEnum ? Flags.ENUM : Flags.STATIC | Flags.FINAL));
            fieldsType = ctx.generated(m.ClassDef(mods, fieldsName, List.<JCTypeParameter>nil(), null,
                    List.<JCExpression>nil(), List.<JCTree>nil()), source);
            ctx.injectType(type, fieldsType, source);
            // Lombok adds a private default constructor too. Java 8's javac keeps it, but from Java 9 on javac enters
            // the type Lombok adds only after adding its own default constructor, which is what the type ends up
            // with: javac's, with the access of the type. Leaving it to javac there gives the same.
            if (!JAVAC_ADDS_DEFAULT_CONSTRUCTOR) {
                JCMethodDecl constructor = m.MethodDef(m.Modifiers(Flags.GENERATEDCONSTR | (asEnum ? 0L : Flags.PRIVATE)),
                        ctx.toName("<init>"), null, List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(),
                        List.<JCExpression>nil(), ctx.stubBody(source), null);
                ctx.injectMethod(fieldsType, ctx.generated(constructor, source), source);
            }
        } else {
            long f = fieldsType.mods.flags;
            if (asEnum && (f & Flags.ENUM) == 0) {
                ctx.addError(source, "Existing " + innerTypeName + " must be declared as an 'enum'.");
                return;
            }
            if (!asEnum && (f & Flags.STATIC) == 0) {
                ctx.addError(source, "Existing " + innerTypeName + " must be declared as a 'static class'.");
                return;
            }
            if (asEnum) {
                // Lombok adds enum constants to the user's enum, which rewrite's parser visitor can't take, as it
                // maps every enum constant to the source, so rewrite fails to parse the file when running Lombok.
                // Adding nothing keeps the file parseable, with what refers to the missing constants unresolved.
                return;
            }
            // as for a type Lombok adds, from Java 9 on what the user's type ends up with is javac's default
            // constructor, not Lombok's
            if (!JAVAC_ADDS_DEFAULT_CONSTRUCTOR && ctx.constructorExists(fieldsType) == MemberExists.NOT_EXISTS) {
                JCMethodDecl constructor = m.MethodDef(m.Modifiers(Flags.GENERATEDCONSTR | Flags.PRIVATE),
                        ctx.toName("<init>"), null, List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(),
                        List.<JCExpression>nil(), ctx.stubBody(source), null);
                ctx.injectMethod(fieldsType, ctx.generated(constructor, source), source);
            }
        }

        for (JCVariableDecl field : fields) {
            String fName = field.name.toString();
            if (uppercase) {
                fName = camelCaseToConstant(fName);
            }
            if (ctx.fieldExists(fName, fieldsType) != MemberExists.NOT_EXISTS) {
                continue;
            }
            JCModifiers mods = m.Modifiers(Flags.PUBLIC | Flags.STATIC | Flags.FINAL | (asEnum ? Flags.ENUM : 0L));
            JCExpression constantType;
            JCExpression init;
            if (asEnum) {
                constantType = m.Ident(fieldsName);
                init = m.NewClass(null, List.<JCExpression>nil(), m.Ident(fieldsName), List.<JCExpression>nil(), null);
            } else {
                constantType = ctx.javaLangType(source, "String");
                init = m.Literal(field.name.toString());
            }
            JCVariableDecl constant = ctx.generated(m.VarDef(mods, ctx.toName(fName), constantType, init), source);
            if (userType) {
                // Lombok adds no @lombok.Generated to these, but rewrite's parser visitor needs it to leave them out
                // of the user's type, and fails to parse the file without it.
                ctx.addSuppressWarningsAll(constant.mods, source);
                ctx.addGenerated(constant.mods, source);
                ctx.generated(constant, source);
            }
            injectField(ctx, fieldsType, constant);
        }
    }

    /**
     * Lombok's {@code injectField} with {@code specialEnumHandling}: after the generated fields and the generated
     * default constructor at the start of the type, before anything else, enum constants too.
     */
    private static void injectField(LombokContext ctx, JCClassDecl type, JCVariableDecl field) {
        ListBuffer<JCTree> defs = new ListBuffer<>();
        boolean inserted = false;
        for (JCTree def : type.defs) {
            if (!inserted) {
                boolean skip = (def instanceof JCVariableDecl && ctx.isGenerated(def)) ||
                               (def instanceof JCMethodDecl && (((JCMethodDecl) def).mods.flags & Flags.GENERATEDCONSTR) != 0);
                if (!skip) {
                    defs.append(field);
                    inserted = true;
                }
            }
            defs.append(def);
        }
        if (!inserted) {
            defs.append(field);
        }
        type.defs = defs.toList();
    }

    /**
     * Lombok's {@code HandlerUtil.camelCaseToConstant}.
     */
    static String camelCaseToConstant(String fieldName) {
        if (fieldName.isEmpty()) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        b.append(Character.toUpperCase(fieldName.charAt(0)));
        for (int i = 1; i < fieldName.length(); i++) {
            char c = fieldName.charAt(i);
            if (Character.isUpperCase(c)) {
                b.append('_');
            }
            b.append(Character.toUpperCase(c));
        }
        return b.toString();
    }
}
