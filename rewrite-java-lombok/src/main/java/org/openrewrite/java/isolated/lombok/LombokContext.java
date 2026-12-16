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

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.Tree;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.tree.EndPosTable;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeCopier;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.tree.TreeScanner;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import com.sun.tools.javac.util.Names;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.*;

/**
 * What the handlers share while they work on one compilation unit: a tree maker, the file's imports and
 * {@code lombok.config}, and the ports of the {@code lombok.javac.handlers.JavacHandlerUtil} methods that read and
 * change trees. Everything here works on the syntax tree alone, since it runs before javac enters the file.
 * <p>
 * This runs on the javac of every Java version rewrite parses with, but is compiled against Java 8's. Use only
 * the tree API whose signatures every version shares, and read imports and the package through
 * {@code com.sun.source.tree}, whose methods stay the same where {@code JCTree}'s fields change.
 */
final class LombokContext {
    private final Context context;
    private final JCCompilationUnit cu;
    private final TreeMaker maker;
    private final Names names;
    private final LombokConfig config;
    private final String packageName;
    private final Map<String, String> singleImports = new HashMap<>();
    private final Set<String> starImports = new HashSet<>();
    /**
     * The trees that enclose what the current handler works on, outermost first, for deciding which of this file's
     * types shadow a type that a star import brings in.
     */
    private java.util.List<JCTree> scope = Collections.emptyList();
    /**
     * Each member injected since {@link #takeInjected()} last ran, with the type it went into.
     */
    private java.util.List<JCTree[]> injected = new ArrayList<>();
    private final Map<JCTree, JCTree> generatedBy = new IdentityHashMap<>();

    LombokContext(Context context, JCCompilationUnit cu) {
        this(context, cu, configFor(cu));
    }

    LombokContext(Context context, JCCompilationUnit cu, LombokConfig config) {
        this.context = context;
        this.cu = cu;
        this.maker = TreeMaker.instance(context).forToplevel(cu);
        this.names = Names.instance(context);
        this.config = config;
        ExpressionTree pkg = ((CompilationUnitTree) cu).getPackageName();
        this.packageName = pkg == null ? "" : pkg.toString();
        starImports.add("java.lang");
        starImports.add(packageName);
        for (JCTree def : cu.defs) {
            if (def instanceof ImportTree) {
                Tree qualid = ((ImportTree) def).getQualifiedIdentifier();
                String imported = qualid.toString();
                if (imported.endsWith(".*")) {
                    if (!((ImportTree) def).isStatic()) {
                        starImports.add(imported.substring(0, imported.length() - 2));
                    }
                } else {
                    singleImports.put(imported.substring(imported.lastIndexOf('.') + 1), imported);
                }
            }
        }
    }

    static LombokConfig configFor(JCCompilationUnit cu) {
        try {
            URI uri = cu.sourcefile == null ? null : cu.sourcefile.toUri();
            return LombokConfig.forSource(uri);
        } catch (RuntimeException e) {
            return LombokConfig.empty();
        }
    }

    public JCCompilationUnit getCompilationUnit() {
        return cu;
    }

    public LombokConfig getConfig() {
        return config;
    }

    public String getPackageName() {
        return packageName;
    }

    public Name toName(String name) {
        return names.fromString(name);
    }

    /**
     * Reports an error at a tree, usually the annotation, as Lombok's {@code JavacNode.addError} does.
     */
    public void addError(JCTree tree, String message) {
        LombokDiagnostics.instance(context).error(cu, tree, message);
    }

    /**
     * Has javac treat an argument of an annotation as if it were not there, as Lombok removes such an argument from
     * the source before javac attributes it, while the emulation leaves it where it is: javac reports nothing on it,
     * and what it makes of the annotation holds no value for it.
     */
    public void removeArgument(JCAnnotation annotation, JCExpression argument) {
        LombokDiagnostics.instance(context).removeArgument(cu.sourcefile, annotation, argument);
    }

