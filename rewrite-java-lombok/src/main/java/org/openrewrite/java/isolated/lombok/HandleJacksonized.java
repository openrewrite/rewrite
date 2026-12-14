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
import com.sun.tools.javac.tree.TreeScanner;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleJacksonized}, which runs after the builders and before the
 * accessors. It adds {@code @JsonDeserialize(builder = X.XBuilder.class)} to the type, the type's Jackson annotations
 * that Lombok copies and {@code @JsonPOJOBuilder(withPrefix = ..., buildMethodName = ...)} to the builder class,
 * generated or the user's own, and makes a {@code @SuperBuilder}'s {@code BuilderImpl} package-private. With fluent
 * {@code @Accessors} it adds {@code @JsonProperty} or {@code @JsonIgnore} to each field, which the accessors then copy.
 * {@code lombok.jacksonized.jacksonVersion} says whether the annotations are Jackson 2's, Jackson 3's or both; without
 * it they are Jackson 2's, as with Lombok.
 * <p>
 * Javac sees the annotations on the user's own declarations as Lombok leaves them, so that their symbols carry them,
 * and rewrite's parser gets the declarations' own annotations back before it maps the compilation unit (see
 * {@link SourceTrees}).
 */
public class HandleJacksonized extends LombokHandler {
    private static final String JSON_DESERIALIZE2 = "com.fasterxml.jackson.databind.annotation.JsonDeserialize";
    private static final String JSON_DESERIALIZE3 = "tools.jackson.databind.annotation.JsonDeserialize";
    private static final String JSON_POJO_BUILDER2 = "com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder";
    private static final String JSON_POJO_BUILDER3 = "tools.jackson.databind.annotation.JsonPOJOBuilder";
    private static final String JSON_PROPERTY2 = "com.fasterxml.jackson.annotation.JsonProperty";
    private static final String JSON_IGNORE2 = "com.fasterxml.jackson.annotation.JsonIgnore";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.extern.jackson.Jacksonized");
    }

    @Override
    public int priority() {
        return -512;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        JCAnnotation source = node.getAnnotation();
        JCTree annotated = node.getTarget();
        JCModifiers annotatedMods;
        JCClassDecl td;
        if (annotated instanceof JCClassDecl) {
            td = (JCClassDecl) annotated;
            annotatedMods = td.mods;
        } else if (annotated instanceof JCMethodDecl && node.getParent() instanceof JCClassDecl) {
            // @Jacksonized on a constructor or a static factory method
            td = (JCClassDecl) node.getParent();
            annotatedMods = ((JCMethodDecl) annotated).mods;
        } else {
            return;
        }
        JCAnnotation builder = ctx.findAnnotation(annotatedMods, "lombok.Builder");
        JCAnnotation superBuilder = ctx.findAnnotation(annotatedMods, "lombok.experimental.SuperBuilder");
        JCAnnotation accessors = ctx.findAnnotation(annotatedMods, "lombok.experimental.Accessors");
        if (builder == null && superBuilder == null && accessors == null) {
            // "@Jacksonized requires @Builder, @SuperBuilder, or @Accessors for it to mean anything."
            return;
        }
        if (builder != null || superBuilder != null) {
            handleBuilder(ctx, node, annotated, td, builder, superBuilder);
        }
        if (accessors != null && ctx.booleanAttribute(accessors, "fluent", false)) {
            handleFluentAccessors(ctx, source, td);
        }
    }

    /**
     * Lombok's {@code handleJacksonizedAccessors}: {@code @JsonProperty("x")} on every field, or {@code @JsonIgnore}
     * on a transient one, unless it has either already.
     */
    private static void handleFluentAccessors(LombokContext ctx, JCAnnotation source, JCClassDecl td) {
        TreeMaker m = ctx.maker(source);
        for (JCVariableDecl field : ctx.fields(td)) {
            if (ctx.hasAnnotation(field.mods, JSON_PROPERTY2) || ctx.hasAnnotation(field.mods, JSON_IGNORE2)) {
                continue;
            }
            JCAnnotation annotation = (field.mods.flags & Flags.TRANSIENT) != 0 ?
                    m.Annotation(ctx.typeRef(source, JSON_IGNORE2), List.<JCExpression>nil()) :
                    m.Annotation(ctx.typeRef(source, JSON_PROPERTY2),
                            List.<JCExpression>of(m.Literal(field.name.toString())));
            addAnnotations(ctx, field.mods, List.of(ctx.generated(annotation, source)));
        }
    }

    private static void handleBuilder(LombokContext ctx, AnnotationNode node, JCTree annotated, JCClassDecl td,
                                      @Nullable JCAnnotation builder, @Nullable JCAnnotation superBuilder) {
        JCAnnotation source = node.getAnnotation();
        if (builder != null && superBuilder != null) {
            // "@Jacksonized cannot process both @Builder and @SuperBuilder on the same class."
            return;
        }
        if ((td.mods.flags & Flags.ABSTRACT) != 0) {
            // "Builders on abstract classes cannot be @Jacksonized (the builder would never be used)."
            return;
        }
        JCAnnotation builderAnnotation = builder != null ? builder : superBuilder;
        String setPrefix = ctx.stringAttribute(builderAnnotation, "setterPrefix", "");
        String buildMethodName = ctx.stringAttribute(builderAnnotation, "buildMethodName", "build");

        String builderClassName = builderClassName(ctx, annotated, td, builder);
        if (builderClassName == null) {
            return;
        }
        JCClassDecl builderClass = null;
        for (JCTree member : td.defs) {
            if (member instanceof JCClassDecl && ((JCClassDecl) member).name.contentEquals(builderClassName)) {
                builderClass = (JCClassDecl) member;
                break;
            }
        }
        if (builderClass == null) {
            // "Could not find @(Super)Builder's generated builder class for @Jacksonized processing. ..."
            return;
        }

        java.util.List<String> versions = ctx.getConfig().getList("lombok.jacksonized.jacksonVersion");
        boolean two = versions.contains("2");
        boolean three = versions.contains("3");
        if (!two && !three) {
            // Lombok warns that the version is ambiguous and generates Jackson 2's annotations
            two = true;
        }

        if (ctx.hasAnnotation(td.mods, JSON_DESERIALIZE2) || ctx.hasAnnotation(td.mods, JSON_DESERIALIZE3)) {
            // "@JsonDeserialize already exists on class. Either delete @JsonDeserialize, or remove @Jacksonized ..."
            return;
        }

        // @JsonDeserialize(builder = X.XBuilder.class) on the type
        java.util.List<JCTree> builderAncestors = new ArrayList<>(TypeHandlerSupport.ancestors(ctx, td));
        builderAncestors.add(td);
        ListBuffer<JCAnnotation> onType = new ListBuffer<>();
        for (String type : two && three ? Arrays.asList(JSON_DESERIALIZE2, JSON_DESERIALIZE3) :
                Arrays.asList(two ? JSON_DESERIALIZE2 : JSON_DESERIALIZE3)) {
            TreeMaker m = ctx.maker(source);
            JCExpression builderRef = TypeHandlerSupport.namePlusTypeParams(ctx, source, builderClass, builderAncestors,
                    List.<JCTypeParameter>nil());
            JCExpression assign = m.Assign(m.Ident(ctx.toName("builder")), m.Select(builderRef, ctx.toName("class")));
            onType.append(ctx.generated(m.Annotation(ctx.typeRef(source, type), List.of(assign)), source));
        }
        addAnnotations(ctx, td.mods, onType.toList());

        // the type's Jackson annotations Lombok copies, and @JsonPOJOBuilder, on the builder class
        ListBuffer<JCAnnotation> onBuilder = new ListBuffer<>();
        for (JCAnnotation annotation : td.mods.annotations) {
            for (String copyable : LombokAnnotationLists.JACKSON_COPY_TO_BUILDER_ANNOTATIONS) {
                if (ctx.typeMatches(copyable, annotation.annotationType)) {
                    onBuilder.append(ctx.copy(source, annotation));
                    break;
                }
            }
        }
        for (String type : two && three ? Arrays.asList(JSON_POJO_BUILDER2, JSON_POJO_BUILDER3) :
                Arrays.asList(two ? JSON_POJO_BUILDER2 : JSON_POJO_BUILDER3)) {
            // Lombok puts it at the annotated declaration
            TreeMaker m = ctx.maker(annotated);
            JCExpression withPrefix = m.Assign(m.Ident(ctx.toName("withPrefix")), m.Literal(setPrefix));
            JCExpression buildMethod = m.Assign(m.Ident(ctx.toName("buildMethodName")), m.Literal(buildMethodName));
            onBuilder.append(atPosition(ctx.generated(m.Annotation(ctx.typeRef(annotated, type),
                    List.of(withPrefix, buildMethod)), annotated), annotated.pos));
        }
        addAnnotations(ctx, builderClass.mods, onBuilder.toList());

        if (superBuilder != null) {
            // a @SuperBuilder's BuilderImpl is package-private, for Jackson to make it
            JCModifiers mods = builderClass.mods;
            long flags = mods.flags;
            mods.flags &= ~Flags.PRIVATE;
            SourceTrees.restoreLater(ctx, () -> mods.flags = flags);
        }
    }

    /**
     * Lombok's {@code getBuilderClassName}, which for {@code @SuperBuilder} is the {@code BuilderImpl}.
     */
    private static @Nullable String builderClassName(LombokContext ctx, JCTree annotated, JCClassDecl td,
                                                     @Nullable JCAnnotation builder) {
        String name = builder != null ? ctx.stringAttribute(builder, "builderClassName", null) : null;
        if (name == null || name.isEmpty()) {
            name = ctx.getConfig().get("lombok.builder.className");
            if (name == null || name.isEmpty()) {
                name = "*Builder";
            }
            String replacement;
            if (annotated instanceof JCMethodDecl && !((JCMethodDecl) annotated).name.contentEquals("<init>")) {
                // @Builder on a method: the name of its return type
                JCMethodDecl method = (JCMethodDecl) annotated;
                replacement = HandleBuilder.returnTypeToBuilderClassName(td, method.restype, method.typarams);
                if (replacement == null) {
                    return null;
                }
            } else {
                replacement = td.name.toString();
            }
            name = name.replace("*", replacement);
        }
        return builder == null ? name + "Impl" : name;
    }

    /**
     * Puts a generated tree at a position, as Lombok's {@code recursiveSetGeneratedBy} does, which uses the position
     * javac gives a declaration, such as a class's name, where {@link LombokContext#generated} uses its start.
     */
    private static <T extends JCTree> T atPosition(T tree, int pos) {
        new TreeScanner() {
            @Override
            public void scan(@Nullable JCTree t) {
                if (t != null) {
                    t.pos = pos;
                }
                super.scan(t);
            }
        }.scan(tree);
        return tree;
    }

    /**
     * Appends annotations to the modifiers of a declaration, for javac, and puts the declaration's own back for
     * rewrite's parser.
     */
    private static void addAnnotations(LombokContext ctx, JCModifiers mods, List<JCAnnotation> annotations) {
        if (annotations.isEmpty()) {
            return;
        }
        List<JCAnnotation> original = mods.annotations;
        mods.annotations = original.appendList(annotations);
        SourceTrees.restoreLater(ctx, () -> mods.annotations = original);
    }
}