    /**
     * A tree maker that positions what it makes at {@code source}. Mark what it makes with
     * {@link #generated(JCTree, JCTree)} too.
     */
    public TreeMaker maker(JCTree source) {
        return maker.at(source.pos);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Type references
    // ------------------------------------------------------------------------------------------------------------

    /**
     * Whether {@code typeRef} in this file likely refers to the type {@code fqn}, the way Lombok's
     * {@code TypeResolver} decides it from the imports alone. A nested type may be named with dots or with
     * {@code $}.
     */
    public boolean typeMatches(String fqn, @Nullable JCTree typeRef) {
        if (typeRef == null) {
            return false;
        }
        if (typeRef instanceof JCAnnotatedType) {
            typeRef = ((JCAnnotatedType) typeRef).underlyingType;
        }
        String ref = typeRef.toString();
        String target = fqn.replace('$', '.');
        if (ref.equals(target)) {
            return true;
        }
        if (!target.endsWith("." + ref)) {
            return false;
        }
        int firstDot = ref.indexOf('.');
        String first = firstDot == -1 ? ref : ref.substring(0, firstDot);
        String explicit = singleImports.get(first);
        if (explicit != null) {
            return target.equals(explicit + ref.substring(first.length()));
        }
        String pkg = target.substring(0, target.length() - ref.length() - 1);
        if (!starImports.contains(pkg)) {
            return false;
        }
        // a type of this file visible where the reference is shadows what a star import brings in
        return pkg.equals(packageName) || !shadowed(first);
    }

    /**
     * The compiler's context, for a handler that has to do more once javac has entered the compilation unit.
     */
    Context getJavacContext() {
        return context;
    }

    /**
     * Sets what encloses the declaration the next handler works on, outermost first, ending with the declaration.
     */
    void setScope(java.util.List<JCTree> scope) {
        this.scope = scope;
    }

    /**
     * Lombok's {@code TypeResolver} shadowing: a type of that name that encloses the reference, or is a member of a
     * type that does, or is a top-level type of the file.
     */
    private boolean shadowed(String name) {
        for (JCTree def : cu.defs) {
            if (def instanceof JCClassDecl && ((JCClassDecl) def).name.contentEquals(name)) {
                return true;
            }
        }
        for (JCTree t : scope) {
            if (t instanceof JCClassDecl) {
                JCClassDecl type = (JCClassDecl) t;
                if (type.name.contentEquals(name)) {
                    return true;
                }
                for (JCTree def : type.defs) {
                    if (def instanceof JCClassDecl && ((JCClassDecl) def).name.contentEquals(name)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * A reference to the type of this fully qualified name, such as {@code java.util.List}, as a chain of selects.
     */
    public JCExpression typeRef(JCTree source, String fqn) {
        String[] parts = fqn.split("\\.");
        TreeMaker m = maker(source);
        JCExpression e = m.Ident(toName(parts[0]));
        for (int i = 1; i < parts.length; i++) {
            e = m.Select(e, toName(parts[i]));
        }
        return generated(e, source);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Annotations
    // ------------------------------------------------------------------------------------------------------------

    public @Nullable JCAnnotation findAnnotation(@Nullable JCModifiers mods, String fqn) {
        if (mods != null) {
            for (JCAnnotation annotation : mods.annotations) {
                if (typeMatches(fqn, annotation.annotationType)) {
                    return annotation;
                }
            }
        }
        return null;
    }

    public boolean hasAnnotation(@Nullable JCModifiers mods, String fqn) {
        return findAnnotation(mods, fqn) != null;
    }

    /**
     * The value of an annotation attribute as written, or {@code null} when it is not given. An attribute written
     * without a name is {@code value}.
     */
    public @Nullable JCExpression attribute(JCAnnotation annotation, String name) {
        for (JCExpression arg : annotation.args) {
            if (arg instanceof JCAssign) {
                JCAssign assign = (JCAssign) arg;
                if (assign.lhs.toString().equals(name)) {
                    return assign.rhs;
                }
            } else if ("value".equals(name)) {
                return arg;
            }
        }
        return null;
    }

    public boolean isExplicit(JCAnnotation annotation, String name) {
        return attribute(annotation, name) != null;
    }

    /**
     * An attribute's elements: those of an array initializer, or the one value written without braces.
     */
    public List<JCExpression> attributeElements(JCAnnotation annotation, String name) {
        JCExpression value = attribute(annotation, name);
        if (value == null) {
            return List.nil();
        }
        if (value instanceof JCNewArray) {
            List<JCExpression> elems = ((JCNewArray) value).elems;
            return elems == null ? List.<JCExpression>nil() : elems;
        }
        return List.of(value);
    }

    public boolean booleanAttribute(JCAnnotation annotation, String name, boolean defaultValue) {
        JCExpression value = attribute(annotation, name);
        if (value instanceof JCLiteral && ((JCLiteral) value).value instanceof Number) {
            // javac keeps a boolean literal's value as an Integer
            return ((Number) ((JCLiteral) value).value).intValue() != 0;
        }
        if (value instanceof JCLiteral && ((JCLiteral) value).value instanceof Boolean) {
            return (Boolean) ((JCLiteral) value).value;
        }
        return defaultValue;
    }

    public @Nullable String stringAttribute(JCAnnotation annotation, String name, @Nullable String defaultValue) {
        JCExpression value = attribute(annotation, name);
        if (value instanceof JCLiteral && ((JCLiteral) value).value instanceof String) {
            return (String) ((JCLiteral) value).value;
        }
        return defaultValue;
    }

    public java.util.List<String> stringArrayAttribute(JCAnnotation annotation, String name) {
        java.util.List<String> values = new ArrayList<>();
        for (JCExpression e : attributeElements(annotation, name)) {
            if (e instanceof JCLiteral && ((JCLiteral) e).value instanceof String) {
                values.add((String) ((JCLiteral) e).value);
            }
        }
        return values;
    }

    /**
     * The constant an enum-valued attribute names, such as {@code PROTECTED} for {@code AccessLevel.PROTECTED}.
     */
    public @Nullable String enumAttribute(JCAnnotation annotation, String name) {
        JCExpression value = attribute(annotation, name);
        if (value instanceof JCFieldAccess) {
            return ((JCFieldAccess) value).name.toString();
        } else if (value instanceof JCIdent) {
            return ((JCIdent) value).name.toString();
        }
        return null;
    }

    public AccessLevel accessLevel(JCAnnotation annotation, String name, AccessLevel defaultValue) {
        String constant = enumAttribute(annotation, name);
        if (constant == null) {
            return defaultValue;
        }
        try {
            return AccessLevel.valueOf(constant);
        } catch (IllegalArgumentException e) {
            return defaultValue;
        }
    }

    /**
     * Deep copies of the annotations, such as those copied from a field to the getter Lombok generates for it.
     */
    public List<JCAnnotation> copyAnnotations(JCTree source, java.util.List<JCAnnotation> annotations) {
        ListBuffer<JCAnnotation> copies = new ListBuffer<>();
        for (JCAnnotation annotation : annotations) {
            copies.append(copy(source, annotation));
        }
        return copies.toList();
    }

    /**
     * The field's annotations Lombok copies to what it generates from the field, such as nullability annotations
     * and those {@code lombok.copyableAnnotations} names, as Lombok's {@code findCopyableAnnotations} finds them.
     */
    public List<JCAnnotation> findCopyableAnnotations(JCTree source, JCVariableDecl field) {
        java.util.List<String> configured = config.getList("lombok.copyableAnnotations");
        java.util.List<JCAnnotation> found = new ArrayList<>();
        for (JCAnnotation annotation : field.mods.annotations) {
            boolean match = false;
            for (String fqn : configured) {
                if (typeMatches(fqn, annotation.annotationType)) {
                    found.add(annotation);
                    match = true;
                    break;
                }
            }
            if (!match) {
                for (String fqn : LombokAnnotationLists.BASE_COPYABLE_ANNOTATIONS) {
                    if (typeMatches(fqn, annotation.annotationType)) {
                        found.add(annotation);
                        break;
                    }
                }
            }
        }
        return copyAnnotations(source, found);
    }

    /**
     * Lombok's {@code findAnnotationsInList}: copies of the field's annotations that are in the list, such as for the
     * Jackson annotations Lombok copies to accessors.
     */
    public List<JCAnnotation> findAnnotationsInList(JCTree source, JCVariableDecl field, java.util.List<String> fqns) {
        java.util.List<JCAnnotation> found = new ArrayList<>();
        for (JCAnnotation annotation : field.mods.annotations) {
            for (String fqn : fqns) {
                if (typeMatches(fqn, annotation.annotationType)) {
                    found.add(annotation);
                    break;
                }
            }
        }
        return copyAnnotations(source, found);
    }

    public List<JCAnnotation> findCopyableToGetterAnnotations(JCTree source, JCVariableDecl field, boolean force) {
        if (!force && !config.getBoolean("lombok.copyJacksonAnnotationsToAccessors", false)) {
            return List.nil();
        }
        return findAnnotationsInList(source, field, LombokAnnotationLists.JACKSON_COPY_TO_GETTER_ANNOTATIONS);
    }

    public List<JCAnnotation> findCopyableToSetterAnnotations(JCTree source, JCVariableDecl field, boolean force) {
        if (!force && !config.getBoolean("lombok.copyJacksonAnnotationsToAccessors", false)) {
            return List.nil();
        }
        return findAnnotationsInList(source, field, LombokAnnotationLists.JACKSON_COPY_TO_SETTER_ANNOTATIONS);
    }

    public boolean hasNonNullAnnotations(JCVariableDecl field) {
        for (JCAnnotation annotation : field.mods.annotations) {
            for (String fqn : LombokAnnotationLists.NONNULL_ANNOTATIONS) {
                if (typeMatches(fqn, annotation.annotationType)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Adds an annotation Lombok adds by name, unless the modifiers already hold one of that simple name, as Lombok's
     * {@code addAnnotation} does.
     */
    public void addAnnotation(JCModifiers mods, JCTree source, String fqn, @Nullable JCExpression arg) {
        String simpleName = fqn.substring(fqn.lastIndexOf('.') + 1);
        for (JCAnnotation annotation : mods.annotations) {
            JCTree type = annotation.annotationType;
            if (type instanceof JCIdent && ((JCIdent) type).name.contentEquals(simpleName)) {
                return;
            }
            if (type instanceof JCFieldAccess && type.toString().equals(fqn)) {
                return;
            }
        }
        JCAnnotation annotation = maker(source).Annotation(typeRef(source, fqn),
                arg == null ? List.<JCExpression>nil() : List.of(arg));
        mods.annotations = mods.annotations.append(generated(annotation, source));
    }

    /**
     * Lombok's {@code addSuppressWarningsAll}.
     */
    public void addSuppressWarningsAll(JCModifiers mods, JCTree source) {
        if (!config.getBoolean("lombok.addSuppressWarnings", true)) {
            return;
        }
        boolean add = true;
        for (JCAnnotation annotation : mods.annotations) {
            JCTree type = annotation.annotationType;
            Name n = type instanceof JCIdent ? ((JCIdent) type).name :
                    type instanceof JCFieldAccess ? ((JCFieldAccess) type).name : null;
            if (n != null && n.contentEquals("SuppressWarnings")) {
                add = false;
            }
        }
        if (add) {
            addAnnotation(mods, source, "java.lang.SuppressWarnings", maker(source).Literal("all"));
        }
        if (config.getBoolean("lombok.extern.findbugs.addSuppressFBWarnings", false)) {
            TreeMaker m = maker(source);
            addAnnotation(mods, source, "edu.umd.cs.findbugs.annotations.SuppressFBWarnings",
                    m.Assign(m.Ident(toName("justification")), m.Literal("generated code")));
        }
    }

    /**
     * Lombok's {@code addGenerated}. Rewrite's parser visitor leaves out what carries {@code @lombok.Generated}, so
     * it is always added, as rewrite's Lombok configuration forces it for Lombok itself.
     */
    public void addGenerated(JCModifiers mods, JCTree source) {
        if (config.getBoolean("lombok.addJavaxGeneratedAnnotation",
                config.getBoolean("lombok.addGeneratedAnnotation", false))) {
            addAnnotation(mods, source, "javax.annotation.Generated", maker(source).Literal("lombok"));
        }
        if (config.getBoolean("lombok.addJakartaGeneratedAnnotation", false)) {
            addAnnotation(mods, source, "jakarta.annotation.Generated", maker(source).Literal("lombok"));
        }
        addAnnotation(mods, source, "lombok.Generated", null);
    }

    /**
     * The library {@code lombok.addNullAnnotations} names, as {nonNull, nullable, typeUse}, or {@code null}.
     */
    public String @Nullable [] nullAnnotationLibrary() {
        String value = config.get("lombok.addNullAnnotations");
        if (value == null) {
            return null;
        }
        String v = value.trim();
        switch (v.toLowerCase(Locale.ROOT)) {
            case "":
            case "none":
                return null;
            case "javax":
                return new String[]{"javax.annotation.Nonnull", "javax.annotation.Nullable", ""};
            case "jakarta":
                return new String[]{"jakarta.annotation.Nonnull", "jakarta.annotation.Nullable", ""};
            case "eclipse":
                return new String[]{"org.eclipse.jdt.annotation.NonNull", "org.eclipse.jdt.annotation.Nullable", "typeUse"};
            case "jetbrains":
                return new String[]{"org.jetbrains.annotations.NotNull", "org.jetbrains.annotations.Nullable", ""};
            case "netbeans":
                return new String[]{"org.netbeans.api.annotations.common.NonNull", "org.netbeans.api.annotations.common.NullAllowed", ""};
            case "androidx":
                return new String[]{"androidx.annotation.NonNull", "androidx.annotation.Nullable", ""};
            case "android.support":
                return new String[]{"android.support.annotation.NonNull", "android.support.annotation.Nullable", ""};
            case "checkerframework":
                return new String[]{"org.checkerframework.checker.nullness.qual.NonNull", "org.checkerframework.checker.nullness.qual.Nullable", "typeUse"};
            case "findbugs":
                return new String[]{"edu.umd.cs.findbugs.annotations.NonNull", "edu.umd.cs.findbugs.annotations.Nullable", ""};
            case "spring":
                return new String[]{"org.springframework.lang.NonNull", "org.springframework.lang.Nullable", ""};
            case "jml":
                return new String[]{"org.jmlspecs.annotation.NonNull", "org.jmlspecs.annotation.Nullable", ""};
            case "jspecify":
                return new String[]{"org.jspecify.annotations.NonNull", "org.jspecify.annotations.Nullable", "typeUse"};
            default:
                if (!v.toLowerCase(Locale.ROOT).startsWith("custom:")) {
                    return null;
                }
                String rest = v.substring("custom:".length());
                boolean typeUse = false;
                if (rest.toLowerCase(Locale.ROOT).startsWith("type_use:")) {
                    typeUse = true;
                    rest = rest.substring("type_use:".length());
                }
                int colon = rest.indexOf(':');
                String nonNull = colon == -1 ? rest : rest.substring(0, colon);
                String nullable = colon == -1 ? "" : rest.substring(colon + 1);
                return new String[]{nonNull.isEmpty() ? null : nonNull, nullable.isEmpty() ? null : nullable,
                        typeUse ? "typeUse" : ""};
        }
    }

    /**
     * Lombok's {@code createRelevantNonNullAnnotation} and {@code createRelevantNullableAnnotation} for a method's
     * return type.
     */
    public void addNullAnnotation(JCMethodDecl method, JCTree source, boolean nonNull) {
        String[] lib = nullAnnotationLibrary();
        if (lib == null || lib[nonNull ? 0 : 1] == null) {
            return;
        }
        JCAnnotation annotation = generated(maker(source).Annotation(typeRef(source, lib[nonNull ? 0 : 1]),
                List.<JCExpression>nil()), source);
        if (!lib[2].isEmpty()) {
            JCExpression type = method.restype;
            if (type instanceof JCTypeApply && ((JCTypeApply) type).clazz instanceof JCFieldAccess) {
                JCTypeApply ta = (JCTypeApply) type;
                method.restype = generated(maker(source).TypeApply(
                        maker(source).AnnotatedType(List.of(annotation), ta.clazz), ta.arguments), source);
                return;
            }
            if (type instanceof JCTypeApply) {
                type = ((JCTypeApply) type).clazz;
            }
            if (type instanceof JCFieldAccess || type instanceof JCArrayTypeTree) {
                method.restype = generated(maker(source).AnnotatedType(List.of(annotation), type), source);
                return;
            }
            if (type instanceof JCAnnotatedType) {
                ((JCAnnotatedType) type).annotations = ((JCAnnotatedType) type).annotations.prepend(annotation);
                return;
            }
            if (!(type instanceof JCPrimitiveTypeTree || type instanceof JCIdent)) {
                return;
            }
        }
        method.mods.annotations = method.mods.annotations.prepend(annotation);
    }

    /**
     * Lombok's {@code createRelevantNonNullAnnotation} and {@code createRelevantNullableAnnotation} for a parameter.
     */
    public void addNullAnnotation(JCVariableDecl param, JCTree source, boolean nonNull) {
        String[] lib = nullAnnotationLibrary();
        if (lib == null || lib[nonNull ? 0 : 1] == null) {
            return;
        }
        JCAnnotation annotation = generated(maker(source).Annotation(typeRef(source, lib[nonNull ? 0 : 1]),
                List.<JCExpression>nil()), source);
        if (!lib[2].isEmpty()) {
            JCExpression type = param.vartype;
            JCTypeApply ta = null;
            if (type instanceof JCTypeApply) {
                ta = (JCTypeApply) type;
                type = ta.clazz;
            }
            if (type instanceof JCFieldAccess || type instanceof JCArrayTypeTree) {
                JCExpression annotated = generated(maker(source).AnnotatedType(List.of(annotation), type), source);
                if (ta != null) {
                    ta.clazz = annotated;
                } else {
                    param.vartype = annotated;
                }
                return;
            }
            if (type instanceof JCAnnotatedType) {
                ((JCAnnotatedType) type).annotations = ((JCAnnotatedType) type).annotations.prepend(annotation);
                return;
            }
            if (!(type instanceof JCPrimitiveTypeTree || type instanceof JCIdent)) {
                return;
            }
        }
        param.mods.annotations = param.mods.annotations.prepend(annotation);
    }

    /**
     * Lombok's {@code addCheckReturnValue}: the annotations {@code lombok.checkReturnValueAnnotation} names.
     */
    public void addCheckReturnValue(JCModifiers mods, JCTree source) {
        for (String flavor : config.getList("lombok.checkReturnValueAnnotation")) {
            String f = flavor.trim().toLowerCase(Locale.ROOT);
            if ("lombok".equals(f)) {
                addAnnotation(mods, source, "lombok.CheckReturnValue", null);
            } else if ("androidx".equals(f)) {
                addAnnotation(mods, source, "androidx.annotation.CheckResult", null);
            }
        }
    }

    /**
     * Lombok's {@code hasCheckReturnValueImplicatingAnnotations}.
     */
    public boolean hasCheckReturnValueImplicatingAnnotations(List<JCAnnotation> annotations) {
        for (JCAnnotation annotation : annotations) {
            for (String fqn : LombokAnnotationLists.IMPLIES_CHECK_RETURN_VALUE_ANNOTATIONS) {
                if (typeMatches(fqn, annotation.annotationType)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------------------------------------------------
    // Generated trees
    // ------------------------------------------------------------------------------------------------------------

    /**
     * Marks a tree, and every tree in it, as generated for {@code source}, and gives them its position, as Lombok's
     * {@code recursiveSetGeneratedBy} does.
     */
    public <T extends JCTree> T generated(T tree, JCTree source) {
        int start = TreeInfo.getStartPos(source);
        EndPosTable endPositions = cu.endPositions;
        int end = endPositions == null ? com.sun.tools.javac.util.Position.NOPOS : TreeInfo.getEndPos(source, endPositions);
        new TreeScanner() {
            @Override
            public void scan(@Nullable JCTree t) {
                if (t != null) {
                    t.pos = start;
                    generatedBy.put(t, source);
                    if (endPositions != null && end != com.sun.tools.javac.util.Position.NOPOS) {
                        endPositions.storeEnd(t, end);
                    }
                }
                super.scan(t);
            }
        }.scan(tree);
        return tree;
    }

    public boolean isGenerated(JCTree tree) {
        return generatedBy.containsKey(tree);
    }

    /**
     * A deep copy of a tree, such as a field's type for a getter's return type, marked as generated.
     */
    public <T extends JCTree> T copy(JCTree source, T tree) {
        T copy = new TreeCopier<Void>(maker(source)).copy(tree);
        return generated(copy, source);
    }

    /**
     * Lombok's {@code cloneType}: a copy of a type reference.
     */
    public JCExpression cloneType(JCTree source, JCExpression type) {
        return copy(source, type);
    }

    /**
     * A body that compiles in any method or constructor, since javac attributes the bodies of what the handlers add,
     * yet rewrite keeps nothing of them: {@code { throw null; }}.
     */
    public JCBlock stubBody(JCTree source) {
        TreeMaker m = maker(source);
        return generated(m.Block(0, List.<JCStatement>of(m.Throw(m.Literal(TypeTag.BOT, null)))), source);
    }

    JCBlock returnNew(JCTree source, JCExpression type, List<JCExpression> args) {
        TreeMaker m = maker(source);
        JCNewClass call = m.NewClass(null, List.<JCExpression>nil(), type, args, null);
        return generated(m.Block(0, List.<JCStatement>of(m.Return(call))), source);
    }

    public JCExpression primitive(JCTree source, TypeTag tag) {
        return generated(maker(source).TypeIdent(tag), source);
    }

    /**
     * A reference to {@code java.lang.<simpleName>}, written in full as Lombok writes it.
     */
    public JCExpression javaLangType(JCTree source, String simpleName) {
        return typeRef(source, "java.lang." + simpleName);
    }

    /**
     * A reference to the type itself, with its type parameters as type arguments, qualified by the types that enclose
     * it, such as {@code Outer.Inner<T>}, as Lombok's {@code cloneSelfType} makes it. Within the type, the simple name
     * alone could be ambiguous with a member type it inherits.
     */
    public JCExpression selfType(JCTree source, JCClassDecl type) {
        return TypeHandlerSupport.selfReference(this, source, type, ancestorsOf(type));
    }

    /**
     * The trees that enclose a tree of this compilation unit, the compilation unit first and its direct parent last:
     * those of the handler's scope when the tree is in it, as it is for what a handler works on, and otherwise those
     * a scan of the compilation unit finds.
     */
    java.util.List<JCTree> ancestorsOf(JCTree tree) {
        int at = scope.indexOf(tree);
        return at >= 0 ? new ArrayList<>(scope.subList(0, at)) : TypeHandlerSupport.ancestors(this, tree);
    }

    /**
     * Copies of a type's type parameters, for a static method or a nested type that repeats them.
     */
    public List<JCTypeParameter> copyTypeParameters(JCTree source, List<JCTypeParameter> params) {
        ListBuffer<JCTypeParameter> copies = new ListBuffer<>();
        for (JCTypeParameter tp : params) {
            copies.append(copy(source, tp));
        }
        return copies.toList();
    }

    public JCExpression wildcard(JCTree source, BoundKind kind, @Nullable JCExpression bound) {
        TreeMaker m = maker(source);
        return generated(m.Wildcard(m.TypeBoundKind(kind), bound), source);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------------------------------------------------

    /**
     * Lombok's {@code injectMethod}: adds {@code @SuppressWarnings("all")} and {@code @lombok.Generated} and appends
     * the method, or constructor, to the type.
     */
    public void injectMethod(JCClassDecl type, JCMethodDecl method, JCTree source) {
        addSuppressWarningsAll(method.mods, source);
        addGenerated(method.mods, source);
        type.defs = type.defs.append(method);
        markGenerated(method, source);
        injected.add(new JCTree[]{type, method});
    }

    /**
     * Lombok's {@code injectField}: puts the field after the enum constants and the fields Lombok generated already.
     *
     * @param addGenerated whether to add {@code @SuppressWarnings("all")} and {@code @lombok.Generated}, as
     *                     Lombok's {@code injectFieldAndMarkGenerated} does
     */
    public void injectField(JCClassDecl type, JCVariableDecl field, JCTree source, boolean addGenerated) {
        injectField(type, field, source, addGenerated, false);
    }

    /**
     * @param specialEnumHandling whether the field may go before the enum constants, as Lombok's
     *                            {@code @FieldNameConstants} asks for the constants of its enum
     */
    void injectField(JCClassDecl type, JCVariableDecl field, JCTree source, boolean addGenerated,
                     boolean specialEnumHandling) {
        if (addGenerated) {
            addSuppressWarningsAll(field.mods, source);
            addGenerated(field.mods, source);
        }
        markGenerated(field, source);
        ListBuffer<JCTree> defs = new ListBuffer<>();
        boolean inserted = false;
        for (JCTree def : type.defs) {
            if (!inserted) {
                boolean skip = def instanceof JCVariableDecl ?
                        (!specialEnumHandling && isEnumConstant((JCVariableDecl) def)) || isGenerated(def) :
                        def instanceof JCMethodDecl && (((JCMethodDecl) def).mods.flags & Flags.GENERATEDCONSTR) != 0;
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
        injected.add(new JCTree[]{type, field});
    }

    /**
     * Lombok's {@code injectType}: adds {@code @SuppressWarnings("all")} and {@code @lombok.Generated} and appends a
     * nested type.
     */
    public void injectType(JCClassDecl type, JCClassDecl nested, JCTree source) {
        addSuppressWarningsAll(nested.mods, source);
        addGenerated(nested.mods, source);
        type.defs = type.defs.append(nested);
        markGenerated(nested, source);
        injected.add(new JCTree[]{type, nested});
    }

    /**
     * @return each member injected since the last call, with the type it went into, in the order they were injected
     */
    java.util.List<JCTree[]> takeInjected() {
        java.util.List<JCTree[]> taken = injected;
        injected = new ArrayList<>();
        return taken;
    }

    private void markGenerated(JCTree tree, JCTree source) {
        if (!generatedBy.containsKey(tree)) {
            generated(tree, source);
        }
    }

    public static boolean isEnumConstant(JCVariableDecl field) {
        return (field.mods.flags & Flags.ENUM) != 0;
    }

    public static boolean isRecord(JCClassDecl type) {
        // Flags.RECORD is 1L << 61 from Java 16 on; Java 8's javac has no constant for it
        return (type.mods.flags & (1L << 61)) != 0;
    }

    public static boolean isInterface(JCClassDecl type) {
        return (type.mods.flags & Flags.INTERFACE) != 0;
    }

    public static boolean isEnum(JCClassDecl type) {
        return (type.mods.flags & Flags.ENUM) != 0;
    }

    public static boolean isAnnotationType(JCClassDecl type) {
        return (type.mods.flags & Flags.ANNOTATION) != 0;
    }

    /**
     * Whether the type is a class, and not an interface, enum, annotation or record, which many Lombok annotations
     * require.
     */
    public static boolean isClass(JCClassDecl type) {
        return (type.mods.flags & (Flags.INTERFACE | Flags.ENUM | Flags.ANNOTATION)) == 0 && !isRecord(type);
    }

    public static boolean isStatic(JCModifiers mods) {
        return (mods.flags & Flags.STATIC) != 0;
    }

    public static boolean isFinal(JCModifiers mods) {
        return (mods.flags & Flags.FINAL) != 0;
    }

    /**
     * The fields of a type, in source order, without enum constants.
     */
    public java.util.List<JCVariableDecl> fields(JCClassDecl type) {
        java.util.List<JCVariableDecl> fields = new ArrayList<>();
        for (JCTree def : type.defs) {
            if (def instanceof JCVariableDecl && !isEnumConstant((JCVariableDecl) def)) {
                fields.add((JCVariableDecl) def);
            }
        }
        return fields;
    }

    public MemberExists fieldExists(String name, JCClassDecl type) {
        for (JCTree def : type.defs) {
            if (def instanceof JCVariableDecl && ((JCVariableDecl) def).name.contentEquals(name)) {
                return isGenerated(def) ? MemberExists.EXISTS_BY_LOMBOK : MemberExists.EXISTS_BY_USER;
            }
        }
        return MemberExists.NOT_EXISTS;
    }

    /**
     * Lombok's {@code methodExists}: whether the type declares a method of that name that takes {@code params}
     * arguments, or any number of them when {@code params} is -1. Methods annotated {@code @Tolerate} don't count.
     */
    public MemberExists methodExists(String name, JCClassDecl type, boolean caseSensitive, int params) {
        for (JCTree def : type.defs) {
            if (!(def instanceof JCMethodDecl)) {
                continue;
            }
            JCMethodDecl md = (JCMethodDecl) def;
            String n = md.name.toString();
            if (!(caseSensitive ? n.equals(name) : n.equalsIgnoreCase(name))) {
                continue;
            }
            if (params > -1) {
                List<JCVariableDecl> ps = md.params;
                int minArgs = 0;
                int maxArgs = 0;
                if (ps != null && !ps.isEmpty()) {
                    minArgs = ps.size();
                    if ((ps.last().mods.flags & Flags.VARARGS) != 0) {
                        maxArgs = Integer.MAX_VALUE;
                        minArgs--;
                    } else {
                        maxArgs = minArgs;
                    }
                }
                if (params < minArgs || params > maxArgs) {
                    continue;
                }
            }
            if (isTolerate(md)) {
                continue;
            }
            return isGenerated(def) ? MemberExists.EXISTS_BY_LOMBOK : MemberExists.EXISTS_BY_USER;
        }
        return MemberExists.NOT_EXISTS;
    }

    public MemberExists methodExists(String name, JCClassDecl type, int params) {
        return methodExists(name, type, true, params);
    }

    /**
     * Lombok's {@code constructorExists}. Before javac enters the type, there is no default constructor to skip.
     */
    public MemberExists constructorExists(JCClassDecl type) {
        for (JCTree def : type.defs) {
            if (def instanceof JCMethodDecl && ((JCMethodDecl) def).name.contentEquals("<init>")) {
                if (isTolerate((JCMethodDecl) def)) {
                    continue;
                }
                return isGenerated(def) ? MemberExists.EXISTS_BY_LOMBOK : MemberExists.EXISTS_BY_USER;
            }
        }
        return MemberExists.NOT_EXISTS;
    }

    public boolean isTolerate(JCMethodDecl method) {
        return hasAnnotation(method.mods, "lombok.experimental.Tolerate");
    }

    public static boolean isVoid(@Nullable JCExpression type) {
        return type instanceof JCPrimitiveTypeTree && ((JCPrimitiveTypeTree) type).getPrimitiveTypeKind() ==
                                                      javax.lang.model.type.TypeKind.VOID;
    }

}
