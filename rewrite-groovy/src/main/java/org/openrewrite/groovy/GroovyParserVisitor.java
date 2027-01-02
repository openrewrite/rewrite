/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.groovy;

import groovy.lang.GroovySystem;
import groovy.transform.Canonical;
import groovy.transform.CompileDynamic;
import groovy.transform.Field;
import groovy.transform.Generated;
import groovy.transform.Immutable;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.apache.groovy.ast.tools.ClassNodeUtils;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingSupport;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.FileAttributes;
import org.openrewrite.groovy.internal.Delimiter;
import org.openrewrite.groovy.marker.*;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.EncodingDetectingInputStream;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.marker.ImplicitReturn;
import org.openrewrite.java.marker.OmitBraces;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.marker.Semicolon;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.*;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.marker.Markers;

import java.lang.annotation.Annotation;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.lang.Character.isJavaIdentifierPart;
import static java.lang.Character.isWhitespace;
import static java.util.Collections.*;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.groovy.internal.Delimiter.*;
import static org.openrewrite.internal.StringUtils.indexOfNextNonWhitespace;
import static org.openrewrite.java.tree.Space.EMPTY;
import static org.openrewrite.java.tree.Space.format;

/**
 * See the <a href="https://groovy-lang.org/syntax.html">language syntax reference</a>.
 */
public class GroovyParserVisitor {
    private final Path sourcePath;

    @Nullable
    private final FileAttributes fileAttributes;

    private final String source;
    private final int[] sourceLineNumberOffsets;
    private final boolean columnsCountCodePoints;
    private final Charset charset;
    private final boolean charsetBomMarked;
    private final GroovyTypeMapping typeMapping;

    /**
     * Top-level script statements belong to the script's {@code run} method.
     */
    private final Deque<MethodNode> enclosingMethods = new ArrayDeque<>();

    /**
     * Local variables and parameters by the Groovy variable that declares them, so that every reference
     * shares its declaration's type.
     */
    private final Map<Variable, JavaType.Variable> localVariableTypes = new IdentityHashMap<>();

    private int cursor = 0;

    /** Maps a trait class name to its synthetic Groovy-generated {@code $Trait$Helper} class. */
    private final Map<String, ClassNode> traitHelpers = new HashMap<>();
    /** Maps a trait class name to its synthetic Groovy-generated {@code $Trait$FieldHelper} class. */
    private final Map<String, ClassNode> traitFieldHelpers = new HashMap<>();
    /** Maps the source offset of a {@code @Field} declaration to the script field Groovy generates for it. */
    private final Map<Integer, FieldNode> scriptFields = new HashMap<>();
    /** The module's non-star static imports, keyed by the name the source uses, which is the alias if there is one. */
    private Map<String, ImportNode> staticImports = emptyMap();

    private static final Pattern MULTILINE_COMMENT_REGEX = Pattern.compile("(?s)/\\*.*?\\*/");

    /**
     * Elements within GString expressions which omit curly braces have column positions which are incorrect.
     * The column positions act like there *is* a curly brace.
     */
    private int columnOffset;

    @Nullable
    private static Boolean olderThanGroovy3;

    @Nullable
    private static Boolean groovy4OrLater;

    @SuppressWarnings("unused")
    public GroovyParserVisitor(Path sourcePath, @Nullable FileAttributes fileAttributes, EncodingDetectingInputStream source, JavaTypeCache typeCache, ExecutionContext ctx) {
        this(sourcePath, fileAttributes, source, typeCache, null, ctx);
    }

    @SuppressWarnings("unused")
    public GroovyParserVisitor(Path sourcePath, @Nullable FileAttributes fileAttributes, EncodingDetectingInputStream source, JavaTypeCache typeCache, @Nullable JavaTypeFactory typeFactory, ExecutionContext ctx) {
        this(sourcePath, fileAttributes, source, typeCache, typeFactory, ctx, null);
    }

    /**
     * @param inputPath the path of the {@link org.openrewrite.Parser.Input} being mapped, which the type factory is
     *                  given for each class the compiler read from its source
     */
    public GroovyParserVisitor(Path sourcePath, @Nullable FileAttributes fileAttributes, EncodingDetectingInputStream source, JavaTypeCache typeCache, @Nullable JavaTypeFactory typeFactory, ExecutionContext ctx, @Nullable Path inputPath) {
        this.sourcePath = sourcePath;
        this.fileAttributes = fileAttributes;
        this.source = source.readFully();
        AtomicInteger counter = new AtomicInteger(1);
        AtomicInteger offsetCursor = new AtomicInteger(0);
        this.columnsCountCodePoints = !isOlderThanGroovy3() && this.source.chars().anyMatch(c -> Character.isHighSurrogate((char) c));
        this.sourceLineNumberOffsets = Arrays.stream(this.source.split("\n")).mapToInt(it -> {
            int saveCursor = offsetCursor.get();
            offsetCursor.set(saveCursor + it.length() + 1); // + 1 for the `\n` char
            return saveCursor;
        }).toArray();
        this.charset = source.getCharset();
        this.charsetBomMarked = source.isCharsetBomMarked();
        JavaTypeFactory factory = typeFactory != null ? typeFactory : new org.openrewrite.java.internal.DefaultJavaTypeFactory(typeCache);
        this.typeMapping = new GroovyTypeMapping(factory, inputPath);
    }

    private static int groovyMajorVersion() {
        String groovyVersionText = GroovySystem.getVersion();
        return Integer.parseInt(groovyVersionText.substring(0, groovyVersionText.indexOf('.')));
    }

    private static boolean isOlderThanGroovy3() {
        if (olderThanGroovy3 == null) {
            olderThanGroovy3 = groovyMajorVersion() < 3;
        }
        return olderThanGroovy3;
    }

    private static boolean isGroovy4OrLater() {
        if (groovy4OrLater == null) {
            groovy4OrLater = groovyMajorVersion() >= 4;
        }
        return groovy4OrLater;
    }

    public G.CompilationUnit visit(SourceUnit unit, ModuleNode ast) throws GroovyParsingException {
        NavigableMap<LineColumn, ASTNode> sortedByPosition = new TreeMap<>();
        for (org.codehaus.groovy.ast.stmt.Statement s : ast.getStatementBlock().getStatements()) {
            if (!isSynthetic(s)) {
                sortedByPosition.put(pos(s), s);
            }
        }
        String shebang = null;
        if (source.startsWith("#!")) {
            int i = 0;
            while (i < source.length() && source.charAt(i) != '\n' && source.charAt(i) != '\r') {
                i++;
            }
            shebang = source.substring(0, i);
            cursor += i;
        }
        Space prefix = EMPTY;
        JRightPadded<J.Package> pkg = null;
        if (ast.getPackage() != null) {
            prefix = whitespace();
            skip("package");
            pkg = maybeSemicolon(new J.Package(randomId(), EMPTY, Markers.EMPTY, typeTree(null), emptyList()));
        }

        for (ImportNode anImport : ast.getImports()) {
            sortedByPosition.put(pos(anImport), anImport);
        }
        for (ImportNode anImport : ast.getStarImports()) {
            sortedByPosition.put(pos(anImport), anImport);
        }
        staticImports = ast.getStaticImports();
        for (ImportNode anImport : staticImports.values()) {
            sortedByPosition.put(pos(anImport), anImport);
        }
        for (ImportNode anImport : getStaticStarImports(ast)) {
            sortedByPosition.put(pos(anImport), anImport);
        }

        for (ClassNode aClass : ast.getClasses()) {
            if (aClass.getName().equals(ast.getMainClassName()) && aClass.isScript()) {
                MethodNode run = aClass.getDeclaredMethod("run", Parameter.EMPTY_ARRAY);
                if (run != null) {
                    enclosingMethods.push(run);
                }
                for (FieldNode field : aClass.getFields()) {
                    // Only the @Field transform gives a script field a source position
                    if (appearsInSource(field)) {
                        // The @Field transform leaves a null ConstantExpression where the declaration was, but the
                        // generated script field retains the declaration's type, initializer, and every annotation
                        // except @Field. Restore @Field so that placeholder can be mapped from the field.
                        ClassNode fieldAnnotationType = new ClassNode(Field.class);
                        if (field.getAnnotations(fieldAnnotationType).isEmpty()) {
                            field.addAnnotation(new AnnotationNode(fieldAnnotationType));
                        }
                        scriptFields.put(sourceOffset(field), field);
                    }
                }
            }
            // skip over the synthetic script class
            if (!aClass.getName().equals(ast.getMainClassName()) || !aClass.getName().endsWith("doesntmatter")) {
                // synthetic helper classes Groovy generates for traits hold the bodies of trait methods/fields;
                // record them by their owning trait so we can merge bodies back when visiting the trait
                String name = aClass.getName();
                int helperIdx = name.indexOf("$Trait$Helper");
                if (helperIdx > 0) {
                    traitHelpers.put(name.substring(0, helperIdx), aClass);
                    continue;
                }
                int fieldHelperIdx = name.indexOf("$Trait$FieldHelper");
                if (fieldHelperIdx > 0) {
                    traitFieldHelpers.put(name.substring(0, fieldHelperIdx), aClass);
                    continue;
                }
                sortedByPosition.put(pos(aClass), aClass);
            }
        }

        for (MethodNode method : ast.getMethods()) {
            sortedByPosition.put(pos(method), method);
        }

        List<JRightPadded<Statement>> statements = new ArrayList<>(sortedByPosition.size());
        for (Map.Entry<LineColumn, ASTNode> entry : sortedByPosition.entrySet()) {
            if (entry.getKey().getLine() == -1) {
                // default import
                continue;
            }

            try {
                if (entry.getValue() instanceof InnerClassNode) {
                    // Inner classes will be visited as part of visiting their containing class
                    continue;
                }
                addEmptyStatements(statements);
                JRightPadded<Statement> statement = convertTopLevelStatement(unit, entry.getValue());
                if (statements.isEmpty() && pkg == null && statement.getElement() instanceof J.Import) {
                    prefix = statement.getElement().getPrefix();
                    statement = statement.withElement(statement.getElement().withPrefix(EMPTY));
                }
                statements.add(statement);
            } catch (Throwable t) {
                if (t instanceof StringIndexOutOfBoundsException) {
                    throw new GroovyParsingException("Failed to parse " + sourcePath + ", cursor position likely inaccurate.", t);
                }
                throw new GroovyParsingException(
                        "Failed to parse " + sourcePath + " at cursor position " + cursor +
                                ". The surrounding characters in the original source are:\n" +
                                source.substring(Math.max(0, cursor - 250), cursor) + "~cursor~>" +
                                source.substring(cursor, Math.min(source.length(), cursor + 250)), t);
            }
        }
        addEmptyStatements(statements);

        return new G.CompilationUnit(
                randomId(),
                shebang,
                prefix,
                Markers.EMPTY,
                sourcePath,
                fileAttributes,
                charset.name(),
                charsetBomMarked,
                null,
                pkg,
                statements,
                format(source, cursor, source.length())
        );
    }

    @RequiredArgsConstructor
    private class RewriteGroovyClassVisitor extends ClassCodeVisitorSupport {
        @Getter
        private final SourceUnit sourceUnit;

        private final Queue<Object> queue = new LinkedList<>();

        @Override
        public void visitClass(ClassNode clazz) {
            Space fmt = whitespace();
            ModifierResults modifierResults = visitModifiersAndAnnotations(clazz, this);

            Space kindPrefix = whitespace();
            J.ClassDeclaration.Kind.Type kindType;
            Markers kindMarkers = Markers.EMPTY;
            if (sourceStartsWith("class")) {
                kindType = J.ClassDeclaration.Kind.Type.Class;
                skip("class");
            } else if (sourceStartsWith("trait")) {
                kindType = J.ClassDeclaration.Kind.Type.Interface;
                kindMarkers = kindMarkers.addIfAbsent(new Trait(randomId()));
                skip("trait");
            } else if (clazz.isAnnotationDefinition()) {
                kindType = J.ClassDeclaration.Kind.Type.Annotation;
                skip("@interface");
            } else if (clazz.isInterface()) {
                kindType = J.ClassDeclaration.Kind.Type.Interface;
                skip("interface");
            } else if (clazz.isEnum()) {
                kindType = J.ClassDeclaration.Kind.Type.Enum;
                skip("enum");
            } else if (isGroovy4OrLater() && clazz.isRecord()) {
                kindType = J.ClassDeclaration.Kind.Type.Record;
                skip("record");
            } else {
                throw new IllegalStateException("Unexpected class type: " + name());
            }
            J.ClassDeclaration.Kind kind = new J.ClassDeclaration.Kind(randomId(), kindPrefix, kindMarkers, modifierResults.getTrailingAnnotations(), kindType);
            J.Identifier name = new J.Identifier(randomId(), whitespace(), Markers.EMPTY, emptyList(), name(), typeMapping.type(clazz), null);
            JContainer<J.TypeParameter> typeParameterContainer = null;
            if (clazz.isUsingGenerics() && clazz.getGenericsTypes() != null) {
                typeParameterContainer = visitTypeParameters(clazz.getGenericsTypes());
            }

            JContainer<Statement> primaryConstructor = null;
            if (kindType == J.ClassDeclaration.Kind.Type.Record) {
                Space pcPrefix = sourceBefore("(");
                List<RecordComponentNode> components = clazz.getRecordComponents();
                if (components == null || components.isEmpty()) {
                    primaryConstructor = JContainer.build(pcPrefix,
                            singletonList(JRightPadded.build((Statement) new J.Empty(randomId(), sourceBefore(")"), Markers.EMPTY))),
                            Markers.EMPTY);
                } else {
                    List<JRightPadded<Statement>> componentDecls = new ArrayList<>(components.size());
                    for (int i = 0; i < components.size(); i++) {
                        RecordComponentNode rc = components.get(i);
                        Space compPrefix = whitespace();
                        TypeTree typeExpr = visitTypeTree(rc.getType());
                        J.Identifier compName = new J.Identifier(randomId(), sourceBefore(rc.getName()), Markers.EMPTY,
                                emptyList(), rc.getName(), typeMapping.type(rc.getType()), null);
                        J.VariableDeclarations.NamedVariable namedVar = new J.VariableDeclarations.NamedVariable(
                                randomId(), compName.getPrefix(), Markers.EMPTY,
                                compName.withPrefix(EMPTY), emptyList(), null, typeMapping.variableType(compName.getSimpleName(), rc.getType()));
                        J.VariableDeclarations varDecl = new J.VariableDeclarations(randomId(), compPrefix, Markers.EMPTY,
                                emptyList(), emptyList(), typeExpr, null, singletonList(JRightPadded.build(namedVar)));
                        componentDecls.add(JRightPadded.build((Statement) varDecl)
                                .withAfter(i == components.size() - 1 ? sourceBefore(")") : sourceBefore(",")));
                    }
                    primaryConstructor = JContainer.build(pcPrefix, componentDecls, Markers.EMPTY);
                }
            }

            JLeftPadded<TypeTree> extendings = null;
            if (kindType == J.ClassDeclaration.Kind.Type.Class) {
                if (sourceStartsWith("extends")) {
                    extendings = padLeft(sourceBefore("extends"), visitTypeTree(clazz.getSuperClass()));
                }
            }

            JContainer<TypeTree> implementings = null;
            Markers implementingsMarkers = Markers.EMPTY;
            if (clazz.getInterfaces().length > 0) {
                Space implPrefix;
                boolean isTrait = kindMarkers.findFirst(Trait.class).isPresent();
                // Traits can have either "extends" (extending another trait) or "implements" (implementing a regular interface)
                boolean traitImplements = false;
                if (isTrait) {
                    int saveCursor = cursor;
                    whitespace();
                    traitImplements = source.startsWith("implements", cursor);
                    cursor = saveCursor;
                    implPrefix = traitImplements ? sourceBefore("implements") : sourceBefore("extends");
                } else if (kindType == J.ClassDeclaration.Kind.Type.Interface || kindType == J.ClassDeclaration.Kind.Type.Annotation) {
                    implPrefix = sourceBefore("extends");
                } else {
                    implPrefix = sourceBefore("implements");
                }
                if (traitImplements) {
                    implementingsMarkers = implementingsMarkers.addIfAbsent(new TraitImplementsKeyword(randomId()));
                }
                List<JRightPadded<TypeTree>> implTypes = new ArrayList<>(clazz.getInterfaces().length);
                ClassNode[] interfaces = clazz.getInterfaces();
                for (int i = 0; i < interfaces.length; i++) {
                    ClassNode anInterface = interfaces[i];
                    // Any annotation @interface is listed as extending java.lang.annotation.Annotation, although it doesn't appear in source
                    if (kindType == J.ClassDeclaration.Kind.Type.Annotation && Annotation.class.getName().equals(anInterface.getName())) {
                        continue;
                    }
                    implTypes.add(JRightPadded.build(visitTypeTree(anInterface))
                            .withAfter(i == interfaces.length - 1 ? EMPTY : sourceBefore(",")));
                }
                // Can be empty for an annotation @interface which only implements Annotation
                if (!implTypes.isEmpty()) {
                    implementings = JContainer.build(implPrefix, implTypes, implementingsMarkers);
                }
            }

            JContainer<TypeTree> permitting = null;
            if (isGroovy4OrLater() && clazz.isSealed() && clazz.getPermittedSubclasses() != null && !clazz.getPermittedSubclasses().isEmpty()) {
                Space permitsPrefix = sourceBefore("permits");
                List<ClassNode> permitted = clazz.getPermittedSubclasses();
                List<JRightPadded<TypeTree>> permitTypes = new ArrayList<>(permitted.size());
                for (int i = 0; i < permitted.size(); i++) {
                    permitTypes.add(JRightPadded.build(visitTypeTree(permitted.get(i)))
                            .withAfter(i == permitted.size() - 1 ? EMPTY : sourceBefore(",")));
                }
                permitting = JContainer.build(permitsPrefix, permitTypes, Markers.EMPTY);
            }

            queue.add(new J.ClassDeclaration(randomId(), fmt, Markers.EMPTY,
                    modifierResults.getLeadingAnnotations(),
                    modifierResults.getModifiers(),
                    kind,
                    name,
                    typeParameterContainer,
                    primaryConstructor,
                    extendings,
                    implementings,
                    permitting,
                    visitClassBlock(clazz),
                    TypeUtils.asFullyQualified(typeMapping.type(clazz))));
        }

        /**
         * Find the helper method on a trait's {@code $Trait$Helper} class that corresponds to {@code traitMethod}.
         * The helper version has the trait instance prepended as a synthetic {@code $self} parameter.
         */
        private @Nullable MethodNode findTraitHelperMethod(ClassNode helper, MethodNode traitMethod) {
            for (MethodNode candidate : helper.getMethods(traitMethod.getName())) {
                Parameter[] params = candidate.getParameters();
                if (params.length == traitMethod.getParameters().length + 1 &&
                        ("$self".equals(params[0].getName()) || "$static$self".equals(params[0].getName()))) {
                    return candidate;
                }
            }
            return null;
        }

        /**
         * Trait method overloads generated by Groovy for default-parameter handling have a body of the form
         * {@code return ThisHelper.thisMethod($self, ..., defaultValue)}. Walk a single-statement body to find
         * that forwarding invocation so we can recover the default value expression.
         */
        private org.codehaus.groovy.ast.expr.@Nullable Expression extractTraitOverloadInvocation(MethodNode overload, String forwardedName) {
            org.codehaus.groovy.ast.stmt.Statement code = overload.getCode();
            if (!(code instanceof BlockStatement)) {
                return null;
            }
            List<org.codehaus.groovy.ast.stmt.Statement> stmts = ((BlockStatement) code).getStatements();
            if (stmts.size() != 1) {
                return null;
            }
            org.codehaus.groovy.ast.expr.Expression expr = null;
            org.codehaus.groovy.ast.stmt.Statement only = stmts.get(0);
            if (only instanceof org.codehaus.groovy.ast.stmt.ReturnStatement) {
                expr = ((org.codehaus.groovy.ast.stmt.ReturnStatement) only).getExpression();
            } else if (only instanceof org.codehaus.groovy.ast.stmt.ExpressionStatement) {
                expr = ((org.codehaus.groovy.ast.stmt.ExpressionStatement) only).getExpression();
            }
            if (expr instanceof MethodCallExpression && forwardedName.equals(((MethodCallExpression) expr).getMethodAsString())) {
                return expr;
            }
            return null;
        }

        /**
         * Recover trait field declarations whose source positions were lost by Groovy's trait AST transformation.
         * The transformation strips fields from the trait class and exposes them only as abstract accessors on a
         * {@code $Trait$FieldHelper} interface. Walk the helper for accessor methods to learn each field's name,
         * type, and modifiers, scan the trait body source for the matching declaration, then synthesize a
         * {@link FieldNode} with valid source positions and add it to {@code sortedByPosition} so the existing
         * field-printing path picks it up.
         */
        private void recoverTraitFields(ClassNode clazz, ClassNode fieldHelper, NavigableMap<LineColumn, ASTNode> sortedByPosition, int blockBodyStart) {
            // Field accessors use the fully qualified trait name with `_` for `.` (a.b.T's field p is a_b_T__p)
            String accessorPrefix = clazz.getName().replace('.', '_') + "__";
            // fieldName -> getter (carries return type + modifiers)
            Map<String, MethodNode> getters = new LinkedHashMap<>();
            for (MethodNode m : fieldHelper.getMethods()) {
                String name = m.getName();
                if (name.startsWith(accessorPrefix) && name.endsWith("$get")) {
                    getters.put(name.substring(accessorPrefix.length(), name.length() - 4), m);
                }
            }
            // Backing fields on the helper carry the original type and initial expression even when their own
            // positions are -1. Static-only fields don't get $get/$set accessors, so the backing fields are also
            // the only place to discover their names.
            Map<String, FieldNode> backingFields = new LinkedHashMap<>();
            for (FieldNode bf : fieldHelper.getFields()) {
                int idx = bf.getName().indexOf(accessorPrefix);
                if (idx >= 0) {
                    String fieldName = bf.getName().substring(idx + accessorPrefix.length());
                    FieldNode existing = backingFields.get(fieldName);
                    if (existing == null || (existing.getInitialExpression() == null && bf.getInitialExpression() != null)) {
                        backingFields.put(fieldName, bf);
                    }
                }
            }
            // Trait field initializers are stored on the trait helper as setter calls inside $init$ / $static$init$:
            //     ((TraitName$Trait$FieldHelper) $self).TraitName__field$set((castedType) <init expr>)
            // Walk those bodies to recover the original initial expression for each field.
            Map<String, org.codehaus.groovy.ast.expr.Expression> initialExpressions = new HashMap<>();
            ClassNode traitHelperClass = traitHelpers.get(clazz.getName());
            if (traitHelperClass != null) {
                // A final field has no setter; its value comes from $static$init$T__field or $init$T__field
                String[] initPrefixes = {"$static$init$" + accessorPrefix, "$init$" + accessorPrefix};
                for (MethodNode m : traitHelperClass.getMethods()) {
                    for (String initPrefix : initPrefixes) {
                        if (m.getName().startsWith(initPrefix) && m.getName().length() > initPrefix.length()) {
                            org.codehaus.groovy.ast.stmt.Statement body = m.getCode();
                            if (body instanceof BlockStatement && ((BlockStatement) body).getStatements().size() == 1) {
                                body = ((BlockStatement) body).getStatements().get(0);
                            }
                            if (body instanceof org.codehaus.groovy.ast.stmt.ReturnStatement) {
                                org.codehaus.groovy.ast.expr.Expression value = ((org.codehaus.groovy.ast.stmt.ReturnStatement) body).getExpression();
                                if (value instanceof CastExpression) {
                                    value = ((CastExpression) value).getExpression();
                                }
                                initialExpressions.putIfAbsent(m.getName().substring(initPrefix.length()), value);
                            }
                        }
                    }
                    if (("$init$".equals(m.getName()) || "$static$init$".equals(m.getName())) && m.getCode() instanceof BlockStatement) {
                        for (org.codehaus.groovy.ast.stmt.Statement s : ((BlockStatement) m.getCode()).getStatements()) {
                            if (!(s instanceof org.codehaus.groovy.ast.stmt.ExpressionStatement)) {
                                continue;
                            }
                            org.codehaus.groovy.ast.expr.Expression e = ((org.codehaus.groovy.ast.stmt.ExpressionStatement) s).getExpression();
                            if (!(e instanceof MethodCallExpression)) {
                                continue;
                            }
                            MethodCallExpression mce = (MethodCallExpression) e;
                            String methodName = mce.getMethodAsString();
                            if (methodName == null || !(mce.getArguments() instanceof org.codehaus.groovy.ast.expr.TupleExpression)) {
                                continue;
                            }
                            List<org.codehaus.groovy.ast.expr.Expression> args = ((org.codehaus.groovy.ast.expr.TupleExpression) mce.getArguments()).getExpressions();
                            String fieldName = null;
                            org.codehaus.groovy.ast.expr.Expression initArg = null;
                            if (methodName.startsWith(accessorPrefix) && methodName.endsWith("$set") && !args.isEmpty()) {
                                // Direct setter call: ((FieldHelper) $self).TraitName__field$set(<initExpr>)
                                fieldName = methodName.substring(accessorPrefix.length(), methodName.length() - 4);
                                initArg = args.get(0);
                            } else if ("invokeStaticMethod".equals(methodName) && args.size() >= 3 &&
                                    args.get(1) instanceof ConstantExpression &&
                                    ((ConstantExpression) args.get(1)).getValue() instanceof String) {
                                // Reflective static setter: InvokerHelper.invokeStaticMethod($static$self, "TraitName__field$set", <initExpr>)
                                String setterName = (String) ((ConstantExpression) args.get(1)).getValue();
                                if (setterName.startsWith(accessorPrefix) && setterName.endsWith("$set")) {
                                    fieldName = setterName.substring(accessorPrefix.length(), setterName.length() - 4);
                                    initArg = args.get(2);
                                }
                            }
                            if (fieldName != null && initArg != null) {
                                if (initArg instanceof CastExpression) {
                                    initArg = ((CastExpression) initArg).getExpression();
                                }
                                initialExpressions.put(fieldName, initArg);
                            }
                        }
                    }
                }
            }
            Set<String> fieldNames = new LinkedHashSet<>(getters.keySet());
            fieldNames.addAll(backingFields.keySet());
            if (fieldNames.isEmpty()) {
                return;
            }
            Map<String, Integer> declarationStarts = scanTraitBodyForFieldDeclarations(blockBodyStart, fieldNames);
            for (Map.Entry<String, Integer> e : declarationStarts.entrySet()) {
                String fieldName = e.getKey();
                int declStart = e.getValue();
                MethodNode getter = getters.get(fieldName);
                FieldNode backing = backingFields.get(fieldName);
                int modifiers;
                ClassNode fieldType;
                if (getter != null) {
                    modifiers = getter.getModifiers() & ~java.lang.reflect.Modifier.ABSTRACT;
                    fieldType = getter.getReturnType();
                } else {
                    // Static-only fields lack accessors; reconstruct modifiers from the backing field.
                    modifiers = backing.getModifiers() & ~java.lang.reflect.Modifier.PRIVATE & ~java.lang.reflect.Modifier.FINAL;
                    fieldType = backing.getOriginType();
                }
                org.codehaus.groovy.ast.expr.Expression initExpr = initialExpressions.get(fieldName);
                if (initExpr == null && backing != null) {
                    initExpr = backing.getInitialExpression();
                }
                FieldNode synth = new FieldNode(
                        fieldName,
                        modifiers,
                        fieldType,
                        clazz,
                        initExpr
                );
                // The field's annotations (@Shared, @Autowired) go with it, or they are read as whitespace.
                for (AnnotatedNode annotated : new AnnotatedNode[]{backing, getter}) {
                    if (annotated != null && synth.getAnnotations().isEmpty()) {
                        for (AnnotationNode a : annotated.getAnnotations()) {
                            if (a.getLineNumber() > 0) {
                                synth.addAnnotation(a);
                            }
                        }
                    }
                }
                int line = lineOf(declStart);
                int column = columnOf(line, declStart);
                synth.setLineNumber(line);
                synth.setColumnNumber(column);
                synth.setLastLineNumber(line);
                synth.setLastColumnNumber(column + fieldName.length());
                sortedByPosition.put(pos(synth), synth);
            }
        }

        /**
         * Scan from {@code start} (just past the trait body's opening {@code {}) to the matching {@code }},
         * skipping nested braces, strings, comments, and regex/slashy literals. Return the start position of
         * each top-level declaration whose name appears in {@code fieldNames}.
         */
        private Map<String, Integer> scanTraitBodyForFieldDeclarations(int start, Set<String> fieldNames) {
            Map<String, Integer> result = new LinkedHashMap<>();
            int len = source.length();
            int depth = 1;
            // Tracks where the next top-level statement *could* start (after a separator, just past whitespace).
            int statementStart = start;
            int i = start;
            while (i < len && depth > 0) {
                char c = source.charAt(i);
                if (depth == 1) {
                    Delimiter d = getDelimiter(null, i);
                    if (d != null && d != CLOSURE && d != ARRAY) {
                        // Skip past string/comment/regex
                        i += d.open.length();
                        while (i < len && !source.startsWith(d.close, i)) {
                            i++;
                        }
                        i = closingDelimiterIndex(i, d.close) + d.close.length();
                        continue;
                    }
                }
                if (c == '{') {
                    depth++;
                    i++;
                    continue;
                }
                if (c == '}') {
                    depth--;
                    i++;
                    if (depth == 1) {
                        statementStart = i;
                    }
                    continue;
                }
                if (depth > 1) {
                    i++;
                    continue;
                }
                if (c == ';' || c == '\n') {
                    i++;
                    statementStart = i;
                    continue;
                }
                if (Character.isJavaIdentifierStart(c)) {
                    int idStart = i;
                    while (i < len && Character.isJavaIdentifierPart(source.charAt(i))) {
                        i++;
                    }
                    String id = source.substring(idStart, i);
                    if (fieldNames.contains(id) && !result.containsKey(id)) {
                        // Verify this looks like a declaration: after the identifier, the next non-whitespace
                        // is one of `=`, `;`, `\n`, `}` (i.e., ends a simple declaration), not `(` (method),
                        // `.` (chained access), or operators that would indicate a reference.
                        int j = i;
                        while (j < len && (source.charAt(j) == ' ' || source.charAt(j) == '\t')) {
                            j++;
                        }
                        if (j < len) {
                            char next = source.charAt(j);
                            if (next == '=' || next == '\n' || next == ';' || next == '}' || next == '\r') {
                                // Find first non-whitespace from statementStart - that's the declaration start
                                int declStart = statementStart;
                                while (declStart < idStart && Character.isWhitespace(source.charAt(declStart))) {
                                    declStart++;
                                }
                                if (declStart <= idStart) {
                                    result.put(id, declStart);
                                }
                            }
                        }
                    }
                    continue;
                }
                i++;
            }
            return result;
        }

        J.Block visitClassBlock(ClassNode clazz) {
            // Field initializers and initializer blocks are not part of the method the class is declared in
            Deque<MethodNode> outerMethods = new ArrayDeque<>(enclosingMethods);
            enclosingMethods.clear();
            try {
                return visitClassMembers(clazz);
            } finally {
                enclosingMethods.clear();
                enclosingMethods.addAll(outerMethods);
            }
        }

        private J.Block visitClassMembers(ClassNode clazz) {
            NavigableMap<LineColumn, ASTNode> sortedByPosition = new TreeMap<>();
            List<FieldNode> enumConstants = new ArrayList<>();
            // Groovy's trait AST transformation strips method bodies from the trait and moves them to a synthetic
            // $Trait$Helper class, leaving the trait class with only abstract method signatures. Substitute each
            // trait method with its helper counterpart so we can recover the original body when visiting it.
            ClassNode helperForTrait = traitHelpers.get(clazz.getName());
            for (MethodNode method : clazz.getMethods()) {
                // Most synthetic methods do not appear in source code and should be skipped entirely.
                if (method.isSynthetic()) {
                    // Static initializer blocks show up as a synthetic method with name <clinit>
                    // The part that actually appears in source code is a block statement inside the method declaration
                    if ("<clinit>".equals(method.getName()) && method.getCode() instanceof BlockStatement && ((BlockStatement) method.getCode()).getStatements().size() == 1) {
                        org.codehaus.groovy.ast.stmt.Statement statement = ((BlockStatement) method.getCode()).getStatements().get(0);
                        sortedByPosition.put(pos(statement), statement);
                    }
                } else if (method.getAnnotations(new ClassNode(Generated.class)).isEmpty() && appearsInSource(method)) {
                    MethodNode toAdd = method;
                    if (helperForTrait != null) {
                        MethodNode helperMethod = findTraitHelperMethod(helperForTrait, method);
                        if (helperMethod != null) {
                            toAdd = helperMethod;
                        }
                    }
                    sortedByPosition.put(pos(toAdd), toAdd);
                }
            }
            // For traits, the AST transformation may move static methods entirely to the $Trait$Helper class,
            // leaving the trait class with no source-positioned counterpart. Pick those up from the helper.
            if (helperForTrait != null) {
                for (MethodNode helperMethod : helperForTrait.getMethods()) {
                    if (helperMethod.isSynthetic() || !appearsInSource(helperMethod)) {
                        continue;
                    }
                    Parameter[] params = helperMethod.getParameters();
                    // Private instance methods also move to the helper, with a $self first parameter
                    if (params.length == 0 || !("$static$self".equals(params[0].getName()) ||
                        "$self".equals(params[0].getName()) && helperMethod.isPrivate())) {
                        continue;
                    }
                    sortedByPosition.putIfAbsent(pos(helperMethod), helperMethod);
                }
                // Initializer blocks move into the helper's $static$init$ / $init$ methods, keeping their positions;
                // the positionless field setter calls beside them are recovered with the fields
                for (MethodNode init : helperForTrait.getMethods()) {
                    if (!("$static$init$".equals(init.getName()) || "$init$".equals(init.getName())) ||
                        !(init.getCode() instanceof BlockStatement)) {
                        continue;
                    }
                    for (org.codehaus.groovy.ast.stmt.Statement statement : ((BlockStatement) init.getCode()).getStatements()) {
                        if (statement instanceof BlockStatement && statement.getLineNumber() > 0) {
                            BlockStatement block = (BlockStatement) statement;
                            if (block.getStatements().size() == 1 && block.getStatements().get(0) instanceof BlockStatement &&
                                pos(block).equals(pos(block.getStatements().get(0)))) {
                                block = (BlockStatement) block.getStatements().get(0);
                            }
                            sortedByPosition.put(pos(block), block);
                        }
                    }
                }
            }
            for (org.codehaus.groovy.ast.stmt.Statement objectInitializer : clazz.getObjectInitializerStatements()) {
                if (!(objectInitializer instanceof BlockStatement)) {
                    continue;
                }
                // A class initializer BlockStatement will be wrapped in an otherwise empty BlockStatement with the same source positions
                // No idea why, except speculation that it is for consistency with static intiializers, but we can skip the wrapper and just visit its contents
                BlockStatement s = (BlockStatement) objectInitializer;
                if (s.getStatements().size() == 1 && pos(s).equals(pos(s.getStatements().get(0)))) {
                    s = (BlockStatement) s.getStatements().get(0);
                }
                sortedByPosition.put(pos(s), s);
            }
            /*
              In certain circumstances the same AST node may appear in multiple places.
              class A {
                  def a = new Object() {
                      // this anonymous class is both part of the initializing expression for the variable "a"
                      // And appears in the list of inner classes of "A"
                  }
              }
              So keep track of inner classes that are part of field initializers so that they don't get parsed twice
             */
            Set<InnerClassNode> fieldInitializers = new HashSet<>();
            Set<String> recordComponentNames = new HashSet<>();
            if (isGroovy4OrLater() && clazz.getRecordComponents() != null) {
                for (RecordComponentNode rc : clazz.getRecordComponents()) {
                    recordComponentNames.add(rc.getName());
                }
            }
            for (FieldNode field : clazz.getFields()) {
                if (!appearsInSource(field)) {
                    continue;
                }
                if (field.isEnum()) {
                    enumConstants.add(field);
                    continue;
                }
                // Record component backing fields are synthetic but have source positions; skip them
                if (field.isSynthetic() && recordComponentNames.contains(field.getName())) {
                    continue;
                }
                if (field.getInitialExpression() instanceof ConstructorCallExpression) {
                    ConstructorCallExpression cce = (ConstructorCallExpression) field.getInitialExpression();
                    if (cce.isUsingAnonymousInnerClass() && cce.getType() instanceof InnerClassNode) {
                        fieldInitializers.add((InnerClassNode) cce.getType());
                    }
                }
                sortedByPosition.put(pos(field), field);
            }
            for (ConstructorNode ctor : clazz.getDeclaredConstructors()) {
                if (!appearsInSource(ctor)) {
                    continue;
                }
                sortedByPosition.put(pos(ctor), ctor);
            }
            Iterator<InnerClassNode> innerClassIterator = clazz.getInnerClasses();
            while (innerClassIterator.hasNext()) {
                InnerClassNode icn = innerClassIterator.next();
                if (icn.isSynthetic() || fieldInitializers.contains(icn) || icn.getName().contains("$Trait$") || !appearsInSource(icn)) {
                    continue;
                }
                sortedByPosition.put(pos(icn), icn);
            }

            Space blockPrefix = sourceBefore("{");

            // The trait AST transformation strips fields entirely from the trait class and synthesizes them on the
            // $Trait$FieldHelper interface with no source positions. Recover them by reading source between the
            // trait's `{` and matching `}` for declarations matching the field names exposed by the helper getters.
            ClassNode fieldHelperForTrait = traitFieldHelpers.get(clazz.getName());
            if (fieldHelperForTrait != null) {
                recoverTraitFields(clazz, fieldHelperForTrait, sortedByPosition, cursor);
            }

            List<JRightPadded<Statement>> statements = new ArrayList<>();
            if (!enumConstants.isEmpty()) {
                enumConstants.sort(Comparator.comparing(GroovyParserVisitor::pos));

                List<JRightPadded<J.EnumValue>> enumValues = new ArrayList<>();
                for (int i = 0; i < enumConstants.size(); i++) {
                    J.EnumValue enumValue = visitEnumField(enumConstants.get(i));
                    JRightPadded<J.EnumValue> paddedEnumValue = JRightPadded.build(enumValue).withAfter(whitespace());
                    if (sourceStartsWith(",")) {
                        skip(",");
                        if (i == enumConstants.size() - 1) {
                            paddedEnumValue = paddedEnumValue.withMarkers(Markers.build(singleton(new TrailingComma(randomId(), whitespace()))));
                        }
                    }
                    enumValues.add(paddedEnumValue);
                }

                J.EnumValueSet enumValueSet = new J.EnumValueSet(randomId(), EMPTY, Markers.EMPTY, enumValues, sourceStartsWith(";"));
                if (enumValueSet.isTerminatedWithSemicolon()) {
                    skip(";");
                }
                statements.add(JRightPadded.build(enumValueSet));
            }

            return new J.Block(randomId(), blockPrefix, Markers.EMPTY,
                    JRightPadded.build(false),
                    ListUtils.concatAll(statements, sortedByPosition.values().stream()
                            // anonymous classes will be visited as part of visiting the ConstructorCallExpression
                            .filter(ast -> !(ast instanceof InnerClassNode && ((InnerClassNode) ast).isAnonymous()))
                            .map(ast -> {
                                if (ast instanceof FieldNode) {
                                    visitField((FieldNode) ast);
                                } else if (ast instanceof MethodNode) {
                                    visitMethod((MethodNode) ast);
                                } else if (ast instanceof ClassNode) {
                                    visitClass((ClassNode) ast);
                                } else if (ast instanceof BlockStatement) {
                                    BlockStatement block = (BlockStatement) ast;
                                    enclosingMethods.push(initializer(clazz, block, sourceStartsWith("static")));
                                    try {
                                        visitBlockStatement(block);
                                    } finally {
                                        enclosingMethods.pop();
                                    }
                                }
                                Statement stat = pollQueue();
                                return maybeSemicolon(stat);
                            })
                            .collect(toList())),
                    sourceBefore("}"));
        }

        @Override
        public void visitBlockStatement(BlockStatement statement) {
            queue.add(new RewriteGroovyVisitor(statement, this)
                    .doVisit(statement));
        }

        @Override
        public void visitField(FieldNode field) {
            if (field.isEnum()) {
                // Enum constants are handled separately in visitClassBlock, thus should be skipped here
                return;
            }
            visitVariableField(field);
        }

        private J.EnumValue visitEnumField(FieldNode field) {
            Space prefix = whitespace();

            List<J.Annotation> annotations = visitAndGetAnnotations(field, this);

            Space namePrefix = whitespace();
            String enumName = skip(field.getName());

            J.Identifier name = new J.Identifier(randomId(), namePrefix, Markers.EMPTY, emptyList(), enumName, typeMapping.type(field.getType()), typeMapping.variableType(field));

            // Groovy 4 represents enum constants with anonymous class bodies by appending a
            // ClassExpression as the last element of the ListExpression initializer
            InnerClassNode anonymousClassNode = null;
            if (field.getInitialExpression() instanceof ListExpression) {
                ListExpression listExpr = (ListExpression) field.getInitialExpression();
                List<org.codehaus.groovy.ast.expr.Expression> allExprs = listExpr.getExpressions();
                if (!allExprs.isEmpty() && allExprs.get(allExprs.size() - 1) instanceof ClassExpression) {
                    ClassExpression classExpr = (ClassExpression) allExprs.get(allExprs.size() - 1);
                    if (classExpr.getType() instanceof InnerClassNode && ((InnerClassNode) classExpr.getType()).isAnonymous()) {
                        anonymousClassNode = (InnerClassNode) classExpr.getType();
                    }
                }
            }

            J.NewClass initializer = null;
            if (sourceStartsWith("(")) {
                Space prefixNewClass = whitespace();
                skip("(");
                RewriteGroovyVisitor visitor = new RewriteGroovyVisitor(field, this);
                ListExpression arguments = (ListExpression) field.getInitialExpression();
                // Filter out the trailing ClassExpression that represents the anonymous class body
                List<org.codehaus.groovy.ast.expr.Expression> realArgs = anonymousClassNode != null ?
                        arguments.getExpressions().subList(0, arguments.getExpressions().size() - 1) :
                        arguments.getExpressions();
                List<JRightPadded<Expression>> list;
                if (realArgs.isEmpty()) {
                    list = singletonList(JRightPadded.build((Expression) new J.Empty(randomId(), sourceBefore(")"), Markers.EMPTY)));
                } else {
                    list = visitor.convertAll(realArgs, n -> sourceBefore(","), n -> whitespace(), n -> {
                        if (n == realArgs.get(realArgs.size() - 1) && source.charAt(cursor) == ',') {
                            cursor++;
                            return Markers.build(singleton(new TrailingComma(randomId(), whitespace())));
                        }
                        return Markers.EMPTY;
                    });
                    skip(")");
                }

                MethodNode ctor = null;
                for (ConstructorNode constructor : field.getOwner().getDeclaredConstructors()) {
                    if (constructor.getParameters().length == realArgs.size()) {
                        ctor = constructor;
                    }
                }

                J.Block body = anonymousClassNode != null ? visitClassBlock(anonymousClassNode) : null;
                initializer = new J.NewClass(randomId(), prefixNewClass, Markers.EMPTY, null, EMPTY, null, JContainer.build(list), body, typeMapping.methodType(ctor));
            } else if (anonymousClassNode != null) {
                // Enum constant with anonymous body but no constructor args, e.g. `A2 { ... }`
                MethodNode ctor = null;
                for (ConstructorNode constructor : field.getOwner().getDeclaredConstructors()) {
                    if (constructor.getParameters().length == 0) {
                        ctor = constructor;
                    }
                }
                JContainer<Expression> args = JContainer.<Expression>empty()
                        .withMarkers(Markers.build(singleton(new OmitParentheses(randomId()))));
                J.Block body = visitClassBlock(anonymousClassNode);
                initializer = new J.NewClass(randomId(), EMPTY, Markers.EMPTY, null, EMPTY, null, args, body, typeMapping.methodType(ctor));
            }

            return new J.EnumValue(randomId(), prefix, Markers.EMPTY, annotations, name, initializer);
        }

        private void visitVariableField(FieldNode field) {
            RewriteGroovyVisitor visitor = new RewriteGroovyVisitor(field, this);

            // Groovy emits a separate FieldNode per variable in a multi-variable declaration (e.g. `final String a, b`);
            // continuation fields have no modifiers or type keyword in the source, so skip past just the comma.
            Optional<MultiVariable> multiVariable = visitor.maybeMultiVariable();
            ModifierResults modifierResults = multiVariable.isPresent() ?
                    new ModifierResults(emptyList(), emptyList(), emptyList()) :
                    visitModifiersAndAnnotations(field, this);
            TypeTree typeExpr;
            if (field.isDynamicTyped()) {
                // Annotations after the modifiers of an untyped field annotate its implicit type
                typeExpr = modifierResults.getTrailingAnnotations().isEmpty() ? null :
                        modifierResults.annotate(new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), "", typeMapping.type(field.getOriginType()), null));
            } else if (multiVariable.isPresent()) {
                typeExpr = new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), "", typeMapping.type(field.getOriginType()), null);
            } else {
                typeExpr = modifierResults.annotate(visitTypeTree(field.getOriginType()));
            }

            J.Identifier name = new J.Identifier(randomId(), sourceBefore(field.getName()), Markers.EMPTY,
                    emptyList(), field.getName(), typeMapping.type(field.getOriginType()), typeMapping.variableType(field));

            J.VariableDeclarations.NamedVariable namedVariable = new J.VariableDeclarations.NamedVariable(
                    randomId(),
                    name.getPrefix(),
                    Markers.EMPTY,
                    name.withPrefix(EMPTY),
                    emptyList(),
                    null,
                    typeMapping.variableType(field)
            );

            if (field.getInitialExpression() != null && !(field.getInitialExpression() instanceof EmptyExpression)) {
                Space beforeAssign = sourceBefore("=");
                Expression initializer = visitor.doVisit(field.getInitialExpression());
                namedVariable = namedVariable.getPadding().withInitializer(padLeft(beforeAssign, initializer));
            }

            J.VariableDeclarations variableDeclarations = new J.VariableDeclarations(
                    randomId(),
                    EMPTY,
                    multiVariable.<Markers>map(mv -> Markers.build(singleton(mv))).orElse(Markers.EMPTY),
                    modifierResults.getLeadingAnnotations(),
                    modifierResults.getModifiers(),
                    typeExpr,
                    null,
                    singletonList(JRightPadded.build(namedVariable))
            );

            queue.add(variableDeclarations);
        }

        @Override
        protected void visitAnnotation(AnnotationNode annotation) {
            GroovyParserVisitor.this.visitAnnotation(annotation, this);
        }

        @Override
        public void visitMethod(MethodNode method) {
            enclosingMethods.push(method);
            try {
                visitMethodDeclaration(method);
            } finally {
                enclosingMethods.pop();
            }
        }

        private void visitMethodDeclaration(MethodNode method) {
            Space fmt = whitespace();

            ModifierResults modifierResults = visitModifiersAndAnnotations(method, this);
            List<J.Annotation> nameAnnotations = emptyList();
            boolean isConstructorOfEnum = false;
            boolean isConstructorOfInnerNonStaticClass = false;
            J.TypeParameters typeParameters = null;
            if (method.getGenericsTypes() != null) {
                Space prefix = sourceBefore("<");
                GenericsType[] genericsTypes = method.getGenericsTypes();
                List<JRightPadded<J.TypeParameter>> typeParametersList = new ArrayList<>(genericsTypes.length);
                for (int i = 0; i < genericsTypes.length; i++) {
                    typeParametersList.add(JRightPadded.build(visitTypeParameter(genericsTypes[i]))
                            .withAfter(i < genericsTypes.length - 1 ? sourceBefore(",") : sourceBefore(">")));
                }
                typeParameters = new J.TypeParameters(randomId(), prefix, Markers.EMPTY, modifierResults.getTrailingAnnotations(), typeParametersList);
            }
            TypeTree returnType = method instanceof ConstructorNode || method.isDynamicReturnType() ? null : visitTypeTree(method.getReturnType());
            if (typeParameters == null) {
                if (returnType == null) {
                    nameAnnotations = modifierResults.getTrailingAnnotations();
                } else {
                    returnType = modifierResults.annotate(returnType);
                }
            }

            Space namePrefix = whitespace();
            String methodName;
            if (method instanceof ConstructorNode) {
                // To support special constructors well, the groovy compiler adds extra parameters and statements to the constructor under the hood.
                // In our LST, we don't need this internal logic.
                if (method.getDeclaringClass().isEnum()) {
                    /*
                    For enums, there are two extra parameters and wraps the block in a super call:
                    enum A {                                enum A {
                      A1                                      A1
                      A(String s) {           =>             A(String __str, int __int, String s) {
                        println "ss"          =>                super() { println "ss" }
                      }                                       }
                    }                                       }
                    */
                    isConstructorOfEnum = true;
                } else {
                    /*
                    For Java syntax for non-static inner classes, there's an extra parameter with a reference to its parent class and two statements (ConstructorCallExpression and BlockStatement):
                    class A {                               class A {
                      class B {                               class B {
                        String s                                String s
                        B(String s) {           =>              B(A $p$, String s) {
                                                =>                new Object().this$0 = $p$
                          this.s = s            =>                this.s = s
                        }                                       }
                      }                                       }
                    }
                    See also: https://groovy-lang.org/differences.html#_creating_instances_of_non_static_inner_classes
                    */
                    isConstructorOfInnerNonStaticClass = method.getDeclaringClass() instanceof InnerClassNode && (method.getDeclaringClass().getModifiers() & Modifier.STATIC) == 0;
                }
                methodName = method.getDeclaringClass().getNameWithoutPackage().replaceFirst(".*\\$", "");
            } else if (source.startsWith(method.getName(), cursor)) {
                methodName = method.getName();
            } else {
                // Method name might be in quotes
                String delim = source.charAt(cursor) + "";
                methodName = sourceSubstring(cursor, delim) + delim;
            }
            cursor += methodName.length();
            J.Identifier name = new J.Identifier(randomId(),
                    namePrefix,
                    Markers.EMPTY,
                    emptyList(),
                    methodName,
                    null, null);

            RewriteGroovyVisitor bodyVisitor = new RewriteGroovyVisitor(method, this);

            // Parameter has no visit implementation, so we've got to do this by hand
            Space beforeParen = sourceBefore("(");
            List<JRightPadded<Statement>> params = new ArrayList<>(method.getParameters().length);
            Parameter[] unparsedParams = method.getParameters();
            // For trait methods (which are stored on the synthetic $Trait$Helper class), skip the
            // synthetic first parameter ($self / $static$self) the trait transformation prepends.
            boolean isTraitHelperMethod = method.getDeclaringClass() != null &&
                    method.getDeclaringClass().getName().contains("$Trait$Helper") &&
                    unparsedParams.length > 0 &&
                    ("$self".equals(unparsedParams[0].getName()) || "$static$self".equals(unparsedParams[0].getName()));
            int skipParams = isConstructorOfEnum ? 2 : isConstructorOfInnerNonStaticClass ? 1 : isTraitHelperMethod ? 1 : 0;
            for (int i = skipParams; i < unparsedParams.length; i++) {
                Parameter param = unparsedParams[i];

                ModifierResults paramModifiers = visitModifiersAndAnnotations(param, this);
                TypeTree paramType;
                if (param.isDynamicTyped()) {
                    // Dynamic-typed Groovy params are implicitly java.lang.Object.
                    // param.getType() returns ClassHelper.OBJECT_TYPE; route through
                    // typeMapping.type so the parser's canonical computeClass path
                    // populates the body rather than seeding a ShallowClass.
                    JavaType objectType = typeMapping.type(param.getType());
                    if (sourceStartsWith("java.lang.Object")) {
                        paramType = new J.Identifier(randomId(), whitespace(), Markers.EMPTY, emptyList(), skip(name()), objectType, null);
                    } else {
                        paramType = new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), "", objectType, null);
                    }
                } else {
                    paramType = visitTypeTree(param.getType());
                }

                Space varargs = null;
                if (paramType instanceof J.ArrayType && sourceStartsWith("...")) {
                    int varargStart = indexOfNextNonWhitespace(cursor, source);
                    varargs = format(source, cursor, varargStart);
                    cursor = varargStart + 3;
                }
                paramType = paramModifiers.annotate(paramType);

                JavaType.Variable paramVariableType = declareLocalVariable(param, param.getType());
                JRightPadded<J.VariableDeclarations.NamedVariable> paramName = JRightPadded.build(
                        new J.VariableDeclarations.NamedVariable(randomId(), EMPTY, Markers.EMPTY,
                                new J.Identifier(randomId(), whitespace(), Markers.EMPTY, emptyList(), param.getName(),
                                        paramVariableType == null ? null : paramVariableType.getType(), paramVariableType),
                                emptyList(), null, paramVariableType)
                );
                skip(param.getName());

                org.codehaus.groovy.ast.expr.Expression defaultValue = param.getInitialExpression();
                // A forwarding overload looks like Groovy's generated default, so require `= value` in source
                if (defaultValue == null && isTraitHelperMethod && sourceStartsWith("=")) {
                    // Default values are stripped from parameters by the trait transform: instead of a
                    // parameter initial expression, Groovy generates an overload with one fewer parameter
                    // whose body invokes this method with the default value substituted in. Recover the
                    // default by walking the overload's forwarding call.
                    int origIdx = i - skipParams;
                    String helperName = method.getDeclaringClass().getName();
                    int helperIdx = helperName.indexOf("$Trait$Helper");
                    if (helperIdx > 0) {
                        ClassNode helperClass = method.getDeclaringClass();
                        for (MethodNode overload : helperClass.getMethods(method.getName())) {
                            Parameter[] op = overload.getParameters();
                            int overloadOrigCount = Math.max(0, op.length - skipParams);
                            if (overloadOrigCount != origIdx) {
                                continue;
                            }
                            org.codehaus.groovy.ast.expr.Expression invocation = extractTraitOverloadInvocation(overload, method.getName());
                            if (invocation instanceof MethodCallExpression) {
                                org.codehaus.groovy.ast.expr.Expression args = ((MethodCallExpression) invocation).getArguments();
                                if (args instanceof org.codehaus.groovy.ast.expr.TupleExpression) {
                                    List<org.codehaus.groovy.ast.expr.Expression> exprs =
                                            ((org.codehaus.groovy.ast.expr.TupleExpression) args).getExpressions();
                                    if (origIdx < exprs.size()) {
                                        org.codehaus.groovy.ast.expr.Expression candidate = exprs.get(origIdx);
                                        // The forwarder casts the default to the parameter's declared type;
                                        // unwrap that synthetic cast to print the source-level expression.
                                        if (candidate instanceof CastExpression) {
                                            candidate = ((CastExpression) candidate).getExpression();
                                        }
                                        defaultValue = candidate;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
                if (defaultValue != null) {
                    paramName = paramName.withElement(paramName.getElement().getPadding()
                            .withInitializer(new JLeftPadded<>(
                                    sourceBefore("="),
                                    new RewriteGroovyVisitor(defaultValue, this).doVisit(defaultValue),
                                    Markers.EMPTY)));
                }
                Space rightPad = sourceBefore(i == unparsedParams.length - 1 ? ")" : ",");

                params.add(JRightPadded.build((Statement) new J.VariableDeclarations(randomId(), EMPTY,
                        Markers.EMPTY, paramModifiers.getLeadingAnnotations(), paramModifiers.getModifiers(), paramType,
                        varargs,
                        singletonList(paramName))).withAfter(rightPad));
            }

            if (unparsedParams.length == skipParams) {
                params.add(JRightPadded.build(new J.Empty(randomId(), sourceBefore(")"), Markers.EMPTY)));
            }

            JContainer<NameTree> throws_ = method.getExceptions().length == 0 ? null : JContainer.build(
                    sourceBefore("throws"),
                    bodyVisitor.visitRightPadded(method.getExceptions(), null),
                    Markers.EMPTY
            );

            J.Block body = null;
            if (method.getCode() != null) {
                if (isConstructorOfInnerNonStaticClass) {
                    // Groovy injects a synthetic super() call at index 0 (when the user didn't write one)
                    // and a synthetic `this.this$0 = $p$` BlockStatement at index 1. Keep an explicit
                    // user-written super() call (line number > 0) and skip both synthetic statements.
                    List<org.codehaus.groovy.ast.stmt.Statement> all = ((BlockStatement) method.getCode()).getStatements();
                    List<org.codehaus.groovy.ast.stmt.Statement> visible = new ArrayList<>(all.size());
                    if (!all.isEmpty() && all.get(0).getLineNumber() > 0) {
                        visible.add(all.get(0));
                    }
                    if (all.size() > 2) {
                        visible.addAll(all.subList(2, all.size()));
                    }
                    body = bodyVisitor.doVisit(
                            new BlockStatement(visible, ((BlockStatement) method.getCode()).getVariableScope())
                    );
                } else if (isConstructorOfEnum && ((BlockStatement) method.getCode()).getStatements().size() > 1) {
                    org.codehaus.groovy.ast.stmt.Statement node = ((BlockStatement) method.getCode()).getStatements().get(1);
                    if (node instanceof BlockStatement) {
                        body = bodyVisitor.doVisit(node);
                    } else {
                        body = bodyVisitor.doVisit(method.getCode());
                    }
                } else {
                    List<J.Annotation> annotations = modifierResults.getAllAnnotations();
                    if (annotations.stream().anyMatch(a -> TypeUtils.isOfClassType(a.getAnnotationType().getType(), "groovy.transform.Synchronized"))) {
                        body = bodyVisitor.doVisit(((SynchronizedStatement) method.getCode()).getCode());
                    } else if (annotations.stream().anyMatch(a -> TypeUtils.isOfClassType(a.getAnnotationType().getType(), "groovy.test.NotYetImplemented") ||
                            TypeUtils.isOfClassType(a.getAnnotationType().getType(), "groovy.transform.NotYetImplemented"))) {
                        // The @NotYetImplemented AST transformation wraps the original method body in a TryCatchStatement
                        // followed by a ThrowStatement; unwrap it so source positions align with the original body
                        org.codehaus.groovy.ast.stmt.Statement code = method.getCode();
                        if (code instanceof BlockStatement && !((BlockStatement) code).getStatements().isEmpty() &&
                                ((BlockStatement) code).getStatements().get(0) instanceof TryCatchStatement) {
                            body = bodyVisitor.doVisit(((TryCatchStatement) ((BlockStatement) code).getStatements().get(0)).getTryStatement());
                        } else {
                            body = bodyVisitor.doVisit(method.getCode());
                        }
                    } else if (annotations.stream().anyMatch(a -> TypeUtils.isOfClassType(a.getAnnotationType().getType(), "groovy.transform.Memoized"))) {
                        // The @Memoized AST transformation moves the original body into a synthetic
                        // `memoizedMethodPriv$<name>` method (optionally prefixed with `_` on naming collisions)
                        // and replaces the original method body with cache-lookup logic that has no source
                        // positions. Find the private helper and visit its body so source positions align.
                        MethodNode original = findMemoizedOriginalMethod(method);
                        body = bodyVisitor.doVisit(original != null ? original.getCode() : method.getCode());
                    } else {
                        body = bodyVisitor.doVisit(method.getCode());
                    }
                }
            }

            queue.add(new J.MethodDeclaration(
                    randomId(), fmt,
                    Markers.EMPTY,
                    modifierResults.getLeadingAnnotations(),
                    modifierResults.getModifiers(),
                    typeParameters,
                    returnType,
                    new J.MethodDeclaration.IdentifierWithAnnotations(name, nameAnnotations),
                    JContainer.build(beforeParen, params, Markers.EMPTY),
                    emptyList(),
                    throws_,
                    body,
                    null,
                    typeMapping.methodType(method)
            ));
        }

        @SuppressWarnings({"ConstantConditions", "unchecked"})
        private <T> T pollQueue() {
            return (T) queue.poll();
        }

        private @Nullable MethodNode findMemoizedOriginalMethod(MethodNode method) {
            String suffix = "memoizedMethodPriv$" + method.getName();
            for (MethodNode candidate : method.getDeclaringClass().getMethods()) {
                String name = candidate.getName();
                int start = 0;
                while (start < name.length() && name.charAt(start) == '_') {
                    start++;
                }
                if (name.substring(start).equals(suffix) &&
                        candidate.getParameters().length == method.getParameters().length) {
                    return candidate;
                }
            }
            return null;
        }
    }

    private class RewriteGroovyVisitor extends CodeVisitorSupport {
        private Cursor nodeCursor;
        private final Queue<Object> queue = new LinkedList<>();
        private final RewriteGroovyClassVisitor classVisitor;

        public RewriteGroovyVisitor(ASTNode root, RewriteGroovyClassVisitor classVisitor) {
            this.nodeCursor = new Cursor(null, root);
            this.classVisitor = classVisitor;
        }

        private <T> T doVisit(ASTNode node) {
            Cursor parent = nodeCursor;
            // a visitor created for a node starts with its cursor on that node
            if (parent.getValue() != node) {
                nodeCursor = new Cursor(parent, node);
            }
            if (node instanceof AnnotationConstantExpression) {
                // AnnotationConstantExpression.visit() walks the inner annotation's members itself,
                // which would re-visit them at the wrong cursor position. Dispatch directly instead.
                queue.add(visitAnnotation((AnnotationNode) ((AnnotationConstantExpression) node).getValue(), classVisitor));
            } else {
                node.visit(this);
            }
            nodeCursor = parent;
            return pollQueue();
        }

        private <T> List<JRightPadded<T>> visitRightPadded(ASTNode[] nodes, @Nullable String afterLast) {
            List<JRightPadded<T>> ts = new ArrayList<>(nodes.length);
            for (int i = 0; i < nodes.length; i++) {
                ASTNode node = nodes[i];
                @SuppressWarnings("unchecked")
                JRightPadded<T> converted = JRightPadded.build(node instanceof ClassNode ? (T) visitTypeTree((ClassNode) node) : doVisit(node));
                if (i == nodes.length - 1) {
                    converted = converted.withAfter(whitespace());
                    if (',' == source.charAt(cursor)) {
                        // In Groovy trailing "," are allowed
                        skip(",");
                        converted = converted.withMarkers(Markers.EMPTY.add(new TrailingComma(randomId(), whitespace())));
                    }
                    ts.add(converted);
                    skip(afterLast);
                } else {
                    ts.add(converted.withAfter(sourceBefore(",")));
                }
            }
            return ts;
        }

        /**
         * The argument whose outermost parentheses the enclosing argument list has already consumed,
         * see {@link #sharesParenthesesWithOnlyArgument(ArgumentListExpression)}. Only
         * {@link #insideParentheses(ASTNode, Function)} needs to know: the other readers of the parentheses level
         * look at the operand of a prefix operator or the key of a map entry, which is never an argument itself,
         * or run on Groovy 2 only, where no argument is recorded here.
         */
        private @Nullable ASTNode argumentSharingArgumentListParentheses;

        private Expression insideParentheses(ASTNode node, Function<Space, Expression> parenthesizedTree) {
            Integer insideParenthesesLevel = getInsideParenthesesLevel(node);
            if (node == argumentSharingArgumentListParentheses) {
                argumentSharingArgumentListParentheses = null;
                if (insideParenthesesLevel != null) {
                    insideParenthesesLevel--;
                }
            }
            if (insideParenthesesLevel != null) {
                Stack<Space> openingParens = openParentheses(insideParenthesesLevel);
                return closeParentheses(openingParens, parenthesizedTree.apply(whitespace()));
            }
            return parenthesizedTree.apply(whitespace());
        }

        private Stack<Space> openParentheses(int level) {
            Stack<Space> openingParens = new Stack<>();
            for (int i = 0; i < level; i++) {
                openingParens.push(sourceBefore("("));
            }
            return openingParens;
        }

        private Expression closeParentheses(Stack<Space> openingParens, Expression tree) {
            Expression parenthesized = tree;
            while (!openingParens.isEmpty()) {
                parenthesized = new J.Parentheses<>(randomId(), openingParens.pop(), Markers.EMPTY,
                        padRight(parenthesized, sourceBefore(")")));
            }
            return parenthesized;
        }

        /**
         * Any statement can carry labels (e.g. Spock's {@code given:}/{@code when:}/{@code then:}),
         * so every statement visitor goes through this.
         */
        private Statement labeled(org.codehaus.groovy.ast.stmt.Statement statement, Supplier<Statement> labeledTree) {
            List<J.Label> labels = null;
            if (statement.getStatementLabels() != null && !statement.getStatementLabels().isEmpty()) {
                labels = new ArrayList<>(statement.getStatementLabels().size());
                // Labels appear in statement.getStatementLabels() in reverse order of their appearance in source code
                // Could iterate over those in reverse order, but feels safer to just take the count and go off source code alone
                for (int i = 0; i < statement.getStatementLabels().size(); i++) {
                    labels.add(new J.Label(randomId(), whitespace(), Markers.EMPTY, JRightPadded.build(
                            new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), name(), null, null)).withAfter(sourceBefore(":")),
                            new J.Empty(randomId(), EMPTY, Markers.EMPTY)));
                }
            }
            Statement s = labeledTree.get();
            if (labels != null) {
                //noinspection ConstantConditions
                return condenseLabels(labels, s);
            }
            return s;
        }

        @Override
        public void visitArrayExpression(ArrayExpression expression) {
            queue.add(insideParentheses(expression, fmt -> {
                skip("new");
                TypeTree typeTree = visitTypeTree(expression.getElementType());
                List<J.ArrayDimension> dimensions = buildNewArrayDimensions(expression);
                JContainer<Expression> initializer = buildNewArrayInitializer(expression);
                return new J.NewArray(randomId(), fmt, Markers.EMPTY, typeTree, dimensions, initializer, typeMapping.type(expression.getElementType()));
            }));
        }

        private JContainer<Expression> buildNewArrayInitializer(ArrayExpression expression) {
            if (expression.getSizeExpression() != null) {
                return null;
            }

            Space fmt = sourceBefore("{");

            List<JRightPadded<Expression>> expressions;
            if (expression.getExpressions().isEmpty()) {
                expressions = singletonList(padRight(new J.Empty(randomId(), sourceBefore("}"), Markers.EMPTY), EMPTY));
            } else {
                expressions = convertAll(expression.getExpressions(), n -> sourceBefore(","), n -> whitespace(), n -> {
                    if (n == expression.getExpression(expression.getExpressions().size() - 1) && source.charAt(cursor) == ',') {
                        cursor++;
                        return Markers.build(singleton(new TrailingComma(randomId(), whitespace())));
                    }
                    return Markers.EMPTY;
                });
                skip("}");
            }

            return JContainer.build(fmt, expressions, Markers.EMPTY);
        }

        private List<J.ArrayDimension> buildNewArrayDimensions(ArrayExpression expression) {
            List<J.ArrayDimension> dimensions = new ArrayList<>();
            for (int i = 0; expression.getSizeExpression() != null && i < expression.getSizeExpression().size(); i++) {
                dimensions.add(new J.ArrayDimension(randomId(), sourceBefore("["), Markers.EMPTY, padRight(doVisit(expression.getSizeExpression().get(i)), sourceBefore("]"))));
            }
            while (true) {
                int beginBracket = indexOfNextNonWhitespace(cursor, source);
                if (beginBracket >= source.length() || source.charAt(beginBracket) != '[') {
                    break;
                }

                int endBracket = indexOfNextNonWhitespace(beginBracket + 1, source);
                dimensions.add(new J.ArrayDimension(randomId(), format(source, cursor, beginBracket), Markers.EMPTY, padRight(new J.Empty(randomId(), format(source, beginBracket + 1, endBracket), Markers.EMPTY), EMPTY)));
                cursor = endBracket + 1;
            }
            return dimensions;
        }

        @Override
        public void visitArgumentlistExpression(ArgumentListExpression expression) {
            List<JRightPadded<Expression>> args = new ArrayList<>(expression.getExpressions().size());

            int saveCursor = cursor;
            Space beforeOpenParen = whitespace();

            boolean hasParentheses = true;
            boolean sharesParentheses = sharesParenthesesWithOnlyArgument(expression);
            if (source.charAt(cursor) == '(' && (sharesParentheses || !startsWithFirstArgument(expression))) {
                if (sharesParentheses) {
                    argumentSharingArgumentListParentheses = expression.getExpression(0);
                }
                skip("(");
            } else {
                hasParentheses = false;
                beforeOpenParen = EMPTY;
                cursor = saveCursor;
            }

            List<org.codehaus.groovy.ast.expr.Expression> unparsedArgs = expression.getExpressions().stream()
                    .filter(GroovyParserVisitor.this::appearsInSource)
                    .collect(toList());
            // If the first parameter to a function is a Map, then groovy allows "named parameters" style invocations, see:
            //     https://docs.groovy-lang.org/latest/html/documentation/#_named_parameters_2
            // When named parameters are in use they may appear before, after, or intermixed with any positional arguments
            if (unparsedArgs.size() > 1 && unparsedArgs.get(0) instanceof MapExpression &&
                    (unparsedArgs.get(0).getLastLineNumber() > unparsedArgs.get(1).getLastLineNumber() ||
                            (unparsedArgs.get(0).getLastLineNumber() == unparsedArgs.get(1).getLastLineNumber() &&
                                    unparsedArgs.get(0).getLastColumnNumber() > unparsedArgs.get(1).getLastColumnNumber()))) {

                // Figure out the source-code ordering of the expressions
                MapExpression namedArgExpressions = (MapExpression) unparsedArgs.get(0);
                unparsedArgs =
                        ListUtils.concatAll(unparsedArgs.subList(1, unparsedArgs.size()), namedArgExpressions.getMapEntryExpressions()).stream()
                                .sorted(Comparator.comparing(ASTNode::getLastLineNumber).thenComparing(ASTNode::getLastColumnNumber))
                                .collect(toList());
            } else if (!unparsedArgs.isEmpty() && unparsedArgs.get(0) instanceof MapExpression) {
                // The map literal may or may not be wrapped in "[]"
                // If it is wrapped in "[]" then this isn't a named arguments situation, and we should not lift the parameters out of the enclosing MapExpression
                saveCursor = cursor;
                whitespace();
                if ('[' != source.charAt(cursor)) {
                    // Bring named parameters out of their containing MapExpression so that they can be parsed correctly
                    MapExpression namedArgExpressions = (MapExpression) unparsedArgs.get(0);
                    unparsedArgs =
                            Stream.concat(
                                            namedArgExpressions.getMapEntryExpressions().stream(),
                                            unparsedArgs.subList(1, unparsedArgs.size()).stream())
                                    .collect(toList());
                }
                cursor = saveCursor;
            }

            if (unparsedArgs.isEmpty()) {
                args.add(JRightPadded.build((Expression) new J.Empty(randomId(), whitespace(), Markers.EMPTY))
                        .withAfter(hasParentheses ? sourceBefore(")") : EMPTY));
            } else {
                boolean lastArgumentsAreAllClosures = endsWithClosures(expression.getExpressions());
                for (int i = 0; i < unparsedArgs.size(); i++) {
                    org.codehaus.groovy.ast.expr.Expression rawArg = unparsedArgs.get(i);
                    Expression exp = doVisit(rawArg);
                    argumentSharingArgumentListParentheses = null;
                    if (!hasParentheses) {
                        exp = exp.withMarkers(exp.getMarkers().add(new OmitParentheses(randomId())));
                    }

                    Space after = EMPTY;
                    Space trailingCommaSuffix = null;
                    if (i == unparsedArgs.size() - 1) {
                        if (hasParentheses) {
                            saveCursor = cursor;
                            after = whitespace();
                            if (source.charAt(cursor) == ',') {
                                skip(",");
                                trailingCommaSuffix = sourceBefore(")");
                            } else {
                                cursor = saveCursor;
                                after = sourceBefore(")");
                            }
                        }
                    } else if (!(exp instanceof J.Lambda && lastArgumentsAreAllClosures && !hasParentheses)) {
                        after = whitespace();
                        saveCursor = cursor;
                        if (source.charAt(cursor) == ',') {
                            // we might have a trailing comma
                            skip(",");
                            trailingCommaSuffix = whitespace();
                        }
                        if (source.charAt(cursor) == ')') {
                            // next argument(s), if they exists, are trailing closures and will have an OmitParentheses marker
                            hasParentheses = false;
                        } else if (trailingCommaSuffix != null) {
                            // we don't have a trailing comma, just a regular comma
                            trailingCommaSuffix = null;
                            cursor = saveCursor;
                        }
                        cursor++;
                    }

                  args.add(newRightPadded(exp, after, trailingCommaSuffix));
                }
            }

            queue.add(JContainer.build(beforeOpenParen, args, Markers.EMPTY));
        }

        /**
         * The range of an argument list starts at its opening parenthesis if it has one. If it starts at the
         * first argument instead, a parenthesis there belongs to that argument, as in the lambda
         * {@code foo (a) -> b} or the command expressions {@code foo (bar 1), 2} and {@code foo (bar 1).baz()}.
         */
        private boolean startsWithFirstArgument(ArgumentListExpression expression) {
            List<org.codehaus.groovy.ast.expr.Expression> arguments = expression.getExpressions();
            return !isOlderThanGroovy3() &&
                    !arguments.isEmpty() &&
                    hasSourceRange(arguments.get(0)) &&
                    appearsInSource(arguments.get(0)) &&
                    pos(arguments.get(0)).equals(pos(expression));
        }

        /**
         * A call without parentheses is not an expression, so Groovy reads {@code foo(bar 1)} as the command
         * expression {@code foo (bar 1)}. The argument list and its only argument then cover the same
         * parentheses, which Groovy also counts in the parentheses level of the argument. They are mapped as
         * the parentheses of the argument list, like those of {@code foo(bar(1))}.
         */
        private boolean sharesParenthesesWithOnlyArgument(ArgumentListExpression expression) {
            if (expression.getExpressions().size() != 1 || !startsWithFirstArgument(expression)) {
                return false;
            }
            org.codehaus.groovy.ast.expr.Expression argument = expression.getExpression(0);
            if (argument.getLastLineNumber() != expression.getLastLineNumber() ||
                    argument.getLastColumnNumber() != expression.getLastColumnNumber()) {
                return false;
            }
            Integer insideParenthesesLevel = getInsideParenthesesLevel(argument);
            return insideParenthesesLevel != null && insideParenthesesLevel > 0;
        }

        public boolean endsWithClosures(List<org.codehaus.groovy.ast.expr.Expression> list) {
            if (!(list.get(list.size() - 1) instanceof ClosureExpression)) {
                return false;
            }

            boolean foundNonClosure = false;
            for (int i = list.size() - 2; i >= 0; i--) {
                if (list.get(i) instanceof ClosureExpression) {
                    if (foundNonClosure) {
                        return false;
                    }
                } else {
                    foundNonClosure = true;
                }
            }

            return true;
        }

        @Override
        public void visitClassExpression(ClassExpression clazz) {
            ClassNode type = clazz.getType();
            queue.add(insideParentheses(clazz, fmt -> {
                Expression target;
                if (type.isArray() || source.charAt(cursor) == '(') {
                    // A class literal can parenthesize its type, as in `(String).class`
                    Stack<Space> openingParens = new Stack<>();
                    while (sourceStartsWith("(")) {
                        openingParens.push(sourceBefore("("));
                    }
                    target = closeParentheses(openingParens, typeTree(type));
                } else {
                    String name = type.getNameWithoutPackage().replace('$', '.');
                    if (!source.startsWith(name, cursor)) {
                        name = type.getUnresolvedName().replace('$', '.');
                    }
                    skip(name);
                    GenericsType[] generics = type.isUsingGenerics() ? type.getGenericsTypes() : null;
                    if (generics != null && generics.length > 0) {
                        J.Identifier ident = new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(),
                                name, typeMapping.type(type), null);
                        target = new J.ParameterizedType(randomId(), EMPTY, Markers.EMPTY, ident,
                                visitTypeParameterizations(generics), typeMapping.type(type));
                    } else {
                        // TypeTree.build gives the intermediate segments of a dotted name fresh ShallowClasses.
                        // The leaf takes its type from the resolved ClassNode.
                        target = TypeTree.build(name, null).withType(typeMapping.type(type));
                    }
                }
                return startsClassLiteral() ? classLiteral(fmt, target, type) : target.withPrefix(fmt);
            }));
        }

        private boolean startsClassLiteral() {
            int afterClass = indexOfNextNonWhitespace(cursor, source) + ".class".length();
            return sourceStartsWith(".class") &&
                   (afterClass >= source.length() || !Character.isJavaIdentifierPart(source.charAt(afterClass)));
        }

        private J.FieldAccess classLiteral(Space prefix, Expression target, ClassNode type) {
            Space beforeDot = sourceBefore(".");
            J.Identifier classIdent = new J.Identifier(randomId(), sourceBefore("class"), Markers.EMPTY, emptyList(), "class", null, null);
            return new J.FieldAccess(randomId(), prefix, Markers.EMPTY, target, padLeft(beforeDot, classIdent), typeMapping.type(type));
        }

        @Override
        public void visitAssertStatement(AssertStatement statement) {
            queue.add(labeled(statement, () -> {
                Space prefix = whitespace();
                skip("assert");
                Expression condition = doVisit(statement.getBooleanExpression());
                JLeftPadded<Expression> message = null;
                Markers markers = Markers.EMPTY;
                if (!(statement.getMessageExpression() instanceof ConstantExpression) || !((ConstantExpression) statement.getMessageExpression()).isNullExpression()) {
                    Space messagePrefix = whitespace();
                    if (cursor < source.length() && source.charAt(cursor) == ',') {
                        skip(",");
                        markers = markers.addIfAbsent(new AssertMessageComma(randomId()));
                    } else {
                        skip(":");
                    }
                    message = padLeft(messagePrefix, doVisit(statement.getMessageExpression()));
                }
                return new J.Assert(randomId(), prefix, markers, condition, message);
            }));
        }

        @Override
        public void visitBinaryExpression(BinaryExpression binary) {
            queue.add(insideParentheses(binary, fmt -> {
                Expression left = doVisit(binary.getLeftExpression());
                Space opPrefix = whitespace();
                boolean assignment = false;
                boolean instanceOf = false;
                J.AssignmentOperation.Type assignOp = null;
                J.Binary.Type binaryOp = null;
                G.Binary.Type gBinaryOp = null;
                boolean nullSafe = false;

                switch (binary.getOperation().getText()) {
                    case "+":
                        binaryOp = J.Binary.Type.Addition;
                        break;
                    case "&&":
                        binaryOp = J.Binary.Type.And;
                        break;
                    case "&":
                        binaryOp = J.Binary.Type.BitAnd;
                        break;
                    case "|":
                        binaryOp = J.Binary.Type.BitOr;
                        break;
                    case "^":
                        binaryOp = J.Binary.Type.BitXor;
                        break;
                    case "/":
                        binaryOp = J.Binary.Type.Division;
                        break;
                    case "==":
                        binaryOp = J.Binary.Type.Equal;
                        break;
                    case ">":
                        binaryOp = J.Binary.Type.GreaterThan;
                        break;
                    case ">=":
                        binaryOp = J.Binary.Type.GreaterThanOrEqual;
                        break;
                    case "<<":
                        binaryOp = J.Binary.Type.LeftShift;
                        break;
                    case "<":
                        binaryOp = J.Binary.Type.LessThan;
                        break;
                    case "<=":
                        binaryOp = J.Binary.Type.LessThanOrEqual;
                        break;
                    case "%":
                        binaryOp = J.Binary.Type.Modulo;
                        break;
                    case "*":
                        binaryOp = J.Binary.Type.Multiplication;
                        break;
                    case "!=":
                        binaryOp = J.Binary.Type.NotEqual;
                        break;
                    case "||":
                        binaryOp = J.Binary.Type.Or;
                        break;
                    case ">>":
                        binaryOp = J.Binary.Type.RightShift;
                        break;
                    case "-":
                        binaryOp = J.Binary.Type.Subtraction;
                        break;
                    case ">>>":
                        binaryOp = J.Binary.Type.UnsignedRightShift;
                        break;
                    case "instanceof":
                        instanceOf = true;
                        break;
                    case "=":
                        assignment = true;
                        break;
                    case "+=":
                        assignOp = J.AssignmentOperation.Type.Addition;
                        break;
                    case "-=":
                        assignOp = J.AssignmentOperation.Type.Subtraction;
                        break;
                    case "&=":
                        assignOp = J.AssignmentOperation.Type.BitAnd;
                        break;
                    case "|=":
                        assignOp = J.AssignmentOperation.Type.BitOr;
                        break;
                    case "^=":
                        assignOp = J.AssignmentOperation.Type.BitXor;
                        break;
                    case "/=":
                        assignOp = J.AssignmentOperation.Type.Division;
                        break;
                    case "<<=":
                        assignOp = J.AssignmentOperation.Type.LeftShift;
                        break;
                    case "%=":
                        assignOp = J.AssignmentOperation.Type.Modulo;
                        break;
                    case "*=":
                        assignOp = J.AssignmentOperation.Type.Multiplication;
                        break;
                    case ">>=":
                        assignOp = J.AssignmentOperation.Type.RightShift;
                        break;
                    case ">>>=":
                        assignOp = J.AssignmentOperation.Type.UnsignedRightShift;
                        break;
                    case "=~":
                        gBinaryOp = G.Binary.Type.Find;
                        break;
                    case "==~":
                        gBinaryOp = G.Binary.Type.Match;
                        break;
                    case "[":
                        gBinaryOp = G.Binary.Type.Access;
                        break;
                    case "?[":
                        gBinaryOp = G.Binary.Type.Access;
                        nullSafe = true;
                        break;
                    case "in":
                        gBinaryOp = G.Binary.Type.In;
                        break;
                    case "!in":
                        gBinaryOp = G.Binary.Type.NotIn;
                        break;
                    case "!instanceof":
                        gBinaryOp = G.Binary.Type.NotInstanceOf;
                        break;
                    case "<=>":
                        gBinaryOp = G.Binary.Type.Spaceship;
                        break;
                    case "?=":
                        gBinaryOp = G.Binary.Type.ElvisAssignment;
                        break;
                    case "**":
                        gBinaryOp = G.Binary.Type.Power;
                        break;
                    case "**=":
                        gBinaryOp = G.Binary.Type.PowerAssignment;
                        break;
                    case "===":
                        gBinaryOp = G.Binary.Type.IdentityEquals;
                        break;
                    case "!==":
                        gBinaryOp = G.Binary.Type.IdentityNotEquals;
                        break;
                }

                cursor += binary.getOperation().getText().length();
                boolean multiIndex = false;
                Expression right;
                if (gBinaryOp == G.Binary.Type.Access && binary.getRightExpression() instanceof ListExpression) {
                    ListExpression indices = (ListExpression) binary.getRightExpression();
                    // A lone spread index is also wrapped in a synthetic list, but Groovy does not
                    // set its wrapped flag or source position.
                    multiIndex = indices.isWrapped() || Boolean.TRUE.equals(indices.getNodeMetaData(NoInlineAnnotationTransformationResolveVisitor.WRAPPED_LIST)) ||
                            indices.getLineNumber() < 0 &&
                            indices.getExpressions().size() == 1 && indices.getExpression(0) instanceof SpreadExpression;
                    if (multiIndex) {
                        // The access expression owns the brackets. Visiting the synthetic list itself
                        // would consume delimiters or parentheses belonging to its first index.
                        right = new G.ListLiteral(randomId(), EMPTY, Markers.EMPTY,
                                JContainer.build(visitRightPadded(indices.getExpressions().toArray(new ASTNode[0]), null)),
                                typeMapping.type(indices.getType()));
                    } else {
                        right = doVisit(indices);
                    }
                } else {
                    right = doVisit(binary.getRightExpression());
                }

                if (assignment) {
                    return new J.Assignment(randomId(), fmt, Markers.EMPTY,
                            left, JLeftPadded.build(right).withBefore(opPrefix),
                            typeMapping.type(binary.getType()));
                } else if (instanceOf) {
                    return new J.InstanceOf(randomId(), fmt, Markers.EMPTY,
                            JRightPadded.build(left).withAfter(opPrefix), right, null,
                            typeMapping.type(binary.getType()), null);
                } else if (assignOp != null) {
                    return new J.AssignmentOperation(randomId(), fmt, Markers.EMPTY,
                            left, JLeftPadded.build(assignOp).withBefore(opPrefix),
                            right, typeMapping.type(binary.getType()));
                } else if (binaryOp != null) {
                    return new J.Binary(randomId(), fmt, Markers.EMPTY,
                            left, JLeftPadded.build(binaryOp).withBefore(opPrefix),
                            right, binaryType(
                                    binaryOp,
                                    operandType(binary.getLeftExpression(), left),
                                    operandType(binary.getRightExpression(), right),
                                    typeMapping.type(binary.getType())));
                } else if (gBinaryOp != null) {
                    Space after = EMPTY;
                    if (gBinaryOp == G.Binary.Type.Access) {
                        after = sourceBefore("]");
                    }
                    Markers markers = multiIndex ? Markers.EMPTY.add(new MultiIndexAccess(randomId())) : Markers.EMPTY;
                    if (nullSafe) {
                        markers = markers.add(new NullSafe(randomId()));
                    }
                    return new G.Binary(randomId(), fmt, markers,
                            left, JLeftPadded.build(gBinaryOp).withBefore(opPrefix),
                            right, after, typeMapping.type(binary.getType()));
                }
                throw new IllegalStateException("Unknown binary expression " + binary.getClass().getSimpleName());
            }));
        }

        @Override
        public void visitBlockStatement(BlockStatement block) {
            queue.add(labeled(block, () -> {
                if (isUnwrappedDesugaredResourceBlock(block)) {
                    // A try-with-resources without a catch or finally clause is desugared by Groovy 4 into a
                    // bare block (rather than being wrapped in a TryCatchStatement like the cases that have a
                    // catch/finally). Re-wrap it so the try-with-resources handling in visitTryCatchFinally applies.
                    BlockStatement wrapper = new BlockStatement();
                    wrapper.addStatement(block);
                    visitTryCatchFinally(new TryCatchStatement(wrapper, EmptyStatement.INSTANCE));
                    return pollQueue();
                }
                Space fmt = EMPTY;
                Space staticInitPadding = EMPTY;
                boolean isStaticInit = sourceStartsWith("static");
                Cursor parentCursor = nodeCursor.getParent();
                Object parent = parentCursor == null ? null : parentCursor.getValue();
                boolean withinClosure = !isLambda(parent) && parent instanceof ClosureExpression ||
                        (parent instanceof ExpressionStatement &&
                                !isLambda(((ExpressionStatement) parent).getExpression()) &&
                                ((ExpressionStatement) parent).getExpression() instanceof ClosureExpression
                        );
                if (isStaticInit) {
                    fmt = sourceBefore("static");
                    staticInitPadding = whitespace();
                    skip("{");
                } else if (!withinClosure) {
                    fmt = sourceBefore("{");
                }
                List<JRightPadded<Statement>> statements = new ArrayList<>(block.getStatements().size());
                List<org.codehaus.groovy.ast.stmt.Statement> blockStatements = block.getStatements();
                for (int i = 0; i < blockStatements.size(); i++) {
                    addEmptyStatements(statements);
                    ASTNode statement = blockStatements.get(i);
                    J expr = doVisit(statement);
                    if (i == blockStatements.size() - 1 && (expr instanceof Expression)) {
                        if (parent instanceof ClosureExpression || (parent instanceof MethodNode &&
                                JavaType.Primitive.Void != typeMapping.type(((MethodNode) parent).getReturnType()))) {
                            expr = new J.Return(randomId(), expr.getPrefix(), Markers.EMPTY,
                                    expr.withPrefix(EMPTY));
                            expr = expr.withMarkers(expr.getMarkers().add(new ImplicitReturn(randomId())));
                        }
                    }

                    JRightPadded<Statement> stat = JRightPadded.build((Statement) expr);
                    int saveCursor = cursor;
                    Space beforeSemicolon = whitespace();
                    if (source.charAt(cursor) == ';') {
                        stat = stat
                                .withMarkers(stat.getMarkers().add(new Semicolon(randomId())))
                                .withAfter(beforeSemicolon);
                        skip(";");
                    } else {
                        cursor = saveCursor;
                    }

                    statements.add(stat);
                }
                addEmptyStatements(statements);
                J.Block result = new J.Block(randomId(), fmt, Markers.EMPTY, new JRightPadded<>(isStaticInit, staticInitPadding, Markers.EMPTY), statements, whitespace());
                if (!withinClosure) {
                    skip("}");
                }
                return result;
            }));
        }

        @Override
        public void visitCatchStatement(CatchStatement node) {
            Space prefix = sourceBefore("catch");
            Space parenPrefix = sourceBefore("(");
            List<J.Modifier> modifiers = getModifiers();

            Parameter param = node.getVariable();
            TypeTree paramType;
            Space paramPrefix = whitespace();
            // Groovy allows catch variables to omit their type, shorthand for being of type java.lang.Exception.
            // Can't use isSynthetic() here because groovy doesn't record the line number on the Parameter.
            // param.getType() is the synthesized ClassNode for Exception; route through typeMapping.type so the
            // parser's canonical computeClass path populates the body rather than seeding a ShallowClass.
            if (Exception.class.getName().equals(param.getType().getName()) &&
                    !source.startsWith("Exception", cursor) &&
                    !source.startsWith("java.lang.Exception", cursor)) {
                paramType = new J.Identifier(randomId(), paramPrefix, Markers.EMPTY, emptyList(), "",
                        typeMapping.type(param.getType()), null);
            } else {
                paramType = visitTypeTree(param.getOriginType()).withPrefix(paramPrefix);
            }

            JavaType.Variable paramVariableType = declareLocalVariable(param, param.getType());
            JRightPadded<J.VariableDeclarations.NamedVariable> paramName = JRightPadded.build(
                    new J.VariableDeclarations.NamedVariable(randomId(), whitespace(), Markers.EMPTY,
                            new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), param.getName(),
                                    paramVariableType == null ? null : paramVariableType.getType(), paramVariableType),
                            emptyList(), null, paramVariableType)
            );
            cursor += param.getName().length();
            Space rightPad = whitespace();
            skip(")");

            Space varDeclPrefix = paramType.getPrefix();
            TypeTree varDeclTypeExpression = paramType.withPrefix(EMPTY);
            if (!modifiers.isEmpty()) {
                varDeclPrefix = modifiers.get(0).getPrefix();
                varDeclTypeExpression = paramType;
                modifiers = ListUtils.mapFirst(modifiers, it -> it.withPrefix(EMPTY));
            }

            JRightPadded<J.VariableDeclarations> variable = JRightPadded.build(new J.VariableDeclarations(randomId(), varDeclPrefix,
                    Markers.EMPTY, emptyList(), modifiers, varDeclTypeExpression,
                    null,
                    singletonList(paramName))
            ).withAfter(rightPad);
            J.ControlParentheses<J.VariableDeclarations> catchControl = new J.ControlParentheses<>(randomId(), parenPrefix, Markers.EMPTY, variable);
            queue.add(new J.Try.Catch(randomId(), prefix, Markers.EMPTY, catchControl, doVisit(node.getCode())));
        }

        private void visitMultiCatchStatement(List<CatchStatement> catchStatements) {
            Space prefix = sourceBefore("catch");
            Space parenPrefix = sourceBefore("(");
            List<J.Modifier> modifiers = getModifiers();

            // Build J.MultiCatch from the exception types of each catch statement
            List<JRightPadded<NameTree>> alternatives = new ArrayList<>(catchStatements.size());
            for (int i = 0; i < catchStatements.size(); i++) {
                Space typePrefix = whitespace();
                TypeTree alt = visitTypeTree(catchStatements.get(i).getVariable().getOriginType()).withPrefix(typePrefix);
                alternatives.add(i < catchStatements.size() - 1 ?
                        padRight(alt, sourceBefore("|")) :
                        JRightPadded.build(alt));
            }
            TypeTree paramType = new J.MultiCatch(randomId(), EMPTY, Markers.EMPTY, alternatives);

            // All catch statements in a multi-catch share the same variable name
            Parameter param = catchStatements.get(0).getVariable();
            // The variable can hold any alternative, so its type is their closest common superclass
            ClassNode commonType = param.getType();
            for (CatchStatement catchStatement : catchStatements) {
                while (commonType != null && !catchStatement.getVariable().getType().isDerivedFrom(commonType)) {
                    commonType = commonType.getSuperClass();
                }
            }
            JavaType.Variable paramVariableType = declareLocalVariable(param,
                    commonType == null ? ClassHelper.make(Throwable.class) : commonType);
            JRightPadded<J.VariableDeclarations.NamedVariable> paramName = JRightPadded.build(
                    new J.VariableDeclarations.NamedVariable(randomId(), whitespace(), Markers.EMPTY,
                            new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), param.getName(),
                                    paramVariableType == null ? null : paramVariableType.getType(), paramVariableType),
                            emptyList(), null, paramVariableType)
            );
            cursor += param.getName().length();
            Space rightPad = whitespace();
            skip(")");

            Space varDeclPrefix = alternatives.get(0).getElement().getPrefix();
            TypeTree varDeclTypeExpression = paramType;
            // Strip prefix from first alternative since it moves to varDecl
            alternatives.set(0, alternatives.get(0).withElement(alternatives.get(0).getElement().withPrefix(EMPTY)));
            if (!modifiers.isEmpty()) {
                varDeclPrefix = modifiers.get(0).getPrefix();
                modifiers = ListUtils.mapFirst(modifiers, it -> it.withPrefix(EMPTY));
            }

            JRightPadded<J.VariableDeclarations> variable = JRightPadded.build(new J.VariableDeclarations(randomId(), varDeclPrefix,
                    Markers.EMPTY, emptyList(), modifiers, varDeclTypeExpression,
                    null,
                    singletonList(paramName))
            ).withAfter(rightPad);
            J.ControlParentheses<J.VariableDeclarations> catchControl = new J.ControlParentheses<>(randomId(), parenPrefix, Markers.EMPTY, variable);
            // Use the code block from the first catch statement (they all share the same block)
            queue.add(new J.Try.Catch(randomId(), prefix, Markers.EMPTY, catchControl, doVisit(catchStatements.get(0).getCode())));
        }

        @Override
        public void visitBreakStatement(BreakStatement statement) {
            queue.add(labeled(statement, () -> new J.Break(randomId(),
                    sourceBefore("break"),
                    Markers.EMPTY,
                    (statement.getLabel() == null) ?
                            null :
                            new J.Identifier(randomId(),
                                    sourceBefore(statement.getLabel()),
                                    Markers.EMPTY, emptyList(), statement.getLabel(), null, null))));
        }

        @Override
        public void visitCaseStatement(CaseStatement statement) {
            Space casePrefix = sourceBefore("case");
            Expression label = doVisit(statement.getExpression());
            // Groovy supports both classic `case X : body` and arrow-style `case X -> body`.
            String separator = arrowOrColonAtCursor();
            J.Case.Type caseType = "->".equals(separator) ? J.Case.Type.Rule : J.Case.Type.Statement;
            List<org.codehaus.groovy.ast.stmt.Statement> bodyStmts = statement.getCode() instanceof EmptyStatement ?
                    emptyList() :
                    ((BlockStatement) statement.getCode()).getStatements();
            // Arrow-style cases compile to a BlockStatement holding a synthetic ReturnStatement; the `return`
            // keyword does not appear in source. Unwrap to the inner expression statement so we don't try to
            // consume the missing keyword.
            if (caseType == J.Case.Type.Rule) {
                bodyStmts = unwrapSyntheticReturns(bodyStmts);
            }
            queue.add(new J.Case(randomId(),
                    casePrefix,
                    Markers.EMPTY,
                    caseType,
                    null,
                    JContainer.build(singletonList(JRightPadded.build(label))),
                    null,
                    null,
                    JContainer.build(sourceBefore(separator), convertStatements(bodyStmts), Markers.EMPTY),
                    null)
            );
        }

        private J.Case visitDefaultCaseStatement(BlockStatement statement) {
            Space defaultPrefix = sourceBefore("default");
            String defaultName = skip("default");
            String separator = arrowOrColonAtCursor();
            J.Case.Type caseType = "->".equals(separator) ? J.Case.Type.Rule : J.Case.Type.Statement;
            List<org.codehaus.groovy.ast.stmt.Statement> bodyStmts = statement.getStatements();
            if (caseType == J.Case.Type.Rule) {
                bodyStmts = unwrapSyntheticReturns(bodyStmts);
            }
            return new J.Case(randomId(),
                    defaultPrefix,
                    Markers.EMPTY,
                    caseType,
                    null,
                    JContainer.build(singletonList(JRightPadded.build(new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), defaultName, null, null)))),
                    null,
                    null,
                    JContainer.build(sourceBefore(separator), convertStatements(bodyStmts), Markers.EMPTY),
                    null
            );
        }

        private List<org.codehaus.groovy.ast.stmt.Statement> unwrapSyntheticReturns(List<org.codehaus.groovy.ast.stmt.Statement> stmts) {
            List<org.codehaus.groovy.ast.stmt.Statement> out = new ArrayList<>(stmts.size());
            for (org.codehaus.groovy.ast.stmt.Statement s : stmts) {
                if (s instanceof org.codehaus.groovy.ast.stmt.ReturnStatement) {
                    org.codehaus.groovy.ast.expr.Expression expr =
                            ((org.codehaus.groovy.ast.stmt.ReturnStatement) s).getExpression();
                    org.codehaus.groovy.ast.stmt.ExpressionStatement wrapped = new org.codehaus.groovy.ast.stmt.ExpressionStatement(expr);
                    wrapped.setSourcePosition(s);
                    out.add(wrapped);
                } else {
                    out.add(s);
                }
            }
            return out;
        }

        private String arrowOrColonAtCursor() {
            int probe = cursor;
            while (probe < source.length() && Character.isWhitespace(source.charAt(probe))) {
                probe++;
            }
            if (probe + 1 < source.length() && source.charAt(probe) == '-' && source.charAt(probe + 1) == '>') {
                return "->";
            }
            return ":";
        }

        @Override
        public void visitCastExpression(CastExpression cast) {
            queue.add(insideParentheses(cast, prefix -> {
                // Java-style cast "(type)object" vs groovy-style cast "object as type".
                // Can't detect by looking at cursor character because the expression
                // itself may start with '(' (e.g. "(foo as Bar).name as Set").
                if (!cast.isCoerce()) {
                    skip("(");
                    return new J.TypeCast(randomId(), prefix, Markers.EMPTY,
                            new J.ControlParentheses<>(randomId(), EMPTY, Markers.EMPTY,
                                    new JRightPadded<>(visitTypeTree(cast.getType()), sourceBefore(")"), Markers.EMPTY)
                            ),
                            doVisit(cast.getExpression()));
                } else {
                    Expression expr = doVisit(cast.getExpression());
                    Space asPrefix = sourceBefore("as");

                    return new J.TypeCast(randomId(), prefix, new Markers(randomId(), singletonList(new AsStyleTypeCast(randomId()))),
                            new J.ControlParentheses<>(randomId(), EMPTY, Markers.EMPTY,
                                    new JRightPadded<>(visitTypeTree(cast.getType()), asPrefix, Markers.EMPTY)),
                            expr);
                }
            }));
        }

        @Override
        public void visitClosureExpression(ClosureExpression expression) {
            queue.add(insideParentheses(expression, fmt -> {
                LambdaStyle ls = new LambdaStyle(randomId(), isLambda(expression), true);
                boolean parenthesized = false;
                if (source.charAt(cursor) == '(') {
                    parenthesized = true;
                    skip("(");
                } else if (source.charAt(cursor) == '{') {
                    skip("{");
                }
                JavaType closureType = typeMapping.type(staticType(expression));
                List<JRightPadded<J>> paramExprs;
                if (expression.getParameters() != null && expression.getParameters().length > 0) {
                    paramExprs = new ArrayList<>(expression.getParameters().length);
                    Parameter[] parameters = expression.getParameters();
                    for (int i = 0; i < parameters.length; i++) {
                        Parameter p = parameters[i];
                        JavaType type = typeMapping.type(staticType(p));
                        Space varDeclPrefix = whitespace();
                        ModifierResults paramModifiers = visitModifiersAndAnnotations(p, classVisitor);
                        TypeTree paramType = null;
                        if (!p.isDynamicTyped()) {
                            paramType = paramModifiers.annotate(visitTypeTree(p.getType()));
                        } else if (!paramModifiers.getTrailingAnnotations().isEmpty()) {
                            // Annotations after the modifiers of an untyped parameter annotate its implicit type
                            paramType = paramModifiers.annotate(new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), "", type, null));
                        }
                        Space varargs = sourceStartsWith("...") ? sourceBefore("...") : null;
                        JavaType.Variable paramVariableType = declareLocalVariable(p, staticType(p));
                        JRightPadded<J.VariableDeclarations.NamedVariable> paramName = JRightPadded.build(
                                new J.VariableDeclarations.NamedVariable(randomId(), sourceBefore(p.getName()), Markers.EMPTY,
                                        new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), p.getName(), type, paramVariableType),
                                        emptyList(), null, paramVariableType)
                        );
                        org.codehaus.groovy.ast.expr.Expression defaultValue = p.getInitialExpression();
                        if (defaultValue != null) {
                            paramName = paramName.withElement(paramName.getElement().getPadding()
                                    .withInitializer(new JLeftPadded<>(
                                            sourceBefore("="),
                                            doVisit(defaultValue),
                                            Markers.EMPTY)));
                        }
                        J expr = new J.VariableDeclarations(randomId(), varDeclPrefix, Markers.EMPTY,
                                paramModifiers.getLeadingAnnotations(), paramModifiers.getModifiers(), paramType,
                                varargs,
                                singletonList(paramName));
                        JRightPadded<J> param = JRightPadded.build(expr);
                        if (i != parameters.length - 1) {
                            param = param.withAfter(sourceBefore(","));
                        } else {
                            param = param.withAfter(whitespace());
                        }
                        paramExprs.add(param);
                    }
                } else {
                    Space argPrefix = EMPTY;
                    if (parenthesized) {
                        argPrefix = whitespace();
                    }
                    paramExprs = singletonList(JRightPadded.build(new J.Empty(randomId(), argPrefix, Markers.EMPTY)));
                }
                if (parenthesized) {
                    cursor += 1;
                }
                J.Lambda.Parameters params = new J.Lambda.Parameters(randomId(), EMPTY, Markers.EMPTY, parenthesized, paramExprs);
                int saveCursor = cursor;
                Space arrowPrefix = whitespace();
                if (source.startsWith("->", cursor)) {
                    skip("->");
                } else {
                    ls = ls.withArrow(false);
                    cursor = saveCursor;
                    arrowPrefix = EMPTY;
                }
                J body = doVisit(expression.getCode());
                if (cursor < source.length() && source.charAt(cursor) == '}') {
                    skip("}");
                }
                return new J.Lambda(randomId(), fmt, Markers.build(singleton(ls)), params,
                        arrowPrefix,
                        body,
                        closureType);
            }));
        }

        @Override
        public void visitClosureListExpression(ClosureListExpression closureListExpression) {
            List<org.codehaus.groovy.ast.expr.Expression> expressions = closureListExpression.getExpressions();
            List<JRightPadded<Object>> results = new ArrayList<>(closureListExpression.getExpressions().size());
            for (int i = 0, expressionsSize = expressions.size(); i < expressionsSize; i++) {
                results.add(JRightPadded.build(doVisit(expressions.get(i))).withAfter(whitespace()));
                if (i < expressionsSize - 1) {
                    cursor++; // "," or ";" (a for-loop uses a ClosureListExpression)
                }
            }
            queue.add(results);
        }

        @Override
        public void visitConstantExpression(ConstantExpression expression) {
            // A @Field declaration's placeholder
            FieldNode field = scriptFields.get(indexOfNextNonWhitespace(cursor, source));
            if (field != null) {
                classVisitor.visitField(field);
                queue.add(classVisitor.pollQueue());
                return;
            }

            queue.add(insideParentheses(expression, fmt -> {
                JavaType.Primitive jType;
                // The unaryPlus is not included in the expression and must be handled through the source.
                String text = expression.getText();
                Object value = expression.getValue();
                ClassNode type = expression.getType();
                if (type == ClassHelper.BigDecimal_TYPE) {
                    // TODO: Proper support for BigDecimal literals
                    jType = JavaType.Primitive.Double;
                    value = ((BigDecimal) value).doubleValue();
                } else if (type == ClassHelper.BigInteger_TYPE) {
                    // A long holds a BigInteger within 64 bits, and no primitive holds a wider one.
                    BigInteger bigInteger = (BigInteger) value;
                    if (bigInteger.bitLength() < 64) {
                        jType = JavaType.Primitive.Long;
                        value = bigInteger.longValue();
                    } else {
                        jType = JavaType.Primitive.None;
                    }
                } else if (type == ClassHelper.boolean_TYPE) {
                    jType = JavaType.Primitive.Boolean;
                } else if (type == ClassHelper.byte_TYPE) {
                    jType = JavaType.Primitive.Byte;
                } else if (type == ClassHelper.char_TYPE) {
                    jType = JavaType.Primitive.Char;
                } else if (type == ClassHelper.double_TYPE || Double.class.getName().equals(type.getName())) {
                    jType = JavaType.Primitive.Double;
                } else if (type == ClassHelper.float_TYPE || Float.class.getName().equals(type.getName())) {
                    jType = JavaType.Primitive.Float;
                } else if (type == ClassHelper.int_TYPE || Integer.class.getName().equals(type.getName())) {
                    jType = JavaType.Primitive.Int;
                } else if (type == ClassHelper.long_TYPE || Long.class.getName().equals(type.getName())) {
                    jType = JavaType.Primitive.Long;
                } else if (type == ClassHelper.short_TYPE || Short.class.getName().equals(type.getName())) {
                    jType = JavaType.Primitive.Short;
                } else if (type == ClassHelper.STRING_TYPE) {
                    jType = JavaType.Primitive.String;
                    Delimiter delimiter = getDelimiter(expression, cursor);
                    if (delimiter != null) {
                        // value is decoded per this delimiter's escaping rules; the source supplies the spelling
                        text = delimiter.open + sourceSubstring(cursor + delimiter.open.length(), delimiter.close) + delimiter.close;
                    }
                } else if (expression.isNullExpression()) {
                    if (source.startsWith("null", cursor)) {
                        text = "null";
                    } else {
                        text = "";
                    }
                    jType = JavaType.Primitive.Null;
                } else {
                    throw new IllegalStateException("Unexpected constant type: " + type);
                }

                // Get the string literal from the source, as numeric literals may have a unary operator, underscores, dots and can be followed by "L", "f", or "d"
                if (jType == JavaType.Primitive.Int || jType == JavaType.Primitive.Long || jType == JavaType.Primitive.Float || jType == JavaType.Primitive.Double ||
                    type == ClassHelper.BigInteger_TYPE) {
                    int i = cursor;
                    if (source.charAt(cursor) == '-' || source.charAt(cursor) == '+') {
                        i = indexOfNextNonWhitespace(cursor + 1, source);
                    }
                    // in a hex literal, e is a digit rather than an exponent marker
                    boolean hex = source.startsWith("0x", i) || source.startsWith("0X", i);
                    for (; i < source.length(); i++) {
                        char c = source.charAt(i);
                        if (!(isJavaIdentifierPart(c) || (c == '.' && isDigitAt(i + 1)) || (!hex && isExponentSign(i)))) {
                            break;
                        }
                    }
                    text = source.substring(cursor, i);
                }

                skip(text);
                return new J.Literal(randomId(), fmt, Markers.EMPTY, value, text, null, jType);
            }));
        }

        @Override
        public void visitConstructorCallExpression(ConstructorCallExpression ctor) {
            queue.add(insideParentheses(ctor, fmt -> {
                if (ctor.getType() == ClassNode.SUPER || ctor.getType() == ClassNode.THIS) {
                    MethodNode methodNode = (MethodNode) ctor.getNodeMetaData().get(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
                    return new J.MethodInvocation(
                            randomId(),
                            fmt,
                            Markers.EMPTY,
                            null,
                            null,
                            new J.Identifier(randomId(),
                                    EMPTY,
                                    Markers.EMPTY,
                                    emptyList(),
                                    skip(ctor.getType() == ClassNode.SUPER ? "super" : "this"),
                                    null,
                                    null
                            ),
                            doVisit(ctor.getArguments()),
                            typeMapping.methodType(methodNode)
                    );
                }

                skip("new");
                TypeTree clazz = visitTypeTree(ctor.getType(), isInferred(ctor));
                JContainer<Expression> args = doVisit(ctor.getArguments());
                J.Block body = null;
                if (ctor.isUsingAnonymousInnerClass() && ctor.getType() instanceof InnerClassNode) {
                    body = classVisitor.visitClassBlock(ctor.getType());
                }
                MethodNode methodNode = (MethodNode) ctor.getNodeMetaData().get(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
                return new J.NewClass(randomId(), fmt, Markers.EMPTY, null, EMPTY,
                        clazz, args, body, typeMapping.methodType(methodNode));
            }));
        }

        @Override
        public void visitContinueStatement(ContinueStatement statement) {
            queue.add(labeled(statement, () -> new J.Continue(randomId(),
                    sourceBefore("continue"),
                    Markers.EMPTY,
                    (statement.getLabel() == null) ?
                            null :
                            new J.Identifier(randomId(),
                                    sourceBefore(statement.getLabel()),
                                    Markers.EMPTY, emptyList(), statement.getLabel(), null, null))));
        }

        @Override
        public void visitNotExpression(NotExpression expression) {
            visitPrefixOperator(expression, "!", J.Unary.Type.Not, expression.getExpression());
        }

        @Override
        public void visitUnaryMinusExpression(UnaryMinusExpression expression) {
            visitPrefixOperator(expression, "-", J.Unary.Type.Negative, expression.getExpression());
        }

        @Override
        public void visitUnaryPlusExpression(UnaryPlusExpression expression) {
            visitPrefixOperator(expression, "+", J.Unary.Type.Positive, expression.getExpression());
        }

        @Override
        public void visitBitwiseNegationExpression(BitwiseNegationExpression expression) {
            int operator = indexOfNextNonWhitespace(cursor, source);
            while (source.charAt(operator) == '(') {
                operator = indexOfNextNonWhitespace(operator + 1, source);
            }
            Delimiter delimiter = getDelimiter(expression.getExpression(), operator);
            if (delimiter != null && delimiter.open.startsWith("~")) {
                // The pattern operator is part of the string literal's delimiter
                queue.add(insideParentheses(expression, fmt -> {
                    Expression pattern = doVisit(expression.getExpression());
                    return pattern.withPrefix(fmt.withWhitespace(fmt.getWhitespace() + pattern.getPrefix().getWhitespace()));
                }));
            } else {
                visitPrefixOperator(expression, "~", J.Unary.Type.Complement, expression.getExpression());
            }
        }

        private void visitPrefixOperator(org.codehaus.groovy.ast.expr.Expression expression, String operator,
                                         J.Unary.Type type, org.codehaus.groovy.ast.expr.Expression operand) {
            queue.add(insideParentheses(expression, fmt -> {
                skip(operator);
                JLeftPadded<J.Unary.Type> op = padLeft(EMPTY, type);
                // Groovy 3+ does not set _INSIDE_PARENTHESES_LEVEL on PropertyExpression / MethodCallExpression,
                // so when the operator directly wraps such an expression in parentheses, detect the parentheses from the source.
                int savedCursor = cursor;
                Space beforeParen = whitespace();
                Expression expr;
                if (cursor < source.length() && source.charAt(cursor) == '(' && getInsideParenthesesLevel(operand) == null) {
                    skip("(");
                    Expression inner = doVisit(operand);
                    expr = new J.Parentheses<>(randomId(), beforeParen, Markers.EMPTY,
                            JRightPadded.build((J) inner).withAfter(sourceBefore(")")));
                } else {
                    cursor = savedCursor;
                    expr = doVisit(operand);
                }
                return new J.Unary(randomId(), fmt, Markers.EMPTY, op, expr, typeMapping.type(staticType(expression)));
            }));
        }

        @Override
        public void visitDeclarationExpression(DeclarationExpression expression) {
            Space prefix = whitespace();
            Optional<MultiVariable> multiVariable = maybeMultiVariable();
            ModifierResults modifierResults = visitModifiersAndAnnotations(expression, classVisitor);

            if (expression.isMultipleAssignmentDeclaration()) {
                // def (a, b, c) = expr
                TupleExpression tuple = expression.getTupleExpression();
                List<org.codehaus.groovy.ast.expr.Expression> tupleExpressions = tuple.getExpressions();

                VariableExpression firstVar = (VariableExpression) tupleExpressions.get(0);
                TypeTree typeExpr = modifierResults.annotate(visitVariableExpressionType(firstVar));

                List<VariableExpression> tupleVarExprs = tupleExpressions.stream()
                        .map(e -> (VariableExpression) e)
                        .collect(toList());
                G.TupleExpression tupleDeclarator = parseTupleExpression(tupleVarExprs);

                J.VariableDeclarations.NamedVariable namedVariable = new J.VariableDeclarations.NamedVariable(
                        randomId(), EMPTY, Markers.EMPTY,
                        tupleDeclarator, emptyList(), null, null);

                if (!(expression.getRightExpression() instanceof EmptyExpression)) {
                    Space beforeAssign = sourceBefore("=");
                    Expression initializer = doVisit(expression.getRightExpression());
                    namedVariable = namedVariable.getPadding().withInitializer(padLeft(beforeAssign, initializer));
                }

                J.VariableDeclarations variableDeclarations = new J.VariableDeclarations(
                        randomId(), prefix, Markers.EMPTY, modifierResults.getLeadingAnnotations(), modifierResults.getModifiers(),
                        typeExpr, null, singletonList(JRightPadded.build(namedVariable)));
                queue.add(variableDeclarations);
                return;
            }

            TypeTree typeExpr = modifierResults.annotate(visitVariableExpressionType(expression.getVariableExpression()));

            J.VariableDeclarations.NamedVariable namedVariable;
            if (expression.isMultipleAssignmentDeclaration()) {
                // def (a, b) = [1, 2]
                throw new UnsupportedOperationException("Parsing multiple assignment (e.g.: def (a, b) = [1, 2]) is not implemented");
            } else {
                JavaType.Variable variableType = declareLocalVariable(expression.getVariableExpression(),
                        declaredType(expression.getVariableExpression()));
                J.Identifier name = doVisit(expression.getVariableExpression());
                namedVariable = new J.VariableDeclarations.NamedVariable(
                        randomId(),
                        name.getPrefix(),
                        Markers.EMPTY,
                        name.withPrefix(EMPTY),
                        emptyList(),
                        null,
                        variableType
                );
            }

            // @BaseScript adds a synthetic `= this` initializer
            if (!(expression.getRightExpression() instanceof EmptyExpression) &&
                (!isSynthetic(expression.getRightExpression()) || isTraitSelfRewrite(expression.getRightExpression()))) {
                Space beforeAssign = sourceBefore("=");
                Expression initializer = doVisit(expression.getRightExpression());
                namedVariable = namedVariable.getPadding().withInitializer(padLeft(beforeAssign, initializer));
            }

            J.VariableDeclarations variableDeclarations = new J.VariableDeclarations(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    modifierResults.getLeadingAnnotations(),
                    modifierResults.getModifiers(),
                    typeExpr,
                    null,
                    singletonList(JRightPadded.build(namedVariable))
            );
            if (multiVariable.isPresent()) {
                variableDeclarations = variableDeclarations.withMarkers(variableDeclarations.getMarkers().add(multiVariable.get()));
            }

            queue.add(variableDeclarations);
        }

        private Optional<MultiVariable> maybeMultiVariable() {
            int saveCursor = cursor;
            Space commaPrefix = whitespace();
            if (source.startsWith(",", cursor)) {
                skip(",");
                return Optional.of(new MultiVariable(randomId(), commaPrefix));
            }
            cursor = saveCursor;
            return Optional.empty();
        }

        @Override
        public void visitEmptyExpression(EmptyExpression expression) {
            queue.add(new J.Empty(randomId(), EMPTY, Markers.EMPTY));
        }

        @Override
        public void visitExpressionStatement(ExpressionStatement statement) {
            queue.add(labeled(statement, () -> {
                super.visitExpressionStatement(statement);
                Object e = queue.poll();
                if (e instanceof Statement) {
                    return (Statement) e;
                }
                return new G.ExpressionStatement(randomId(), (Expression) e);
            }));
        }

        Statement condenseLabels(List<J.Label> labels, Statement s) {
            if (labels.isEmpty()) {
                return s;
            }
            return labels.get(0).withStatement(condenseLabels(labels.subList(1, labels.size()), s));
        }

        @SuppressWarnings("unchecked")
        @Override
        public void visitForLoop(ForStatement forLoop) {
            queue.add(labeled(forLoop, () -> {
                Space prefix = sourceBefore("for");
                Space controlFmt = sourceBefore("(");
                if (forLoop.getCollectionExpression() instanceof ClosureListExpression) {
                    List<JRightPadded<?>> controls = doVisit(forLoop.getCollectionExpression());
                    // There will always be exactly three elements in a for loop's ClosureListExpression
                    List<JRightPadded<Statement>> init = controls.get(0).getElement() instanceof List ?
                            (List<JRightPadded<Statement>>) controls.get(0).getElement() :
                            singletonList((JRightPadded<Statement>) controls.get(0));

                    JRightPadded<Expression> condition = (JRightPadded<Expression>) controls.get(1);

                    List<JRightPadded<Statement>> update = controls.get(2).getElement() instanceof List ?
                            (List<JRightPadded<Statement>>) controls.get(2).getElement() :
                            singletonList((JRightPadded<Statement>) controls.get(2));
                    skip(")");

                    return new J.ForLoop(randomId(), prefix, Markers.EMPTY,
                            new J.ForLoop.Control(randomId(), controlFmt,
                                    Markers.EMPTY, init, condition, update),
                            JRightPadded.build(visitBody(forLoop.getLoopBlock())));
                } else {
                    Parameter param = forLoop.getVariable();
                    Space paramFmt = whitespace();
                    List<J.Modifier> modifiers = getModifiers();
                    TypeTree paramType = param.getOriginType().getColumnNumber() >= 0 ? visitTypeTree(param.getOriginType()) : null;
                    JavaType.Variable paramVariableType = declareLocalVariable(param, staticType(param));
                    JRightPadded<J.VariableDeclarations.NamedVariable> paramName = JRightPadded.build(
                            new J.VariableDeclarations.NamedVariable(randomId(), whitespace(), Markers.EMPTY,
                                    new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), param.getName(),
                                            paramVariableType == null ? null : paramVariableType.getType(), paramVariableType),
                                    emptyList(), null, paramVariableType)
                    );
                    cursor += param.getName().length();
                    Space rightPad = whitespace();
                    Markers forEachMarkers = Markers.EMPTY;
                    if (source.charAt(cursor) == ':') {
                        skip(":");
                    } else {
                        skip("in");
                        forEachMarkers = forEachMarkers.add(new InStyleForEachLoop(randomId()));
                    }

                    JRightPadded<Statement> variable = JRightPadded.<Statement>build(
                            new J.VariableDeclarations(randomId(), paramFmt, Markers.EMPTY, emptyList(), modifiers, paramType, null, singletonList(paramName))
                    ).withAfter(rightPad);

                    JRightPadded<Expression> iterable = JRightPadded.build((Expression) doVisit(forLoop.getCollectionExpression()))
                            .withAfter(sourceBefore(")"));

                    return new J.ForEachLoop(randomId(), prefix, forEachMarkers,
                            new J.ForEachLoop.Control(randomId(), controlFmt, Markers.EMPTY, variable, iterable),
                            JRightPadded.build(visitBody(forLoop.getLoopBlock())));
                }
            }));
        }

        @Override
        public void visitIfElse(IfStatement ifElse) {
            queue.add(labeled(ifElse, () -> {
                Space fmt = sourceBefore("if");
                J.ControlParentheses<Expression> ifCondition = new J.ControlParentheses<>(randomId(), sourceBefore("("), Markers.EMPTY,
                        JRightPadded.build((Expression) doVisit(ifElse.getBooleanExpression().getExpression())).withAfter(sourceBefore(")")));
                JRightPadded<Statement> then = visitBranch(ifElse.getIfBlock());
                // Groovy has the same empty statement for `else ;` and for no `else` at all
                J.If.Else else_ = ifElse.getElseBlock() instanceof EmptyStatement && !atElse() ? null :
                        new J.If.Else(randomId(), sourceBefore("else"), Markers.EMPTY, visitBranch(ifElse.getElseBlock()));
                return new J.If(randomId(), fmt, Markers.EMPTY, ifCondition, then, else_);
            }));
        }

        @Override
        public void visitGStringExpression(GStringExpression gstring) {
            queue.add(insideParentheses(gstring, fmt -> {
                Delimiter delimiter = getDelimiter(gstring, cursor);
                skip(delimiter.open);

                NavigableMap<LineColumn, org.codehaus.groovy.ast.expr.Expression> sortedByPosition = new TreeMap<>();
                for (ConstantExpression e : gstring.getStrings()) {
                    // There will always be constant expressions before and after any values
                    // No need to represent these empty strings
                    if (!e.getText().isEmpty()) {
                        sortedByPosition.put(pos(e), e);
                    }
                }
                for (org.codehaus.groovy.ast.expr.Expression e : gstring.getValues()) {
                    sortedByPosition.put(pos(e), e);
                }
                List<org.codehaus.groovy.ast.expr.Expression> rawExprs = new ArrayList<>(sortedByPosition.values());
                boolean hasInterpolation = !gstring.getValues().isEmpty();
                List<J> strings = new ArrayList<>(rawExprs.size());
                for (int i = 0; i < rawExprs.size(); i++) {
                    org.codehaus.groovy.ast.expr.Expression e = rawExprs.get(i);
                    if (source.charAt(cursor) == '$') {
                        skip("$");
                        boolean inCurlies = source.charAt(cursor) == '{';
                        if (inCurlies) {
                            skip("{");
                        } else {
                            columnOffset--;
                        }
                        strings.add(new G.GString.Value(randomId(), Markers.EMPTY, visitGStringValue(e), inCurlies ? sourceBefore("}") : EMPTY, inCurlies));
                        if (!inCurlies) {
                            columnOffset++;
                        }
                    } else if (e instanceof ConstantExpression) {
                        String valueSource = hasInterpolation ?
                                readConstantSegmentBeforeNextInterpolation(delimiter) :
                                sourceSubstring(cursor, delimiter.close);
                        strings.add(new J.Literal(randomId(), EMPTY, Markers.EMPTY, ((ConstantExpression) e).getValue(), valueSource, null, JavaType.Primitive.String));
                        skip(valueSource);
                    } else {
                        // Everything should be handled already by the other two code paths, but just in case
                        strings.add(doVisit(e));
                    }
                }

                skip(delimiter.close);
                return new G.GString(randomId(), fmt, Markers.EMPTY, delimiter.open, strings, typeMapping.type(gstring.getType()));
            }));
        }

        private J visitGStringValue(org.codehaus.groovy.ast.expr.Expression value) {
            if (value instanceof ClosureExpression && !sourceStartsWith("{")) {
                J.Lambda closure = doVisit(value);
                // The interpolation owns the closure's braces in `${ -> value }`.
                cursor--;
                return closure.withMarkers(closure.getMarkers().add(new OmitBraces(randomId())));
            }
            // Groovy compiles `${ statement; statement }` into an implicit `{ statement; statement }.call()`
            if (value instanceof MethodCallExpression) {
                MethodCallExpression call = (MethodCallExpression) value;
                if (call.getObjectExpression() instanceof ClosureExpression &&
                        "call".equals(call.getMethodAsString()) &&
                        pos(call).equals(pos(call.getObjectExpression()))) {
                    ClosureExpression closure = (ClosureExpression) call.getObjectExpression();
                    nodeCursor = new Cursor(nodeCursor, closure);
                    J.Block body = doVisit(closure.getCode());
                    nodeCursor = nodeCursor.getParentOrThrow();
                    return body.withMarkers(body.getMarkers().add(new OmitBraces(randomId())));
                }
            }
            return doVisit(value);
        }

        @Override
        public void visitListExpression(ListExpression list) {
            queue.add(insideParentheses(list, fmt -> {
                skip("[");
                if (list.getExpressions().isEmpty()) {
                    return new G.ListLiteral(randomId(), fmt, Markers.EMPTY,
                            JContainer.build(singletonList(new JRightPadded<>(new J.Empty(randomId(), EMPTY, Markers.EMPTY), sourceBefore("]"), Markers.EMPTY))),
                            typeMapping.type(list.getType()));
                } else {
                    return new G.ListLiteral(randomId(), fmt, Markers.EMPTY,
                            JContainer.build(visitRightPadded(list.getExpressions().toArray(new ASTNode[0]), "]")),
                            typeMapping.type(list.getType()));
                }
            }));
        }

        @Override
        public void visitMapEntryExpression(MapEntryExpression expression) {
            Space prefix = whitespace();
            Expression key;
            if (expression.getKeyExpression() instanceof SpreadMapExpression) {
                // Groovy also exposes the spread operand as this entry's value. Visiting the
                // synthetic key would consume that operand twice and lose the '*'.
                skip("*");
                key = new G.Unary(randomId(), EMPTY, Markers.EMPTY,
                        JLeftPadded.build(G.Unary.Type.Spread),
                        new J.Empty(randomId(), EMPTY, Markers.EMPTY), null);
                queue.add(new G.MapEntry(randomId(), prefix, Markers.EMPTY,
                        JRightPadded.build(key).withAfter(sourceBefore(":")),
                        doVisit(expression.getValueExpression()), null));
                return;
            }
            int saveCursor = cursor;
            Space beforeOpenParen = whitespace();
            Integer keyParenLevel = getInsideParenthesesLevel(expression.getKeyExpression());
            if ((keyParenLevel == null || keyParenLevel == 0) &&
                    cursor < source.length() && source.charAt(cursor) == '(') {
                skip("(");
                Expression inner = doVisit(expression.getKeyExpression());
                key = new J.Parentheses<>(randomId(), beforeOpenParen, Markers.EMPTY,
                        JRightPadded.build((J) inner).withAfter(sourceBefore(")")));
            } else {
                cursor = saveCursor;
                key = doVisit(expression.getKeyExpression());
            }
            G.MapEntry mapEntry = new G.MapEntry(randomId(), prefix, Markers.EMPTY,
                    JRightPadded.build(key).withAfter(sourceBefore(":")),
                    doVisit(expression.getValueExpression()),
                    null
            );
            queue.add(mapEntry);
        }

        @Override
        public void visitMapExpression(MapExpression map) {
            queue.add(insideParentheses(map, fmt -> {
                skip("[");
                JContainer<G.MapEntry> entries;
                if (map.getMapEntryExpressions().isEmpty()) {
                    entries = JContainer.build(singletonList(JRightPadded.build(
                            new G.MapEntry(randomId(), whitespace(), Markers.EMPTY,
                                    JRightPadded.build(new J.Empty(randomId(), sourceBefore(":"), Markers.EMPTY)),
                                    new J.Empty(randomId(), sourceBefore("]"), Markers.EMPTY), null))));
                } else {
                    entries = JContainer.build(visitRightPadded(map.getMapEntryExpressions().toArray(new ASTNode[0]), "]"));
                }
                return new G.MapLiteral(randomId(), fmt, Markers.EMPTY, entries, typeMapping.type(map.getType()));
            }));
        }

        @Override
        public void visitMethodCallExpression(MethodCallExpression call) {
            // In a trait, `super.m(args)` becomes `$self.<Trait>trait$super$m(args)`; visit it as written
            String traitSuper = call.getMethodAsString();
            if (traitSuper != null && isSyntheticTraitSelf(call.getObjectExpression()) &&
                traitSuper.contains("trait$super$") && sourceStartsWith("super")) {
                MethodCallExpression asWritten = new MethodCallExpression(VariableExpression.SUPER_EXPRESSION,
                    new ConstantExpression(traitSuper.substring(traitSuper.lastIndexOf("trait$super$") + "trait$super$".length())),
                    call.getArguments());
                asWritten.getMethod().setSourcePosition(call.getMethod());
                asWritten.setSafe(call.isSafe());
                asWritten.setSpreadSafe(call.isSpreadSafe());
                asWritten.setImplicitThis(false);
                asWritten.copyNodeMetaData(call);
                visitMethodCallExpression(asWritten);
                return;
            }
            // Groovy parses some control-flow constructs (a `${if/else}` GString interpolation, a Groovy 4+
            // arrow-style switch expression, etc.) by wrapping the construct in a synthetic 0-arg closure
            // and invoking it as `closure.call()`. None of the wrapper appears in source, so unwrap and visit
            // just the inner statement.
            if (call.getObjectExpression() instanceof ClosureExpression &&
                    "call".equals(call.getMethodAsString()) &&
                    call.getArguments() instanceof org.codehaus.groovy.ast.expr.TupleExpression &&
                    ((org.codehaus.groovy.ast.expr.TupleExpression) call.getArguments()).getExpressions().isEmpty()) {
                ClosureExpression closure = (ClosureExpression) call.getObjectExpression();
                if (closure.getCode() instanceof BlockStatement) {
                    BlockStatement body = (BlockStatement) closure.getCode();
                    if (body.getStatements().size() == 1 && body.getStatements().get(0) instanceof IfStatement) {
                        body.getStatements().get(0).visit(this);
                        return;
                    }
                    // Switch *expressions* (Groovy 4+) are compiled as a synthetic closure that introduces a
                    // temporary variable for the switch subject and then runs a SwitchStatement against it:
                    //   { -> __$$sev0 = subject; switch(__$$sev0) { ... } }()
                    // None of that wrapper appears in source. Unwrap to visit just the switch, substituting
                    // the original subject expression for the synthetic variable.
                    if (body.getStatements().size() == 2 &&
                            body.getStatements().get(0) instanceof org.codehaus.groovy.ast.stmt.ExpressionStatement &&
                            body.getStatements().get(1) instanceof SwitchStatement) {
                        org.codehaus.groovy.ast.expr.Expression decl =
                                ((org.codehaus.groovy.ast.stmt.ExpressionStatement) body.getStatements().get(0)).getExpression();
                        if (decl instanceof DeclarationExpression) {
                            org.codehaus.groovy.ast.expr.Expression subject =
                                    ((DeclarationExpression) decl).getRightExpression();
                            SwitchStatement original = (SwitchStatement) body.getStatements().get(1);
                            SwitchStatement rewritten = new SwitchStatement(subject,
                                    original.getCaseStatements(), original.getDefaultStatement());
                            rewritten.setSourcePosition(original);
                            rewritten.visit(this);
                            return;
                        }
                    }
                }
            }
            // Trait field reads inside method bodies are rewritten by the trait transform into synthetic accessor
            // calls like `$self.TraitName__field$get()` (or `((TraitName$Trait$FieldHelper) $self).Trait__field$get()`).
            // Only the field name appears in source, so emit the bare identifier here rather than walking the
            // synthetic call.
            String callMethodName = call.getMethodAsString();
            org.codehaus.groovy.ast.expr.Expression unwrappedReceiver = call.getObjectExpression();
            if (unwrappedReceiver instanceof CastExpression) {
                unwrappedReceiver = ((CastExpression) unwrappedReceiver).getExpression();
            }
            boolean callOnSyntheticSelf = isSyntheticTraitSelf(unwrappedReceiver);
            if (callMethodName != null && callMethodName.endsWith("$get") &&
                    (call.getObjectExpression().getLineNumber() < 0 || callOnSyntheticSelf)) {
                int sep = callMethodName.indexOf("__");
                if (sep > 0) {
                    String fieldName = callMethodName.substring(sep + 2, callMethodName.length() - 4);
                    Space prefix = whitespace();
                    if (source.startsWith(fieldName, cursor)) {
                        skip(fieldName);
                        queue.add(new J.Identifier(randomId(), prefix, Markers.EMPTY, emptyList(), fieldName, typeMapping.type(staticType(call)), null));
                        return;
                    }
                }
            }
            // Trait field writes inside method bodies are rewritten into `$self.TraitName__field$set(value)`,
            // which appears in source as `this.field = value` (or `field = value`). Reconstruct the assignment.
            if (callMethodName != null && callMethodName.endsWith("$set") &&
                    (call.getObjectExpression().getLineNumber() < 0 || callOnSyntheticSelf) &&
                    call.getArguments() instanceof org.codehaus.groovy.ast.expr.TupleExpression &&
                    ((org.codehaus.groovy.ast.expr.TupleExpression) call.getArguments()).getExpressions().size() == 1) {
                int sep = callMethodName.indexOf("__");
                if (sep > 0) {
                    String fieldName = callMethodName.substring(sep + 2, callMethodName.length() - 4);
                    int saveCursor = cursor;
                    Space fmt = whitespace();
                    Expression target;
                    if (source.startsWith("this", cursor) &&
                            cursor + 4 < source.length() && source.charAt(cursor + 4) == '.') {
                        skip("this");
                        J.Identifier thisIdent = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(),
                                "this", null, null);
                        Space beforeDot = sourceBefore(".");
                        Space propPrefix = whitespace();
                        if (source.startsWith(fieldName, cursor)) {
                            skip(fieldName);
                            J.Identifier propIdent = new J.Identifier(randomId(), propPrefix, Markers.EMPTY, emptyList(),
                                    fieldName, typeMapping.type(staticType(call)), null);
                            target = new J.FieldAccess(randomId(), fmt, Markers.EMPTY,
                                    thisIdent, padLeft(beforeDot, propIdent), null);
                        } else {
                            cursor = saveCursor;
                            target = null;
                        }
                    } else if (source.startsWith(fieldName, cursor)) {
                        skip(fieldName);
                        target = new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(),
                                fieldName, typeMapping.type(staticType(call)), null);
                    } else {
                        cursor = saveCursor;
                        target = null;
                    }
                    if (target != null) {
                        Space beforeEq = sourceBefore("=");
                        org.codehaus.groovy.ast.expr.Expression valueExpr =
                                ((org.codehaus.groovy.ast.expr.TupleExpression) call.getArguments()).getExpressions().get(0);
                        Expression value = (Expression) doVisit(valueExpr);
                        queue.add(new J.Assignment(randomId(), Space.EMPTY, Markers.EMPTY, target,
                                padLeft(beforeEq, value), typeMapping.type(staticType(call))));
                        return;
                    }
                }
            }
            queue.add(insideParentheses(call, fmt -> {
                ImplicitDot implicitDot = null;
                JRightPadded<Expression> select = null;
                // The trait AST transformation rewrites implicit-this calls inside trait method bodies to use a
                // synthetic $self variable expression with no source position; treat that as implicit-this so we
                // don't print "$self" where the user wrote nothing. This applies only when the receiver IS the
                // synthetic $self variable directly — chained accesses like `$self.prop.foo()` still need to
                // visit the receiver so that `prop` is consumed from source.
                boolean syntheticSelf = !call.isImplicitThis() &&
                        isSyntheticTraitSelf(call.getObjectExpression()) &&
                        call.getObjectExpression().getLineNumber() < 0;
                if (!call.isImplicitThis() && !syntheticSelf) {
                    Expression selectExpr = doVisit(call.getObjectExpression());
                    int saveCursor = cursor;
                    Space afterSelect = whitespace();
                    if (source.charAt(cursor) == '.' || source.charAt(cursor) == '?' || source.charAt(cursor) == '*') {
                        cursor = saveCursor;
                        afterSelect = sourceBefore(call.isSpreadSafe() ? "*." : call.isSafe() ? "?." : ".");
                    } else {
                        implicitDot = new ImplicitDot(randomId());
                    }
                    select = JRightPadded.build(selectExpr).withAfter(afterSelect);
                }

                // Handle explicit "this." receiver when Groovy's AST marks the call as implicit-this.
                // This occurs in interface default methods where `this.method()` is represented
                // with isImplicitThis() == true despite the explicit receiver in source.
                if (select == null && source.startsWith("this", cursor) &&
                        cursor + 4 < source.length() && source.charAt(cursor + 4) == '.') {
                    Expression thisIdent = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "this", null, null);
                    skip("this");
                    Space afterSelect = sourceBefore(".");
                    select = JRightPadded.build(thisIdent).withAfter(afterSelect);
                }

                JContainer<Expression> typeParameters = call.getGenericsTypes() != null ? visitTypeParameterizations(call.getGenericsTypes()) : null;
                // Closure invocations that are written as closure.call() and closure() are parsed into identical MethodCallExpression
                // closure() has implicitThis set to false
                // So the "select" that was just parsed _may_ have actually been the method name
                J.Identifier name;

                // Check for escaped method name, often used in tests (def 'description'() {}) or to avoid clashing with Groovy keywords
                // TODO: Methods with string interpolation are parsed as just one method name instead of multiple LST elements
                String quotedMethodName = quotedMethodName();
                String methodName = quotedMethodName != null ? quotedMethodName : call.getMethodAsString();

                Space prefix = whitespace();
                boolean implicitCall = (methodName != null && cursor < source.length() &&
                        source.charAt(cursor) == '(' && (cursor + methodName.length() > source.length() ||
                        !methodName.equals(source.substring(cursor, cursor + methodName.length())))
                );
                Space spaceBeforeArgs = null;
                if (implicitCall) {
                    // This is an implicit call() method - create identifier but it doesn't get printed
                    name = new J.Identifier(randomId(), prefix, Markers.EMPTY, emptyList(), "", null, null);
                } else {
                    if (methodName.equals(source.substring(cursor, cursor + methodName.length()))) {
                        skip(methodName);
                        name = new J.Identifier(randomId(), prefix, Markers.EMPTY, emptyList(), methodName, null, null);
                    } else if (select != null && select.getElement() instanceof J.Identifier) {
                        name = (J.Identifier) select.getElement();
                        // Closure-style command expression like `x foo(c)` parses as `x.call(foo(c))`.
                        // The whitespace captured as select's right-padding is the space between
                        // the closure name and its argument list, which has no parens.
                        spaceBeforeArgs = select.getAfter();
                        select = null;
                    } else {
                        throw new IllegalArgumentException("Unable to parse method call");
                    }
                }

                if (call.isSpreadSafe()) {
                    name = name.withMarkers(name.getMarkers().add(new StarDot(randomId())));
                }
                if (call.isSafe()) {
                    name = name.withMarkers(name.getMarkers().add(new NullSafe(randomId())));
                }
                if (implicitDot != null) {
                    name = name.withMarkers(name.getMarkers().add(implicitDot));
                }
                Markers markers = Markers.EMPTY;
                if (call.getArguments() instanceof ArgumentListExpression) {
                    markers = handlesCaseWhereEmptyParensAheadOfClosure((ArgumentListExpression) call.getArguments(), markers);
                }
                JContainer<Expression> args = doVisit(call.getArguments());
                if (spaceBeforeArgs != null && !spaceBeforeArgs.getWhitespace().isEmpty()) {
                    args = args.withBefore(spaceBeforeArgs);
                }

                MethodNode methodNode = (MethodNode) call.getNodeMetaData().get(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
                JavaType.Method methodType = typeMapping.methodType(methodNode == null ? onlyCandidate(call) : methodNode);
                return new J.MethodInvocation(randomId(), fmt, markers, select, typeParameters, name, args, methodType);
            }));
        }

        /**
         * The type checker leaves a call unresolved when it cannot type an argument. When the receiver has
         * exactly one method of that name and arity, counting GDK methods, Groovy can only call that one.
         */
        private @Nullable MethodNode onlyCandidate(MethodCallExpression call) {
            String name = call.getMethodAsString();
            if (name == null || call.isImplicitThis() || call.isSpreadSafe() ||
                !(call.getArguments() instanceof ArgumentListExpression)) {
                return null;
            }
            List<org.codehaus.groovy.ast.expr.Expression> arguments = ((ArgumentListExpression) call.getArguments()).getExpressions();
            for (org.codehaus.groovy.ast.expr.Expression argument : arguments) {
                if (argument instanceof SpreadExpression || argument instanceof MapExpression) {
                    return null;
                }
            }
            ClassNode receiver = staticType(call.getObjectExpression());
            if (ClassHelper.OBJECT_TYPE.equals(receiver)) {
                return null;
            }
            List<MethodNode> candidates = new ArrayList<>();
            for (MethodNode method : receiver.getAllDeclaredMethods()) {
                if (name.equals(method.getName())) {
                    candidates.add(method);
                }
            }
            try {
                candidates.addAll(StaticTypeCheckingSupport.findDGMMethodsForClassNode(
                        classVisitor.sourceUnit.getClassLoader(), receiver, name));
            } catch (IllegalAccessError e) {
                // Groovy 2 does not expose the GDK lookup, so the candidates are incomplete
                return null;
            }
            MethodNode only = null;
            Set<String> signatures = new HashSet<>();
            for (MethodNode candidate : candidates) {
                Parameter[] parameters = candidate.getParameters();
                if (parameters.length > 0 && parameters[parameters.length - 1].getType().isArray()) {
                    return null;
                }
                if (parameters.length == arguments.size() &&
                    signatures.add(Arrays.toString(Arrays.stream(parameters).map(param -> param.getType().getName()).toArray()))) {
                    if (only != null) {
                        return null;
                    }
                    only = candidate;
                }
            }
            return only;
        }

        @Override
        public void visitStaticMethodCallExpression(StaticMethodCallExpression call) {
            queue.add(insideParentheses(call, fmt -> {
                MethodNode methodNode = (MethodNode) call.getNodeMetaData().get(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
                JavaType.Method methodType = typeMapping.methodType(methodNode);
                // On Groovy 2.5 `StaticImportVisitor` names an aliased static import call after the imported method,
                // while the source holds the alias
                String methodName = quotedMethodName();
                if (methodName == null) {
                    methodName = name();
                } else {
                    skip(methodName);
                }
                // On Groovy 2.5 `StaticImportVisitor` turns a statically imported getter read as a property into a call.
                // A `(` on a later line opens the next statement.
                int afterName = indexOfNextNonWhitespace(cursor, source);
                boolean parenthesizedArgs = source.startsWith("(", afterName) && source.lastIndexOf('\n', afterName) < cursor;
                if (!methodName.equals(call.getMethod()) && call.getArguments() instanceof ArgumentListExpression &&
                    ((ArgumentListExpression) call.getArguments()).getExpressions().isEmpty() && !parenthesizedArgs) {
                    return new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(), methodName,
                            methodType == null ? typeMapping.type(staticType(call)) : methodType.getReturnType(),
                            methodNode == null ? null : typeMapping.variableType(methodName, methodNode));
                }
                J.Identifier name = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY,
                        emptyList(), methodName, methodType, null);

                Markers markers = Markers.EMPTY;
                if (call.getArguments() instanceof ArgumentListExpression) {
                    markers = handlesCaseWhereEmptyParensAheadOfClosure((ArgumentListExpression) call.getArguments(), markers);
                }
                JContainer<Expression> args = doVisit(call.getArguments());

                return new J.MethodInvocation(randomId(), fmt, markers, null, null, name, args, methodType);
            }));
        }

        @Override
        public void visitMethodPointerExpression(MethodPointerExpression ref) {
            // Compared by name because MethodReferenceExpression does not exist in Groovy 2
            boolean isMethodRef = "org.codehaus.groovy.ast.expr.MethodReferenceExpression".equals(ref.getClass().getName());
            String name = ref.getMethodName().getText();
            queue.add(insideParentheses(ref, fmt -> new J.MemberReference(randomId(),
                    fmt,
                    isMethodRef ? Markers.EMPTY : Markers.build(singleton(new MethodPointer(randomId()))),
                    padRight(doVisit(ref.getExpression()), sourceBefore(isMethodRef ? "::" : ".&")),
                    null, // not supported by Groovy
                    padLeft(whitespace(), new J.Identifier(randomId(),
                            sourceBefore(name),
                            Markers.EMPTY,
                            emptyList(),
                            name,
                            null, null)),
                    typeMapping.type(ref.getType()),
                    null, // not enough information in the AST
                    null  // not enough information in the AST
            )));
        }

        @Override
        public void visitAttributeExpression(AttributeExpression attr) {
            queue.add(insideParentheses(attr, fmt -> {
                Expression target = doVisit(attr.getObjectExpression());
                Space beforeDot = sourceBefore(attr.isSpreadSafe() ? "*." : attr.isSafe() ? "?." : ".");
                Space beforeAt = sourceBefore("@");
                int saveCursor = cursor;
                J name = doVisit(attr.getProperty());
                if (name instanceof J.Literal) {
                    String nameStr = ((J.Literal) name).getValueSource();
                    assert nameStr != null;
                    JavaType.Variable field = propertyField(attr, true);
                    name = new J.Identifier(randomId(), name.getPrefix(), Markers.EMPTY, emptyList(), nameStr,
                            propertyType(attr, field), field);
                } else if (name instanceof G.GString) {
                    name = gStringAsIdentifier((G.GString) name, saveCursor);
                }
                name = name.withMarkers(name.getMarkers().add(new DirectFieldAccess(randomId(), beforeAt)));
                if (attr.isSpreadSafe()) {
                    name = name.withMarkers(name.getMarkers().add(new StarDot(randomId())));
                } else if (attr.isSafe()) {
                    name = name.withMarkers(name.getMarkers().add(new NullSafe(randomId())));
                }
                return new J.FieldAccess(randomId(), fmt, Markers.EMPTY, target, padLeft(beforeDot, (J.Identifier) name),
                        ((J.Identifier) name).getType());
            }));
        }

        /// Whether this is the trait transformation's positionless rewrite onto `$self` / `$static$self`.
        private boolean isTraitSelfRewrite(org.codehaus.groovy.ast.expr.Expression expression) {
            return expression instanceof PropertyExpression && isSyntheticTraitSelf(((PropertyExpression) expression).getObjectExpression()) ||
                   expression instanceof MethodCallExpression && isSyntheticTraitSelf(((MethodCallExpression) expression).getObjectExpression());
        }

        @Override
        public void visitPropertyExpression(PropertyExpression prop) {
            // The trait AST transformation rewrites field accesses inside trait method bodies to use a synthetic
            // $self variable expression; collapse such property accesses to the property name only since
            // "$self." does not appear in source. The synthetic $self either has no source position (line<0)
            // or inherits the line of the original `this` it replaces — match by name as well.
            boolean syntheticSelfReceiver = isSyntheticTraitSelf(prop.getObjectExpression());
            if ((prop.getObjectExpression().getLineNumber() < 0 || syntheticSelfReceiver) &&
                    prop.getProperty() instanceof ConstantExpression) {
                ConstantExpression nameExpr = (ConstantExpression) prop.getProperty();
                Object value = nameExpr.getValue();
                if (value instanceof String) {
                    String simpleName = (String) value;
                    int saveCursor = cursor;
                    // On Groovy 2, which still runs StaticImportVisitor, a statically imported field read arrives here.
                    // On Groovy 3+ the receiver's missing position would break the parenthesis scan.
                    Integer parenLevel = isOlderThanGroovy3() ? getInsideParenthesesLevel(prop) : null;
                    Stack<Space> openingParens = openParentheses(parenLevel == null ? 0 : parenLevel);
                    Space namePrefix = whitespace();
                    boolean classReceiver = prop.getObjectExpression() instanceof ClassExpression;
                    // The source holds a static import's alias, if it has one, in place of the field name
                    String sourceName = classReceiver ?
                            staticFieldNameAt(prop.getObjectExpression().getType(), simpleName) :
                            source.startsWith(simpleName, cursor) ? simpleName : null;
                    if (sourceName != null) {
                        skip(sourceName);
                        FieldNode field = classReceiver ?
                                ClassNodeUtils.getField(prop.getObjectExpression().getType(), simpleName) : null;
                        queue.add(closeParentheses(openingParens, new J.Identifier(randomId(), namePrefix, Markers.EMPTY, emptyList(),
                                sourceName, typeMapping.type(staticType(prop)), field != null && field.isStatic() ? typeMapping.variableType(field) : null)));
                        return;
                    }
                    // The trait transform may rewrite `this.X` to `$self.X` even though the source contains
                    // `this` rather than the property name at the cursor. Preserve `this` by keeping the
                    // PropertyExpression structure with `this` as the receiver.
                    if (syntheticSelfReceiver && source.startsWith("this", cursor)) {
                        cursor = saveCursor;
                        Space fmt = whitespace();
                        skip("this");
                        J.Identifier thisIdent = new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(),
                                "this", typeMapping.type(prop.getObjectExpression().getType()), null);
                        Space beforeDot = sourceBefore(".");
                        Space propPrefix = whitespace();
                        skip(simpleName);
                        J.Identifier propIdent = new J.Identifier(randomId(), propPrefix, Markers.EMPTY, emptyList(),
                                simpleName, typeMapping.type(staticType(prop)), null);
                        queue.add(new J.FieldAccess(randomId(), Space.EMPTY, Markers.EMPTY,
                                thisIdent, padLeft(beforeDot, propIdent), null));
                        return;
                    }
                    cursor = saveCursor;
                }
            }
            queue.add(insideParentheses(prop, fmt -> {
                Expression target = doVisit(prop.getObjectExpression());
                // In a command chain, `call(x) name` is Groovy's `call(x).name`, with no dot in the source.
                int beforeDotCursor = cursor;
                Space beforeDot = whitespace();
                while (source.startsWith("\\\n", cursor) || source.startsWith("\\\r\n", cursor)) {
                    cursor = indexOfNextNonWhitespace(cursor + 2, source);
                    beforeDot = format(source, beforeDotCursor, cursor);
                }
                boolean implicitDot = !source.startsWith(".", cursor) && !source.startsWith("?.", cursor)
                        && !source.startsWith("*.", cursor);
                if (!implicitDot) {
                    cursor = beforeDotCursor;
                    beforeDot = prop.isSpreadSafe() ? sourceBefore("*.") : sourceBefore(prop.isSafe() ? "?." : ".");
                }
                int saveCursor = cursor;
                J name = doVisit(prop.getProperty());
                if (name instanceof J.Literal) {
                    J.Literal nameLiteral = ((J.Literal) name);
                    String nameStr = nameLiteral.getValueSource();
                    JavaType.Variable field = propertyField(prop, false);
                    name = new J.Identifier(randomId(), name.getPrefix(), Markers.EMPTY, emptyList(), nameStr,
                            propertyType(prop, field), field);
                } else if (name instanceof G.GString) {
                    name = gStringAsIdentifier((G.GString) name, saveCursor);
                }
                if (prop.isSpreadSafe()) {
                    name = name.withMarkers(name.getMarkers().add(new StarDot(randomId())));
                } else if (prop.isSafe()) {
                    name = name.withMarkers(name.getMarkers().add(new NullSafe(randomId())));
                } else if (implicitDot) {
                    name = name.withMarkers(name.getMarkers().add(new ImplicitDot(randomId())));
                }
                return new J.FieldAccess(randomId(), fmt, Markers.EMPTY, target, padLeft(beforeDot, (J.Identifier) name),
                        ((J.Identifier) name).getType());
            }));
        }

        /**
         * Property access on a map looks up a key.
         */
        private JavaType.@Nullable Variable propertyField(PropertyExpression prop, boolean attribute) {
            String name = prop.getPropertyAsString();
            if (name == null) {
                return null;
            }
            org.codehaus.groovy.ast.expr.Expression receiver = prop.getObjectExpression();
            ClassNode owner = receiver instanceof ClassExpression ? receiver.getType() : staticType(receiver);
            if (attribute) {
                return typeMapping.variableType(owner.getField(name));
            }
            if (!(receiver instanceof ClassExpression) &&
                (owner.equals(ClassHelper.MAP_TYPE) || owner.implementsInterface(ClassHelper.MAP_TYPE))) {
                return typeMapping.mapKeyVariableType(name, owner, staticType(prop));
            }
            return propertyVariable(owner, name, prop.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET));
        }

        /**
         * A private field that does not back a Groovy property is left out, since a getter of the same
         * name takes precedence over it outside its class. A property without a visible field is the
         * variable of the accessor the type checker chose.
         */
        private JavaType.@Nullable Variable propertyVariable(ClassNode owner, String name, @Nullable MethodNode accessor) {
            FieldNode field = owner.getField(name);
            if (field == null || (field.isPrivate() && field.getOwner().getProperty(name) == null)) {
                return accessor == null ? null : typeMapping.variableType(name, accessor);
            }
            return typeMapping.variableType(field);
        }

        private @Nullable JavaType propertyType(PropertyExpression prop, JavaType.@Nullable Variable field) {
            if (prop.getNodeMetaData(StaticTypesMarker.INFERRED_TYPE) != null) {
                return typeMapping.type(staticType(prop));
            }
            return field == null ? null : field.getType();
        }

        private J.Identifier gStringAsIdentifier(G.GString gString, int saveCursor) {
            int gStringStart = indexOfNextNonWhitespace(saveCursor, source);
            String text = source.substring(gStringStart, cursor);
            return new J.Identifier(randomId(), gString.getPrefix(), Markers.EMPTY, emptyList(), text, gString.getType(), null);
        }

        @Override
        public void visitRangeExpression(RangeExpression range) {
            queue.add(insideParentheses(range, fmt -> new G.Range(randomId(), fmt, Markers.EMPTY,
                    doVisit(range.getFrom()),
                    JLeftPadded.build(range.isInclusive()).withBefore(sourceBefore(range.isInclusive() ? ".." : "..<")),
                    doVisit(range.getTo()))));
        }

        @Override
        public void visitReturnStatement(ReturnStatement return_) {
            queue.add(labeled(return_, () -> {
                Space fmt = sourceBefore("return");
                if (return_.getExpression() instanceof ConstantExpression && isSynthetic(return_.getExpression()) &&
                        (((ConstantExpression) return_.getExpression()).getValue() == null)) {
                    return new J.Return(randomId(), fmt, Markers.EMPTY, null);
                } else {
                    return new J.Return(randomId(), fmt, Markers.EMPTY, doVisit(return_.getExpression()));
                }
            }));
        }

        @Override
        public void visitShortTernaryExpression(ElvisOperatorExpression ternary) {
            queue.add(insideParentheses(ternary, fmt -> {
                Expression trueExpr = doVisit(ternary.getBooleanExpression());
                J.Ternary elvis = new J.Ternary(randomId(), fmt, Markers.EMPTY,
                        trueExpr,
                        padLeft(sourceBefore("?"), trueExpr),
                        padLeft(sourceBefore(":"), doVisit(ternary.getFalseExpression())),
                        typeMapping.type(staticType(ternary)));
                return elvis.withMarkers(elvis.getMarkers().add(new Elvis(randomId())));
            }));
        }

        @Override
        public void visitSwitch(SwitchStatement statement) {
            queue.add(labeled(statement, () -> new J.Switch(
                    randomId(),
                    sourceBefore("switch"),
                    Markers.EMPTY,
                    new J.ControlParentheses<>(randomId(), sourceBefore("("), Markers.EMPTY,
                            JRightPadded.build((Expression) doVisit(statement.getExpression())).withAfter(sourceBefore(")"))),
                    new J.Block(
                            randomId(), sourceBefore("{"), Markers.EMPTY,
                            JRightPadded.build(false),
                            ListUtils.concat(
                                    convertAll(statement.getCaseStatements(), t -> EMPTY, t -> EMPTY),
                                    statement.getDefaultStatement().isEmpty() ? null : JRightPadded.build(visitDefaultCaseStatement((BlockStatement) statement.getDefaultStatement()))
                            ),
                            sourceBefore("}")))));
        }

        @Override
        public void visitSynchronizedStatement(SynchronizedStatement statement) {
            queue.add(labeled(statement, () -> {
                Space fmt = sourceBefore("synchronized");
                return new J.Synchronized(randomId(), fmt, Markers.EMPTY,
                        new J.ControlParentheses<>(randomId(), sourceBefore("("), Markers.EMPTY,
                                JRightPadded.build((Expression) doVisit(statement.getExpression())).withAfter(sourceBefore(")"))),
                        doVisit(statement.getCode()));
            }));
        }

        @Override
        public void visitTernaryExpression(TernaryExpression ternary) {
            // AST transformations like @Slf4j create synthetic ternary guards (e.g. log.isInfoEnabled() ? log.info(...) : null)
            // whose boolean condition has no source position. Only the true-branch exists in the original source, so skip
            // the synthetic wrapper and visit only the true expression to avoid corrupting the cursor.
            if (ternary.getBooleanExpression().getLineNumber() < 0) {
                queue.add(doVisit(ternary.getTrueExpression()));
                return;
            }
            queue.add(insideParentheses(ternary, fmt -> new J.Ternary(randomId(), fmt, Markers.EMPTY,
                    doVisit(ternary.getBooleanExpression()),
                    padLeft(sourceBefore("?"), doVisit(ternary.getTrueExpression())),
                    padLeft(sourceBefore(":"), doVisit(ternary.getFalseExpression())),
                    typeMapping.type(ternary.getType()))));
        }

        @Override
        public void visitThrowStatement(ThrowStatement statement) {
            queue.add(labeled(statement, () -> {
                Space fmt = sourceBefore("throw");
                return new J.Throw(randomId(), fmt, Markers.EMPTY, doVisit(statement.getExpression()));
            }));
        }

        @Override
        public void visitTupleExpression(TupleExpression tuple) {
            List<org.codehaus.groovy.ast.expr.Expression> expressions = tuple.getExpressions();

            // A TupleExpression whose visible elements are all VariableExpression is the LHS of a
            // destructuring assignment without `def`: (a, b) = expr.
            // (Synthetic elements like the implicit outer-`this` are VariableExpression too but
            // don't appear in source and must not influence this check.)
            List<org.codehaus.groovy.ast.expr.Expression> visibleExpressions = expressions.stream()
                    .filter(GroovyParserVisitor.this::appearsInSource)
                    .collect(toList());
            boolean isDestructuringLhs = !visibleExpressions.isEmpty() &&
                    visibleExpressions.stream().allMatch(e -> e instanceof VariableExpression);
            if (isDestructuringLhs) {
                List<VariableExpression> varExprs = visibleExpressions.stream()
                        .map(e -> (VariableExpression) e)
                        .collect(toList());
                queue.add(parseTupleExpression(varExprs));
                return;
            }

            // TupleExpression as method invocation arguments: each element is a NamedArgumentListExpression
            int saveCursor = cursor;
            Space beforeOpenParen = whitespace();

            OmitParentheses omitParentheses = null;
            if (source.charAt(cursor) == '(') {
                skip("(");
            } else {
                omitParentheses = new OmitParentheses(randomId());
                beforeOpenParen = EMPTY;
                cursor = saveCursor;
            }

            List<JRightPadded<Expression>> args = new ArrayList<>(expressions.size());
            for (org.codehaus.groovy.ast.expr.Expression expression : expressions) {
                // Skip synthetic args (e.g. the implicit outer-`this` Groovy adds when
                // constructing a non-static inner class from within the enclosing class)
                if (!appearsInSource(expression)) {
                    continue;
                }
                NamedArgumentListExpression namedArgList = (NamedArgumentListExpression) expression;
                List<MapEntryExpression> mapEntryExpressions = namedArgList.getMapEntryExpressions();
                for (int i = 0; i < mapEntryExpressions.size(); i++) {
                    Expression arg = doVisit(mapEntryExpressions.get(i));
                    if (omitParentheses != null) {
                        arg = arg.withMarkers(arg.getMarkers().add(omitParentheses));
                    }

                    Space after = EMPTY;
                    Space trailingCommaSuffix = null;
                    if (i == mapEntryExpressions.size() - 1) {
                        if (omitParentheses == null) {
                            saveCursor = cursor;
                            after = whitespace();
                            if (source.charAt(cursor) == ',') {
                                skip(",");
                                trailingCommaSuffix = sourceBefore(")");
                            } else {
                                cursor = saveCursor;
                                after = sourceBefore(")");
                            }
                        }
                    } else {
                        after = whitespace();
                        if (source.charAt(cursor) == ')') {
                            // the next argument will have an OmitParentheses marker
                            omitParentheses = new OmitParentheses(randomId());
                        }
                        cursor++;
                    }

                  args.add(newRightPadded(arg, after, trailingCommaSuffix));
                }
            }

            queue.add(JContainer.build(beforeOpenParen, args, Markers.EMPTY));
        }

        private G.TupleExpression parseTupleExpression(List<VariableExpression> varExprs) {
            Space beforeOpenParen = sourceBefore("(");
            List<JRightPadded<J.VariableDeclarations>> tupleVars = new ArrayList<>(varExprs.size());
            for (int i = 0; i < varExprs.size(); i++) {
                VariableExpression varExpr = varExprs.get(i);
                TypeTree innerType = visitVariableExpressionType(varExpr);
                Space innerPrefix = innerType.getPrefix();
                innerType = innerType.withPrefix(EMPTY);
                JavaType.Variable variableType = declareLocalVariable(varExpr, declaredType(varExpr));
                J.Identifier name = doVisit(varExpr);
                J.VariableDeclarations.NamedVariable nv = new J.VariableDeclarations.NamedVariable(
                        randomId(), name.getPrefix(), Markers.EMPTY,
                        name.withPrefix(EMPTY), emptyList(), null, variableType);
                J.VariableDeclarations innerDecl = new J.VariableDeclarations(
                        randomId(), innerPrefix, Markers.EMPTY, emptyList(), emptyList(),
                        innerType, null, singletonList(JRightPadded.build(nv)));
                Space after = i < varExprs.size() - 1 ? sourceBefore(",") : sourceBefore(")");
                tupleVars.add(JRightPadded.<J.VariableDeclarations>build(innerDecl).withAfter(after));
            }
            return new G.TupleExpression(randomId(), EMPTY, Markers.EMPTY,
                    JContainer.build(beforeOpenParen, tupleVars, Markers.EMPTY), null);
        }

        @Override
        public void visitTryCatchFinally(TryCatchStatement node) {
            queue.add(labeled(node, () -> {
                Space prefix = sourceBefore("try");

                // Groovy 4 desugars try-with-resources at parse time (getResourceStatements() is always empty).
                // Detect from source: if "(" follows "try", parse resources from source text.
                JContainer<J.Try.Resource> resources = null;
                // The body lives at the bottom of the nested resource structure; it defaults to the try
                // statement itself when there are no resources, and is reassigned as resources are consumed.
                org.codehaus.groovy.ast.stmt.Statement bodyStatement = node.getTryStatement();
                boolean hasTryWithResources = source.charAt(indexOfNextNonWhitespace(cursor, source)) == '(';
                if (hasTryWithResources) {
                    Space beforeParen = sourceBefore("(");
                    List<JRightPadded<J.Try.Resource>> resourceList = new ArrayList<>();

                    // Groovy 4 desugars each resource into a nested structure:
                    //   BlockStatement -> BlockStatement -> [resourceDecl, sentinel, innerTryCatch]
                    // Multiple resources nest recursively: innerTryCatch.tryStmt wraps the next resource.
                    org.codehaus.groovy.ast.stmt.Statement current = node.getTryStatement();
                    while (isDesugaredResourceBlock(current)) {
                        BlockStatement innerBlock = (BlockStatement) ((BlockStatement) current).getStatements().get(0);
                        ExpressionStatement resourceStmt = (ExpressionStatement) innerBlock.getStatements().get(0);
                        J resourceVar = doVisit(resourceStmt.getExpression());
                        Space resourcePrefix = resourceVar.getPrefix();
                        resourceVar = resourceVar.withPrefix(EMPTY);

                        TryCatchStatement innerTry = (TryCatchStatement) innerBlock.getStatements().get(innerBlock.getStatements().size() - 1);

                        int nextNonWs = indexOfNextNonWhitespace(cursor, source);
                        boolean semicolonPresent = nextNonWs < source.length() && source.charAt(nextNonWs) == ';';
                        if (semicolonPresent && resourceVar instanceof J.VariableDeclarations) {
                            J.VariableDeclarations resourceVarDecl = (J.VariableDeclarations) resourceVar;
                            resourceVar = resourceVarDecl.getPadding().withVariables(Space.formatLastSuffix(resourceVarDecl
                                    .getPadding().getVariables(), sourceBefore(";")));
                        }

                        J.Try.Resource tryResource = new J.Try.Resource(randomId(), resourcePrefix, Markers.EMPTY,
                                resourceVar.withPrefix(EMPTY), semicolonPresent);
                        skip(";");

                        // Whether another resource follows must be decided from the source, not the AST:
                        // a nested try-with-resources in the body desugars to the same shape as an additional
                        // resource, so only the closing ')' of the resource list can disambiguate them.
                        boolean hasMoreResources = source.charAt(indexOfNextNonWhitespace(cursor, source)) != ')';
                        if (hasMoreResources) {
                            resourceList.add(padRight(tryResource, EMPTY));
                            current = innerTry.getTryStatement();
                        } else {
                            resourceList.add(padRight(tryResource, sourceBefore(")")));
                            bodyStatement = innerTry.getTryStatement();
                            break;
                        }
                    }
                    resources = JContainer.build(beforeParen, resourceList, Markers.EMPTY);
                }

                J.Block body = doVisit(bodyStatement);

                // Handle catches, merging multi-catch statements.
                // Groovy 4 splits catch(A | B e) into separate CatchStatements at the same source position.
                List<J.Try.Catch> catches;
                if (node.getCatchStatements().isEmpty()) {
                    catches = emptyList();
                } else {
                    catches = new ArrayList<>(node.getCatchStatements().size());
                    List<CatchStatement> catchStatements = node.getCatchStatements();
                    for (int i = 0; i < catchStatements.size(); ) {
                        CatchStatement catchStatement = catchStatements.get(i);
                        // Detect multi-catch: consecutive catches at the same line/col
                        int j = i + 1;
                        while (j < catchStatements.size() &&
                                catchStatements.get(j).getLineNumber() == catchStatement.getLineNumber() &&
                                catchStatements.get(j).getColumnNumber() == catchStatement.getColumnNumber()) {
                            j++;
                        }
                        if (j > i + 1) {
                            // Multi-catch: parse a single catch with J.MultiCatch type
                            visitMultiCatchStatement(catchStatements.subList(i, j));
                        } else {
                            visitCatchStatement(catchStatement);
                        }
                        catches.add((J.Try.Catch) queue.poll());
                        i = j;
                    }
                }

                // Strangely, groovy parses the finally's block as a BlockStatement which contains another BlockStatement
                // The true contents of the block are within the first statement of this apparently pointless enclosing BlockStatement
                JLeftPadded<J.Block> finally_ = !(node.getFinallyStatement() instanceof BlockStatement) ? null :
                        padLeft(sourceBefore("finally"), doVisit(((BlockStatement) node.getFinallyStatement()).getStatements().get(0)));

                //noinspection ConstantConditions
                return new J.Try(randomId(), prefix, Markers.EMPTY, resources, body, catches, finally_);
            }));
        }

        @Override
        public void visitPostfixExpression(PostfixExpression unary) {
            queue.add(insideParentheses(unary, fmt -> {
                Expression expression = doVisit(unary.getExpression());

                Space operatorPrefix = whitespace();
                String typeToken = unary.getOperation().getText();
                cursor += typeToken.length();

                J.Unary.Type operator = null;
                switch (typeToken) {
                    case "++":
                        operator = J.Unary.Type.PostIncrement;
                        break;
                    case "--":
                        operator = J.Unary.Type.PostDecrement;
                        break;
                }
                assert operator != null;

                return new J.Unary(randomId(), fmt, Markers.EMPTY,
                        JLeftPadded.build(operator).withBefore(operatorPrefix),
                        expression, expression.getType());
            }));
        }

        @Override
        public void visitPrefixExpression(PrefixExpression unary) {
            queue.add(insideParentheses(unary, fmt -> {
                String typeToken = unary.getOperation().getText();
                skip(typeToken);

                J.Unary.Type operator = null;
                switch (typeToken) {
                    case "++":
                        operator = J.Unary.Type.PreIncrement;
                        break;
                    case "--":
                        operator = J.Unary.Type.PreDecrement;
                        break;
                    case "~":
                        operator = J.Unary.Type.Complement;
                        break;
                }

                assert operator != null;
                Expression operand = doVisit(unary.getExpression());
                return new J.Unary(randomId(), fmt, Markers.EMPTY,
                        JLeftPadded.build(operator),
                        operand,
                        operand.getType());
            }));
        }

        @Override
        public void visitSpreadExpression(SpreadExpression spreadExpression) {
            Space fmt = whitespace();
            skip("*");
            queue.add(new G.Unary(randomId(), fmt, Markers.EMPTY, JLeftPadded.build(G.Unary.Type.Spread), doVisit(spreadExpression.getExpression()), null));
        }

        public TypeTree visitVariableExpressionType(@Nullable VariableExpression expression) {
            if (expression == null) {
                return null;
            }
            if (!expression.isDynamicTyped() && expression.getOriginType().isArray()) {
                return visitTypeTree(expression.getOriginType());
            }

            JavaType type = typeMapping.type(staticType(((org.codehaus.groovy.ast.expr.Expression) expression)));
            // A declared type with space around its dots (`java . util . Map m`) is not one name token
            if (!expression.isDynamicTyped() && expression.getOriginType().getUnresolvedName().contains(".") &&
                !source.startsWith(expression.getOriginType().getUnresolvedName(), indexOfNextNonWhitespace(cursor, source)) &&
                source.startsWith(expression.getOriginType().getUnresolvedName().substring(0,
                        expression.getOriginType().getUnresolvedName().indexOf('.')), indexOfNextNonWhitespace(cursor, source))) {
                return visitTypeTree(expression.getOriginType());
            }
            Space prefix = whitespace();
            String typeName = "";

            if (!expression.isDynamicTyped() && source.startsWith(expression.getOriginType().getUnresolvedName(), cursor)) {
                if (cursor + expression.getOriginType().getUnresolvedName().length() < source.length() &&
                        !isJavaIdentifierPart(source.charAt(cursor + expression.getOriginType().getUnresolvedName().length()))) {
                    typeName = expression.getOriginType().getUnresolvedName();
                    skip(typeName);
                }
            }
            J.Identifier ident = new J.Identifier(randomId(),
                    EMPTY,
                    Markers.EMPTY,
                    emptyList(),
                    typeName,
                    type, null);
            if (expression.getOriginType().getGenericsTypes() != null && !expression.getOriginType().isGenericsPlaceHolder() && sourceStartsWith("<")) {
                // Use the declared type's arguments; the inferred type's can differ in number
                // (`Set<Thread> t = ConcurrentHashMap.newKeySet()` infers KeySetView<K, Boolean>)
                return new J.ParameterizedType(randomId(), prefix, Markers.EMPTY, ident, visitTypeParameterizations(
                        expression.getOriginType().getGenericsTypes()), type);
            }
            return ident.withPrefix(prefix);
        }

        @Override
        public void visitVariableExpression(VariableExpression expression) {
            queue.add(insideParentheses(expression, fmt -> {
                Variable accessed = expression.getAccessedVariable();
                AnnotatedNode imported = accessed instanceof DynamicVariable ?
                        StaticImportTypeCheckingExtension.staticallyImportedProperty(classVisitor.getSourceUnit().getAST(), accessed.getName()) : null;
                MethodNode accessor = expression.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
                JavaType type;
                JavaType.Variable variable;
                if (imported instanceof FieldNode) {
                    type = typeMapping.type(((FieldNode) imported).getType());
                    variable = typeMapping.variableType((FieldNode) imported);
                } else if (imported instanceof MethodNode) {
                    type = typeMapping.type(((MethodNode) imported).getReturnType());
                    variable = typeMapping.variableType(expression.getName(), (MethodNode) imported);
                } else if (accessor != null && (accessed instanceof DynamicVariable || accessed instanceof PropertyNode)) {
                    // A name the type checker reads through an accessor, such as a superclass's getter or a
                    // closure delegate's, is the property of that accessor
                    type = typeMapping.type(staticType((org.codehaus.groovy.ast.expr.Expression) expression));
                    variable = propertyVariable(accessor.getDeclaringClass(), expression.getName(), accessor);
                } else {
                    if (expression.isDynamicTyped() && accessed != null && accessed.getType() != expression.getOriginType()) {
                        type = typeMapping.type(staticType(accessed));
                    } else {
                        type = typeMapping.type(staticType((org.codehaus.groovy.ast.expr.Expression) expression));
                    }
                    variable = referencedVariableType(accessed == null ? expression : accessed);
                }

                return new J.Identifier(randomId(),
                        fmt.withWhitespace(fmt.getWhitespace() + sourceBefore(expression.getName()).getWhitespace()),
                        Markers.EMPTY,
                        emptyList(),
                        expression.getName(),
                        type,
                        variable);
            }));
        }

        @Override
        public void visitDoWhileLoop(DoWhileStatement loop) {
            queue.add(labeled(loop, () -> {
                Space fmt = sourceBefore("do");
                Statement body = visitBody(loop.getLoopBlock());
                Space beforeWhile = sourceBefore("while");
                J.ControlParentheses<Expression> condition = new J.ControlParentheses<>(randomId(), sourceBefore("("), Markers.EMPTY,
                        JRightPadded.build((Expression) doVisit(loop.getBooleanExpression().getExpression()))
                                .withAfter(sourceBefore(")")));
                return new J.DoWhileLoop(randomId(), fmt, Markers.EMPTY,
                        JRightPadded.build(body).withAfter(beforeWhile),
                        padLeft(EMPTY, condition));
            }));
        }

        @Override
        public void visitWhileLoop(WhileStatement loop) {
            queue.add(labeled(loop, () -> {
                Space fmt = sourceBefore("while");
                return new J.WhileLoop(randomId(), fmt, Markers.EMPTY,
                        new J.ControlParentheses<>(randomId(), sourceBefore("("), Markers.EMPTY,
                                JRightPadded.build((Expression) doVisit(loop.getBooleanExpression().getExpression()))
                                        .withAfter(sourceBefore(")"))),
                        JRightPadded.build(visitBody(loop.getLoopBlock()))
                );
            }));
        }

        private JRightPadded<Statement> visitBranch(org.codehaus.groovy.ast.stmt.Statement branch) {
            Statement body = visitBody(branch);
            // The `;` of an empty body is already on the `J.Empty`
            return body instanceof J.Empty ? JRightPadded.build(body) : maybeSemicolon(body);
        }

        private boolean atElse() {
            int saveCursor = cursor;
            whitespace();
            int end = cursor + "else".length();
            boolean atElse = source.startsWith("else", cursor) &&
                             (end == source.length() || !Character.isJavaIdentifierPart(source.charAt(end)));
            cursor = saveCursor;
            return atElse;
        }

        /**
         * An {@link EmptyStatement} body of a loop or an `if`, as in {@code for (...);}, contributes nothing to the queue. The
         * terminating {@code ;} is carried on the {@link J.Empty} as a marker, since the Groovy printer emits
         * statement terminators only where the source has one.
         */
        private Statement visitBody(org.codehaus.groovy.ast.stmt.Statement block) {
            Statement body = doVisit(block);
            if (body != null) {
                return body;
            }
            Space prefix = whitespace();
            Markers markers = Markers.EMPTY;
            if (cursor < source.length() && source.charAt(cursor) == ';') {
                skip(";");
                markers = markers.add(new Semicolon(randomId()));
            }
            return new J.Empty(randomId(), prefix, markers);
        }

        private <J2 extends J> List<JRightPadded<J2>> convertAll(List<? extends ASTNode> nodes,
                                                                 Function<ASTNode, Space> innerSuffix,
                                                                 Function<ASTNode, Space> suffix,
                                                                 Function<ASTNode, Markers> markers) {
            if (nodes.isEmpty()) {
                return emptyList();
            }
            List<JRightPadded<J2>> converted = new ArrayList<>(nodes.size());
            for (int i = 0; i < nodes.size(); i++) {
                converted.add(convert(nodes.get(i), i == nodes.size() - 1 ? suffix : innerSuffix, markers));
            }
            return converted;
        }

        private <J2 extends J> List<JRightPadded<J2>> convertAll(List<? extends ASTNode> nodes,
                                                                 Function<ASTNode, Space> innerSuffix,
                                                                 Function<ASTNode, Space> suffix) {
            return convertAll(nodes, innerSuffix, suffix, n -> Markers.EMPTY);
        }

        private <J2 extends J> JRightPadded<J2> convert(ASTNode node, Function<ASTNode, Space> suffix) {
            return convert(node, suffix, n -> Markers.EMPTY);
        }

        private <J2 extends J> JRightPadded<J2> convert(ASTNode node, Function<ASTNode, Space> suffix, Function<ASTNode, Markers> markers) {
            J2 j = doVisit(node);
            return padRight(j, suffix.apply(node), markers.apply(node));
        }

        private List<JRightPadded<Statement>> convertStatements(List<? extends ASTNode> nodes) {
            if (nodes.isEmpty()) {
                return emptyList();
            }

            List<JRightPadded<Statement>> converted = new ArrayList<>(nodes.size());
            for (ASTNode node : nodes) {
                Statement statement = doVisit(node);
                converted.add(maybeSemicolon(statement));
            }

            return converted;
        }

        @SuppressWarnings({"unchecked", "ConstantConditions"})
        private <T> T pollQueue() {
            return (T) queue.poll();
        }
    }

    private static JRightPadded<Expression> newRightPadded(
        Expression exp,
        Space after,
        @Nullable Space trailingCommaSuffix
    ) {
        JRightPadded<Expression> arg = JRightPadded.build(exp).withAfter(after);
        if (trailingCommaSuffix != null) {
            arg = arg.withMarkers(exp.getMarkers().add(new TrailingComma(randomId(), trailingCommaSuffix)));
        }
        return arg;
    }

  // handle the obscure case where there are empty parens ahead of a closure
    private Markers handlesCaseWhereEmptyParensAheadOfClosure(ArgumentListExpression args, Markers markers) {
        if (args.getExpressions().size() == 1 && args.getExpressions().get(0) instanceof ClosureExpression) {
            int saveCursor = cursor;
            Space argPrefix = whitespace();
            if (source.charAt(cursor) == '(') {
                skip("(");
                Space infix = whitespace();
                if (source.charAt(cursor) == ')') {
                    skip(")");
                    markers = markers.add(new EmptyArgumentListPrecedesArgument(randomId(), argPrefix, infix));
                } else {
                    cursor = saveCursor;
                }
            } else {
                cursor = saveCursor;
            }
        }
        return markers;
    }

    private JRightPadded<Statement> convertTopLevelStatement(SourceUnit unit, ASTNode node) {
        if (node instanceof ClassNode) {
            ClassNode classNode = (ClassNode) node;
            RewriteGroovyClassVisitor classVisitor = new RewriteGroovyClassVisitor(unit);
            classVisitor.visitClass(classNode);
            return JRightPadded.build(classVisitor.pollQueue());
        } else if (node instanceof MethodNode) {
            MethodNode methodNode = (MethodNode) node;
            RewriteGroovyClassVisitor classVisitor = new RewriteGroovyClassVisitor(unit);
            classVisitor.visitMethod(methodNode);
            return JRightPadded.build(classVisitor.pollQueue());
        } else if (node instanceof ImportNode) {
            ImportNode importNode = (ImportNode) node;
            Space importPrefix = sourceBefore("import");
            JLeftPadded<Boolean> statik = importNode.isStatic() ? padLeft(sourceBefore("static"), true) : padLeft(EMPTY, false);
            Space space = whitespace();
            J.FieldAccess qualid = buildImportQualid(importNode, space);
            JLeftPadded<J.Identifier> alias = null;
            if (sourceStartsWith("as", "\n", " ")) {
                alias = padLeft(sourceBefore("as"), new J.Identifier(randomId(), whitespace(), Markers.EMPTY, emptyList(), name(), null, null));
            }
            return maybeSemicolon(new J.Import(randomId(), importPrefix, Markers.EMPTY, statik, qualid, alias));
        }

        RewriteGroovyVisitor groovyVisitor = new RewriteGroovyVisitor(node, new RewriteGroovyClassVisitor(unit));
        node.visit(groovyVisitor);
        return maybeSemicolon(groovyVisitor.pollQueue());
    }

    // The groovy compiler discards these annotations in favour of other transform annotations,
    // so they must be parsed by hand when found in source.
    private static final Class<?>[] DISCARDED_TRANSFORM_ANNOTATIONS = {Canonical.class, CompileDynamic.class, Immutable.class, groovy.transform.Synchronized.class};

    public List<J.Annotation> visitAndGetAnnotations(AnnotatedNode node, RewriteGroovyClassVisitor classVisitor) {
        if (node.getAnnotations().isEmpty()) {
            return emptyList();
        }
        return visitAnnotations(new ArrayList<>(node.getAnnotations()), classVisitor);
    }

    // Groovy allows annotations and modifiers in any order; split them the way the Java parser does
    private ModifierResults visitModifiersAndAnnotations(AnnotatedNode node, RewriteGroovyClassVisitor classVisitor) {
        List<AnnotationNode> remaining = new ArrayList<>(node.getAnnotations());
        List<J.Annotation> leadingAnnotations = visitAnnotations(remaining, classVisitor);
        List<J.Modifier> modifiers = new ArrayList<>();
        List<J.Annotation> annotations = emptyList();
        String keyword;
        while ((keyword = nextModifierKeyword()) != null) {
            modifiers.add(new J.Modifier(randomId(), whitespace(), Markers.EMPTY, keyword, modifierNameToType.get(keyword), annotations));
            skip(keyword);
            annotations = visitAnnotations(remaining, classVisitor);
        }
        return new ModifierResults(leadingAnnotations, modifiers, annotations);
    }

    private List<J.Annotation> visitAnnotations(List<AnnotationNode> remaining, RewriteGroovyClassVisitor classVisitor) {
        List<J.Annotation> paramAnnotations = new ArrayList<>(remaining.size());
        // Match in source order, since transforms can reorder or re-add a node's annotations
        boolean visited = true;
        while (visited) {
            visited = false;
            for (Class<?> discarded : DISCARDED_TRANSFORM_ANNOTATIONS) {
                if (sourceStartsWithName("@" + discarded.getSimpleName()) || sourceStartsWithName("@" + discarded.getCanonicalName())) {
                    paramAnnotations.add(visitAnnotation(new AnnotationNode(new ClassNode(discarded)), classVisitor));
                    visited = true;
                }
            }

            for (Iterator<AnnotationNode> it = remaining.iterator(); it.hasNext(); ) {
                AnnotationNode annotationNode = it.next();
                if (appearsInSource(annotationNode)) {
                    paramAnnotations.add(visitAnnotation(annotationNode, classVisitor));
                    it.remove();
                    visited = true;
                    break;
                }
            }

            // Groovy also drops some annotations whose classes it can't resolve, e.g. on trait fields
            String unresolved = visited ? null : annotationNameInSource();
            if (unresolved != null) {
                ImportNode imported = unresolved.indexOf('.') < 0 ? classVisitor.getSourceUnit().getAST().getImport(unresolved) : null;
                paramAnnotations.add(visitAnnotation(new AnnotationNode(imported != null ? imported.getType() : ClassHelper.make(unresolved)), classVisitor));
                visited = true;
            }
        }
        return paramAnnotations;
    }

    private @Nullable String annotationNameInSource() {
        int start = indexOfNextNonWhitespace(cursor, source) + 1;
        if (start >= source.length() || source.charAt(start - 1) != '@' || !Character.isJavaIdentifierStart(source.charAt(start))) {
            return null;
        }
        int end = start;
        while (end < source.length() && (isJavaIdentifierPart(source.charAt(end)) || source.charAt(end) == '.')) {
            end++;
        }
        String name = source.substring(start, end);
        return "interface".equals(name) ? null : name;
    }

    public J.Annotation visitAnnotation(AnnotationNode annotation, RewriteGroovyClassVisitor classVisitor) {
        RewriteGroovyVisitor bodyVisitor = new RewriteGroovyVisitor(annotation, classVisitor);
        String lastArgKey = annotation.getMembers().keySet().stream().reduce("", (k1, k2) -> k2);
        Space prefix = sourceBefore("@");
        NameTree annotationType = visitTypeTree(annotation.getClassNode());
        JContainer<Expression> arguments = null;
        // AST transforms like @Immutable can attach synthetic members to other annotations
        // (e.g. @ToString) that don't appear in source — only parse arguments if "(" is actually next.
        if (!annotation.getMembers().isEmpty() && sourceStartsWith("(")) {
            arguments = JContainer.build(
                    sourceBefore("("),
                    annotation.getMembers().entrySet().stream()
                            // Non-value implicit properties should not be represented in our LST.
                            .filter(it -> sourceStartsWith(it.getKey()) || "value".equals(it.getKey()))
                            .map(arg -> {
                                boolean isImplicitValue = "value".equals(arg.getKey()) && !sourceStartsWith("value");
                                Space argPrefix = isImplicitValue ? whitespace() : sourceBefore(arg.getKey());
                                Space isSign = isImplicitValue ? null : sourceBefore("=");
                                Expression expression;
                                if (arg.getValue() instanceof AnnotationConstantExpression) {
                                    expression = visitAnnotation((AnnotationNode) ((AnnotationConstantExpression) arg.getValue()).getValue(), classVisitor);
                                } else {
                                    expression = recoverFoldedAnnotationMemberValue(arg.getValue(), bodyVisitor);
                                }
                                Expression element = isImplicitValue ? expression.withPrefix(argPrefix) :
                                        (new J.Assignment(randomId(), argPrefix, Markers.EMPTY,
                                                new J.Identifier(randomId(), EMPTY, Markers.EMPTY, emptyList(), arg.getKey(), null, null),
                                                padLeft(isSign, expression), null));
                                return JRightPadded.build(element)
                                        .withAfter(arg.getKey().equals(lastArgKey) ? sourceBefore(")") : sourceBefore(","));
                            })
                            .collect(toList()),
                    Markers.EMPTY
            );
            // Rare scenario where annotation does only have non-value implicit properties
            if (arguments.getElements().isEmpty()) {
                arguments = null;
            }
        } else if (sourceStartsWith("(")) {
            // Annotation with empty arguments like @Foo()
            arguments = JContainer.build(sourceBefore("("),
                    singletonList(JRightPadded.build(new J.Empty(randomId(), sourceBefore(")"), Markers.EMPTY))),
                    Markers.EMPTY);
        }

        return new J.Annotation(randomId(), prefix, Markers.EMPTY, annotationType, arguments);
    }

    /**
     * Under {@code @CompileStatic}, Groovy's compiler folds constant references like
     * {@code TestConstants.CATEGORY} inside nested annotation arguments into a
     * {@link ConstantExpression} carrying the resolved value. When that happens, the original
     * source position is preserved via {@code setSourcePosition}, but the AST node no longer
     * matches what is in the source. Recover the original identifier chain from source so the
     * round-trip is preserved.
     */
    private Expression recoverFoldedAnnotationMemberValue(org.codehaus.groovy.ast.expr.Expression value, RewriteGroovyVisitor bodyVisitor) {
        if (value instanceof ConstantExpression && !(value instanceof AnnotationConstantExpression)) {
            int savedCursor = cursor;
            Space prefix = whitespace();
            if (cursor < source.length()) {
                char c = source.charAt(cursor);
                boolean isKeywordLiteral = source.startsWith("null", cursor) ||
                        source.startsWith("true", cursor) ||
                        source.startsWith("false", cursor);
                if (Character.isJavaIdentifierStart(c) && !isKeywordLiteral) {
                    String name = name();
                    if (!name.isEmpty()) {
                        return TypeTree.build(name, null)
                                .withType(typeMapping.type(value.getType()))
                                .withPrefix(prefix);
                    }
                }
            }
            cursor = savedCursor;
        }
        return bodyVisitor.doVisit(value);
    }

    /// Groovy leaves a dynamic binary expression typed `Object` until static type checking, which
    /// parsing never reaches, so derive the result type from the operands the way Groovy's
    /// `NumberMath` and operator methods resolve them at runtime.
    private @Nullable JavaType binaryType(J.Binary.Type op, @Nullable JavaType left, @Nullable JavaType right,
                                          @Nullable JavaType groovyType) {
        if (groovyType != null && !TypeUtils.isObject(groovyType)) {
            return groovyType;
        }
        left = upperBound(left);
        right = upperBound(right);
        switch (op) {
            case Equal:
            case NotEqual:
            case LessThan:
            case LessThanOrEqual:
            case GreaterThan:
            case GreaterThanOrEqual:
            case And:
            case Or:
                return JavaType.Primitive.Boolean;
            case Addition:
                if (TypeUtils.isString(left)) {
                    return left;
                }
                if (TypeUtils.isString(right) && numberKind(left) != null) {
                    return right;
                }
                break;
            case BitAnd:
            case BitOr:
            case BitXor:
                if (unboxed(left) == JavaType.Primitive.Boolean && unboxed(right) == JavaType.Primitive.Boolean) {
                    return JavaType.Primitive.Boolean;
                }
                break;
            default:
                break;
        }

        NumberKind leftKind = numberKind(left);
        NumberKind rightKind = numberKind(right);
        if (leftKind == null || rightKind == null) {
            return groovyType;
        }
        NumberKind widest = leftKind.compareTo(rightKind) >= 0 ? leftKind : rightKind;
        switch (op) {
            case Addition:
            case Subtraction:
            case Multiplication:
                return numberType(widest);
            case Division:
                return numberType(widest == NumberKind.FLOATING ? NumberKind.FLOATING : NumberKind.BIG_DECIMAL);
            case Modulo:
            case BitAnd:
            case BitOr:
            case BitXor:
                return widest.isIntegral() ? numberType(widest) : groovyType;
            case LeftShift:
            case RightShift:
            case UnsignedRightShift:
                return leftKind.isIntegral() && rightKind.isIntegral() ? numberType(leftKind) : groovyType;
            default:
                return groovyType;
        }
    }

    /// Decimal literals are modeled as `double` literals, but Groovy evaluates an unsuffixed one as `BigDecimal`.
    private @Nullable JavaType operandType(org.codehaus.groovy.ast.expr.Expression groovyOperand, Expression operand) {
        return groovyOperand instanceof ConstantExpression && groovyOperand.getType() == ClassHelper.BigDecimal_TYPE ?
                typeMapping.type(ClassHelper.BigDecimal_TYPE) : operand.getType();
    }

    private enum NumberKind {
        INT, LONG, BIG_INTEGER, BIG_DECIMAL, FLOATING;

        boolean isIntegral() {
            return this == INT || this == LONG || this == BIG_INTEGER;
        }
    }

    private static @Nullable NumberKind numberKind(@Nullable JavaType type) {
        if (TypeUtils.isOfClassType(type, "java.math.BigInteger")) {
            return NumberKind.BIG_INTEGER;
        }
        if (TypeUtils.isOfClassType(type, "java.math.BigDecimal")) {
            return NumberKind.BIG_DECIMAL;
        }
        JavaType.Primitive primitive = unboxed(type);
        if (primitive == null) {
            return null;
        }
        switch (primitive) {
            case Byte:
            case Char:
            case Short:
            case Int:
                return NumberKind.INT;
            case Long:
                return NumberKind.LONG;
            case Float:
            case Double:
                return NumberKind.FLOATING;
            default:
                return null;
        }
    }

    private static @Nullable JavaType upperBound(@Nullable JavaType type) {
        while (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable variable = (JavaType.GenericTypeVariable) type;
            if (variable.getVariance() != JavaType.GenericTypeVariable.Variance.COVARIANT || variable.getBounds().isEmpty()) {
                return null;
            }
            type = variable.getBounds().get(0);
        }
        return type;
    }

    private static JavaType.@Nullable Primitive unboxed(@Nullable JavaType type) {
        if (type instanceof JavaType.Primitive) {
            return (JavaType.Primitive) type;
        }
        if (type instanceof JavaType.FullyQualified) {
            JavaType.Primitive primitive = JavaType.Primitive.fromClassName(((JavaType.FullyQualified) type).getFullyQualifiedName());
            return primitive == JavaType.Primitive.String ? null : primitive;
        }
        return null;
    }

    private JavaType numberType(NumberKind kind) {
        switch (kind) {
            case INT:
                return JavaType.Primitive.Int;
            case LONG:
                return JavaType.Primitive.Long;
            case BIG_INTEGER:
                return typeMapping.type(ClassHelper.BigInteger_TYPE);
            case BIG_DECIMAL:
                return typeMapping.type(ClassHelper.BigDecimal_TYPE);
            default:
                return JavaType.Primitive.Double;
        }
    }

    private static LineColumn pos(ASTNode node) {
        return new LineColumn(node.getLineNumber(), node.getColumnNumber());
    }

    /**
     * The owner of an initializer block's locals, matching the Java parsers' owner for them:
     * a method with no name, a void return and no parameters.
     */
    private static MethodNode initializer(ClassNode clazz, BlockStatement block, boolean isStatic) {
        MethodNode initializer = new MethodNode("", isStatic ? Modifier.STATIC : 0, ClassHelper.VOID_TYPE,
                Parameter.EMPTY_ARRAY, ClassNode.EMPTY_ARRAY, block);
        initializer.setDeclaringClass(clazz);
        return initializer;
    }

    /**
     * Called with the cursor at the declaration, which serves as its position since Groovy gives
     * some declarations, such as catch parameters, no source position.
     */
    private JavaType.@Nullable Variable declareLocalVariable(Variable variable, ClassNode type) {
        JavaType.Variable variableType = typeMapping.variableType(variable.getName(), type, enclosingMethods.peek(), cursor);
        if (variableType != null) {
            localVariableTypes.put(variable, variableType);
        }
        return variableType;
    }

    /**
     * As in Java, an explicitly typed variable has its declared type rather than its initializer's.
     */
    private static ClassNode declaredType(VariableExpression variable) {
        return variable.isDynamicTyped() ? staticType((org.codehaus.groovy.ast.expr.Expression) variable) : variable.getOriginType();
    }

    private JavaType.@Nullable Variable referencedVariableType(@Nullable Variable variable) {
        if (variable instanceof FieldNode) {
            return typeMapping.variableType((FieldNode) variable);
        } else if (variable instanceof PropertyNode) {
            return typeMapping.variableType(((PropertyNode) variable).getField());
        }
        return variable == null ? null : localVariableTypes.get(variable);
    }

    private int sourceOffset(ASTNode node) {
        return sourceOffset(node.getLineNumber(), node.getColumnNumber());
    }

    /**
     * Since Groovy 3 a column counts code points, so a supplementary character such as an emoji takes up one
     * column but two characters of the source. Sources without one skip the scan.
     */
    private int sourceOffset(int line, int column) {
        int offset = sourceLineNumberOffsets[line - 1];
        if (!columnsCountCodePoints) {
            return offset + column - 1;
        }
        for (int i = 1; i < column && offset < source.length(); i++) {
            offset += Character.charCount(source.codePointAt(offset));
        }
        return offset;
    }

    private int lineOf(int position) {
        int line = Arrays.binarySearch(sourceLineNumberOffsets, position);
        return line >= 0 ? line + 1 : -line - 1;
    }

    /**
     * The inverse of {@link #sourceOffset(int, int)}.
     */
    private int columnOf(int line, int offset) {
        int lineStart = sourceLineNumberOffsets[line - 1];
        return (columnsCountCodePoints ? source.codePointCount(lineStart, offset) : offset - lineStart) + 1;
    }

    private static boolean hasSourceRange(ASTNode node) {
        return node.getLineNumber() > 0 && node.getLastLineNumber() > 0;
    }

    private static boolean isSynthetic(ASTNode node) {
        return node.getLineNumber() == -1;
    }

    // Compared by name because LambdaExpression does not exist in Groovy 2
    private static boolean isLambda(@Nullable Object node) {
        return node != null && "org.codehaus.groovy.ast.expr.LambdaExpression".equals(node.getClass().getName());
    }

    @Value
    private static class ModifierResults {
        List<J.Annotation> leadingAnnotations;
        List<J.Modifier> modifiers;
        /** Annotations after the last modifier, which belong to the type or name that follows. */
        List<J.Annotation> trailingAnnotations;

        List<J.Annotation> getAllAnnotations() {
            List<J.Annotation> all = new ArrayList<>(leadingAnnotations);
            for (J.Modifier modifier : modifiers) {
                all.addAll(modifier.getAnnotations());
            }
            all.addAll(trailingAnnotations);
            return all;
        }

        TypeTree annotate(TypeTree typeExpr) {
            if (trailingAnnotations.isEmpty()) {
                return typeExpr;
            }
            return new J.AnnotatedType(randomId(), trailingAnnotations.get(0).getPrefix(), Markers.EMPTY,
                    ListUtils.mapFirst(trailingAnnotations, a -> a.withPrefix(EMPTY)), typeExpr);
        }
    }

    @Value
    private static class LineColumn implements Comparable<LineColumn> {
        int line;
        int column;

        @Override
        public int compareTo(@NonNull LineColumn lc) {
            return line != lc.line ? line - lc.line : column - lc.column;
        }
    }

    private <T> JRightPadded<T> padRight(T tree, Space right) {
        return padRight(tree, right, Markers.EMPTY);
    }

    private <T> JRightPadded<T> padRight(T tree, Space right, Markers markers) {
        return new JRightPadded<>(tree, right, markers);
    }

    /**
     * Detects the "unwrapped" desugared form of a try-with-resources that has no catch or finally clause.
     * Groovy 4 desugars such a statement into a bare block of the shape
     * {@code [resourceDecl, __$$primaryExc decl, TryCatchStatement]} rather than wrapping it in an
     * enclosing {@link TryCatchStatement}. The synthetic {@code __$$primaryExc} primary-exception holder is
     * what distinguishes it from an ordinary user-authored block.
     */
    private static boolean isUnwrappedDesugaredResourceBlock(BlockStatement block) {
        List<org.codehaus.groovy.ast.stmt.Statement> stmts = block.getStatements();
        if (stmts.size() < 3 || !(stmts.get(stmts.size() - 1) instanceof TryCatchStatement)) {
            return false;
        }
        org.codehaus.groovy.ast.stmt.Statement primaryExc = stmts.get(stmts.size() - 2);
        if (primaryExc instanceof ExpressionStatement &&
                ((ExpressionStatement) primaryExc).getExpression() instanceof DeclarationExpression) {
            org.codehaus.groovy.ast.expr.Expression left = ((DeclarationExpression) ((ExpressionStatement) primaryExc).getExpression()).getLeftExpression();
            return left instanceof VariableExpression && ((VariableExpression) left).getName().startsWith("__$$primaryExc");
        }
        return false;
    }

    /**
     * Groovy 4 desugars each try-with-resource into:
     * BlockStatement -> BlockStatement -> [resourceDecl, sentinel, innerTryCatchStatement]
     */
    private static boolean isDesugaredResourceBlock(org.codehaus.groovy.ast.stmt.Statement stmt) {
        if (!(stmt instanceof BlockStatement)) return false;
        List<org.codehaus.groovy.ast.stmt.Statement> stmts = ((BlockStatement) stmt).getStatements();
        if (stmts.isEmpty() || !(stmts.get(0) instanceof BlockStatement)) return false;
        List<org.codehaus.groovy.ast.stmt.Statement> inner = ((BlockStatement) stmts.get(0)).getStatements();
        return inner.size() >= 3 && inner.get(inner.size() - 1) instanceof TryCatchStatement;
    }

    private <T> JLeftPadded<T> padLeft(Space left, T tree) {
        return new JLeftPadded<>(left, tree, Markers.EMPTY);
    }

    private boolean isDigitAt(int i) {
        return i < source.length() && Character.isDigit(source.charAt(i));
    }

    private boolean isExponentSign(int i) {
        char c = source.charAt(i);
        return (c == '+' || c == '-') && i > 0 &&
               (source.charAt(i - 1) == 'e' || source.charAt(i - 1) == 'E') && isDigitAt(i + 1);
    }

    private int positionOfNext(String untilDelim) {
        boolean inMultiLineComment = false;
        boolean inSingleLineComment = false;

        int delimIndex = cursor;
        for (; delimIndex < source.length() - untilDelim.length() + 1; delimIndex++) {
            if (inSingleLineComment) {
                if (source.charAt(delimIndex) == '\n') {
                    inSingleLineComment = false;
                }
            } else {
                if (source.length() - untilDelim.length() > delimIndex + 1) {
                    switch (source.substring(delimIndex, delimIndex + 2)) {
                        case "//":
                            inSingleLineComment = !inMultiLineComment;
                            delimIndex++;
                            break;
                        case "/*":
                            inMultiLineComment = true;
                            delimIndex++;
                            break;
                        case "*/":
                            inMultiLineComment = false;
                            delimIndex = delimIndex + 2;
                            break;
                    }
                }

                if (!inMultiLineComment && !inSingleLineComment) {
                    if (source.startsWith(untilDelim, delimIndex)) {
                        break; // found it!
                    }
                }
            }
        }

        return delimIndex > source.length() - untilDelim.length() ? -1 : delimIndex;
    }

    /**
     * Get all whitespace characters of the source file between the cursor and the first non-whitespace character.
     * The cursor will be moved before first non-whitespace character.
     */
    private Space whitespace() {
        int endIndex = indexOfNextNonWhitespace(cursor, source);
        Space space = format(source, cursor, endIndex);
        cursor = endIndex;
        return space;
    }

    /**
     * Move the cursor after the token.
     */
    private @Nullable String skip(@Nullable String token) {
        if (token == null) {
            //noinspection ConstantConditions
            return null;
        }
        if (source.startsWith(token, cursor)) {
            cursor += token.length();
        }
        return token;
    }

    @SuppressWarnings("SameParameterValue")
    private <T extends TypeTree & Expression> T typeTree(@Nullable ClassNode classNode) {
        return typeTree(classNode, false);
    }

    private <T extends TypeTree & Expression> T typeTree(@Nullable ClassNode classNode, boolean inferredType) {
        if (classNode != null && classNode.isArray()) {
            //noinspection unchecked
            return (T) arrayType(classNode);
        }
        Space prefix = whitespace();
        List<JRightPadded<J.Identifier>> parts = new ArrayList<>();
        Space beforeName = EMPTY;
        while (true) {
            int start = cursor;
            while (cursor < source.length() && (isJavaIdentifierPart(source.charAt(cursor)) || source.charAt(cursor) == '*')) {
                cursor++;
            }
            String segment = source.substring(start, cursor);
            J.Identifier identifier = new J.Identifier(randomId(), beforeName, Markers.EMPTY, emptyList(), segment, null, null);
            int afterName = cursor;
            Space beforeDot = whitespace();
            boolean hasDot = cursor < source.length() && source.charAt(cursor) == '.' && !source.startsWith("..", cursor);
            int nextName = hasDot ? indexOfNextNonWhitespace(cursor + 1, source) : source.length();
            if (nextName >= source.length() || !(Character.isJavaIdentifierStart(source.charAt(nextName)) || source.charAt(nextName) == '*')) {
                cursor = afterName;
                parts.add(padRight(identifier, EMPTY));
                break;
            }
            parts.add(padRight(identifier, beforeDot));
            cursor++;
            beforeName = whitespace();
        }

        // Walk classNode's outer-class chain (outermost first) and align it
        // with the trailing segments of the source name. The leaf class is
        // always the last segment of any reference; everything before the
        // class-chain alignment is package prefix.
        List<ClassNode> classChain = new ArrayList<>();
        for (ClassNode c = classNode; c != null; c = c.getOuterClass()) {
            classChain.add(0, c);
        }
        int classChainStart = parts.size() - classChain.size();

        Expression expr = null;
        for (int i = 0; i < parts.size(); i++) {
            J.Identifier part = parts.get(i).getElement();

            JavaType segmentType = null;
            int classIdx = i - classChainStart;
            if (classIdx >= 0 && classIdx < classChain.size()) {
                JavaType t = typeMapping.type(classChain.get(classIdx));
                segmentType = t instanceof JavaType.Parameterized ? ((JavaType.Parameterized) t).getType() : t;
            }

            if (i == 0) {
                expr = part.withType(segmentType);
            } else {
                expr = new J.FieldAccess(
                        randomId(),
                        EMPTY,
                        Markers.EMPTY,
                        expr,
                        padLeft(parts.get(i - 1).getAfter(), part),
                        segmentType
                );
            }
        }

        assert expr != null;
        if (classNode != null) {
            boolean isAnonymousClassWithGenericSuper = classNode instanceof InnerClassNode &&
                    classNode.getUnresolvedSuperClass() != null &&
                    classNode.getUnresolvedSuperClass().isUsingGenerics() &&
                    !classNode.getUnresolvedSuperClass().isGenericsPlaceHolder() &&
                    classNode.getGenericsTypes() == null;
            if ((isAnonymousClassWithGenericSuper || (classNode.isUsingGenerics() && !classNode.isGenericsPlaceHolder())) && sourceStartsWith("<")) {
                JContainer<Expression> typeParameters = inferredType ?
                        JContainer.build(sourceBefore("<"), singletonList(padRight(new J.Empty(randomId(), EMPTY, Markers.EMPTY), sourceBefore(">"))), Markers.EMPTY) :
                        visitTypeParameterizations(isAnonymousClassWithGenericSuper ? classNode.getUnresolvedSuperClass().getGenericsTypes() : classNode.getGenericsTypes());
                expr = new J.ParameterizedType(randomId(), EMPTY, Markers.EMPTY, (NameTree) expr, typeParameters, typeMapping.type(classNode));
            }
        }
        return expr.withPrefix(prefix);
    }

    private TypeTree arrayType(ClassNode classNode) {
        ClassNode typeTree = classNode.getComponentType();
        int count = 1;
        while (typeTree.isArray()) {
            count++;
            typeTree = typeTree.getComponentType();
        }
        Space prefix = whitespace();
        TypeTree elemType = typeTree(typeTree);
        JLeftPadded<Space> dimension = sourceStartsWith("...") ? null : padLeft(sourceBefore("["), sourceBefore("]"));
        return new J.ArrayType(randomId(), prefix, Markers.EMPTY,
                count == 1 ? elemType : mapDimensions(elemType, classNode.getComponentType()),
                null,
                dimension,
                typeMapping.type(classNode));
    }

    private TypeTree mapDimensions(TypeTree baseType, ClassNode classNode) {
        if (classNode.isArray()) {
            int saveCursor = cursor;
            Space prefix = whitespace();
            if (cursor < source.length() && source.charAt(cursor) == '[') {
                JLeftPadded<Space> dimension = padLeft(sourceBefore("["), sourceBefore("]"));
                return new J.ArrayType(
                        randomId(),
                        prefix,
                        Markers.EMPTY,
                        mapDimensions(baseType, classNode.getComponentType()),
                        null,
                        dimension,
                        typeMapping.type(classNode)
                );
            }
            cursor = saveCursor;
        }
        return baseType;
    }

    /**
     * Get all characters of the source file between the cursor and the given delimiter.
     * The cursor will be moved past the delimiter.
     */
    private Space sourceBefore(String untilDelim) {
        int delimIndex = positionOfNext(untilDelim);
        if (delimIndex < 0) {
            return EMPTY; // unable to find this delimiter
        }

        if (delimIndex == cursor) {
            cursor += untilDelim.length();
            return EMPTY;
        }

        Space space = format(source, cursor, delimIndex);
        cursor = delimIndex + untilDelim.length(); // advance past the delimiter
        return space;
    }

    /**
     * Tests if the source beginning at the current cursor starts with the specified delimiter.
     * Whitespace characters are excluded, the cursor will not be moved.
     */
    private boolean sourceStartsWith(String delimiter) {
        return source.startsWith(delimiter, indexOfNextNonWhitespace(cursor, source));
    }

    private boolean sourceStartsWith(String delimiter, String... optionalSuffixes) {
        int whitespaceIndex = indexOfNextNonWhitespace(cursor, source);
        boolean startsWith = source.startsWith(delimiter, whitespaceIndex);
        if (startsWith) {
            for (String suffix : optionalSuffixes) {
                if (source.startsWith(suffix, whitespaceIndex + delimiter.length())) {
                    return true;
                }
            }
            return optionalSuffixes.length == 0;
        }
        return false;
    }


    /**
     * Determines if the character at the specified {@code index} in the {@code source} is escaped.
     * A character is considered escaped if it is preceded by an odd number of consecutive backslashes.
     *
     * @param index The index in the string to check for escaping.
     *              This must be a valid index within the range of {@code source}.
     * @return {@code true} if the character at the given index is escaped, {@code false} otherwise.
     * @throws StringIndexOutOfBoundsException If the {@code index} is not within the valid range of the source string.
     */
    private boolean isEscaped(int index) {
        int backslashCount = 0;
        while (index > 0 && source.charAt(index - 1) == '\\') {
            backslashCount++;
            index--;
        }
        return backslashCount % 2 != 0;
    }

    /**
     * Determines if a $ character in a GString is escaped based on the delimiter type.
     * For slashy strings, $$ escapes a dollar sign and $ followed by the closing delimiter is treated as literal.
     * For other string types, backslash escaping is used.
     */
    private boolean isEscaped(int index, Delimiter delimiter) {
        if (index < 0) {
            return false;
        }

        // Slashy-type strings use different escaping: $$ for literal $ and $ before closing delimiter
        if (delimiter.isSlashyStringDelimiter() || delimiter.isDollarSlashyStringDelimiter()) {
            if (index + 1 < source.length()) {
                if (source.charAt(index + 1) == '$') {
                    return true; // $$ escapes a dollar sign
                }
                // For slashy strings (not dollar-slashy), $ before closing delimiter is also literal
                return delimiter.isSlashyStringDelimiter() && source.startsWith(delimiter.close, index + 1);
            }
            return false;
        }

        // Regular strings use backslash escaping
        return isEscaped(index);
    }

    /**
     * Returns the quoted method name at the cursor, such as {@code 'foo bar'} or {@code '''foo bar'''}, quotes included,
     * or null when the cursor is not on a quote. The cursor will not be moved.
     */
    private @Nullable String quotedMethodName() {
        String delim;
        if (source.startsWith("'''", cursor) || source.startsWith("\"\"\"", cursor)) {
            delim = source.substring(cursor, cursor + 3);
        } else if (source.charAt(cursor) == '"' || source.charAt(cursor) == '\'') {
            delim = String.valueOf(source.charAt(cursor));
        } else {
            return null;
        }
        return sourceSubstring(cursor, delim) + delim;
    }

    /**
     * Returns a string that is a part of this source. The substring begins at the specified beginIndex and extends until delimiter.
     * The cursor will not be moved.
     */
    private String sourceSubstring(int beginIndex, String untilDelim) {
        int fromIndex = Math.max(beginIndex, cursor + untilDelim.length());
        int endIndex = source.indexOf(untilDelim, fromIndex);
        if (endIndex < 0) {
            throw new IllegalArgumentException(
                "Couldn't find delimiter: " + untilDelim + " with fromIndex: " + fromIndex
            );
        }
        // don't stop if the last char is escaped.
        // Fixed a potential infinite loop by correctly handling escaped delimiters in the source string.
        while (isEscaped(endIndex)) {
            endIndex = source.indexOf(untilDelim, endIndex + 1);
        }
        if (endIndex < 0) {
            throw new IllegalArgumentException(
                "Couldn't find unescaped delimiter: " + untilDelim + " with fromIndex: " + fromIndex
            );
        }
        return source.substring(beginIndex, closingDelimiterIndex(endIndex, untilDelim));
    }

    /// Groovy reads one or two quotes directly before the closing delimiter of a triple-quoted string as part of
    /// its content, so `'''a''''` is the string `a'`.
    ///
    /// @param index where the first occurrence of `close` starts
    /// @return where the closing delimiter actually starts
    private int closingDelimiterIndex(int index, String close) {
        if (!"'''".equals(close) && !"\"\"\"".equals(close)) {
            return index;
        }
        int run = 0;
        while (index + run < source.length() && source.charAt(index + run) == close.charAt(0)) {
            run++;
        }
        return run == 4 || run == 5 ? index + run - 3 : index;
    }

    /**
     * Reads a constant (literal) segment of a GString, starting at the current {@code cursor} and
     * ending just before either the next interpolation sign ({@code $}) or the closing delimiter.
     * Unlike {@link #sourceSubstring(int, String)} this does not scan the entire remaining source
     * for the closing delimiter, which is unreliable for multi-line strings that may contain
     * embedded quote sequences.
     */
    private String readConstantSegmentBeforeNextInterpolation(Delimiter delimiter) {
        int indexNextSign = source.indexOf("$", cursor);
        while (indexNextSign != -1 && isEscaped(indexNextSign, delimiter)) {
            indexNextSign = source.indexOf("$", indexNextSign + 1);
        }
        int indexCloseDelim = source.indexOf(delimiter.close, cursor);
        while (indexCloseDelim != -1 && isEscaped(indexCloseDelim)) {
            indexCloseDelim = source.indexOf(delimiter.close, indexCloseDelim + 1);
        }
        int endIndex;
        if (indexNextSign == -1) {
            endIndex = indexCloseDelim;
        } else if (indexCloseDelim == -1) {
            endIndex = indexNextSign;
        } else {
            endIndex = Math.min(indexNextSign, indexCloseDelim);
        }
        if (endIndex < 0) {
            throw new IllegalArgumentException(
                "Couldn't find end of GString constant segment starting at cursor: " + cursor
            );
        }
        return source.substring(cursor, endIndex);
    }

    private @Nullable Integer getInsideParenthesesLevel(ASTNode node) {
        Object rawIpl = node.getNodeMetaData("_INSIDE_PARENTHESES_LEVEL");
        if (rawIpl instanceof AtomicInteger) {
            // On Java 11 and newer _INSIDE_PARENTHESES_LEVEL is an AtomicInteger
            return ((AtomicInteger) rawIpl).get();
        } else if (rawIpl instanceof Integer) {
            // On Java 8 _INSIDE_PARENTHESES_LEVEL is a regular Integer
            return (Integer) rawIpl;
        }

        if (node instanceof ClassExpression && hasSourceRange(node)) {
            // No Groovy version records a level on a class literal, but its range spans its parentheses
            return wrappingParenthesesLevel(node);
        } else if (isOlderThanGroovy3()) {
            if (node instanceof ConstantExpression || node instanceof GStringExpression ||
                    (node instanceof VariableExpression && hasSourceRange(node))) {
                // The range of a parenthesized literal or variable spans its parentheses, so its opening ones give the level
                org.codehaus.groovy.ast.expr.Expression expr = (org.codehaus.groovy.ast.expr.Expression) node;
                return determineParenthesisLevel(expr, expr.getLineNumber(), expr.getLastLineNumber(), expr.getColumnNumber(), expr.getLastColumnNumber());
            } else if (node instanceof ConstructorCallExpression) {
                ConstructorCallExpression expr = (ConstructorCallExpression) node;
                return determineParenthesisLevel(expr, expr.getArguments().getLineNumber(), expr.getLineNumber(), expr.getArguments().getColumnNumber(), expr.getColumnNumber()) - 1;
            } else if (node instanceof BinaryExpression) {
                BinaryExpression expr = (BinaryExpression) node;
                return determineParenthesisLevel(expr, expr.getLeftExpression().getLineNumber(), expr.getLineNumber(), expr.getLeftExpression().getColumnNumber(), expr.getColumnNumber());
            } else if (node instanceof PropertyExpression &&
                    ((PropertyExpression) node).getObjectExpression() instanceof ClassExpression &&
                    ((PropertyExpression) node).getObjectExpression().getLineNumber() < 0 &&
                    ((PropertyExpression) node).getProperty() instanceof ConstantExpression) {
                // StaticImportVisitor's substitute for a statically imported field read. Its name carries the
                // position of the original read, including the parentheses around it.
                return getInsideParenthesesLevel(((PropertyExpression) node).getProperty());
            } else if (node instanceof PropertyExpression && node.getLineNumber() > 0 &&
                    ((PropertyExpression) node).getObjectExpression().getLineNumber() > 0) {
                // As on Groovy 3+, the range of a parenthesized property read starts at its outermost parenthesis
                PropertyExpression expr = (PropertyExpression) node;
                return determineParenthesisLevel(expr, expr.getObjectExpression().getLineNumber(), expr.getLineNumber(), expr.getObjectExpression().getColumnNumber(), expr.getColumnNumber());
            } else if (hasSourceRange(node)) {
                return wrappingParenthesesLevel(node);
            }
        } else {
            if (node instanceof MethodCallExpression) {
                // Only for groovy 3+, because lower versions do always return `-1` for objectExpression.lineNumber / objectExpression.columnNumber
                MethodCallExpression expr = (MethodCallExpression) node;
                // The trait AST transformation rewrites implicit-this calls inside trait method bodies to use a synthetic
                // $self variable expression that has no source position; without a valid object position there's nothing
                // to scan, so skip the parenthesis-level computation. Similarly, AST transformations like @Slf4j can
                // produce synthetic MethodCallExpressions (e.g. log.isInfoEnabled()) whose own line number is -1 even
                // though the object expression has a valid position; guard against that to avoid a negative array index.
                if (expr.getObjectExpression().getLineNumber() < 0 || expr.getLineNumber() < 0) {
                    return null;
                }
                return determineParenthesisLevel(expr, expr.getObjectExpression().getLineNumber(), expr.getLineNumber(), expr.getObjectExpression().getColumnNumber(), expr.getColumnNumber());
            } else if (node instanceof PropertyExpression && source.charAt(indexOfNextNonWhitespace(cursor, source)) == '(') {
                // Groovy doesn't set _INSIDE_PARENTHESES_LEVEL on parenthesized PropertyExpressions like `(a.b)` but does
                // extend the column range to cover the wrapping parens. Only apply when the cursor is positioned at `(` to
                // avoid double-counting in cases where a caller already consumed the wrapping parens (e.g. map entry keys).
                PropertyExpression expr = (PropertyExpression) node;
                return determineParenthesisLevel(expr, expr.getObjectExpression().getLineNumber(), expr.getLineNumber(), expr.getObjectExpression().getColumnNumber(), expr.getColumnNumber());
            }
        }

        return null;
    }

    /**
     * For a node whose range starts at its outermost {@code (}, the wrapping parentheses are the leading ones
     * whose {@code )} is the last token in the range. On Groovy 2 the range ends where the next token starts,
     * so it can take in a trailing comment. A leading {@code (} can belong to the expression itself, as in
     * {@code (int) y} or {@code (y).toString()}.
     */
    private int wrappingParenthesesLevel(ASTNode node) {
        int start = sourceOffset(node);
        int end = Math.min(sourceOffset(node.getLastLineNumber(), node.getLastColumnNumber()), source.length());
        if (start > 0 && source.startsWith("${", start - 1)) {
            // Groovy 2.5 spans a GString interpolation's braces with the range of its expression
            start = indexOfNextNonWhitespace(start + 1, source);
            end = source.lastIndexOf('}', end - 1);
        }
        int level = 0;
        for (int open = start; open < end && source.charAt(open) == '('; open = indexOfNextNonWhitespace(open + 1, source)) {
            int close = matchingClose(node, open, end, '(', ')');
            if (close < 0 || indexOfNextNonWhitespace(close + 1, source) < end) {
                break;
            }
            level++;
            end = close;
        }
        return level;
    }

    /**
     * @return the index of the {@code close} that balances the {@code open} character at {@code from},
     * or -1 if it isn't before {@code end}
     */
    private int matchingClose(ASTNode node, int from, int end, char open, char close) {
        int depth = 0;
        for (int i = from; i < end; i++) {
            int stringOrCommentEnd = endOfStringOrComment(node, i);
            if (stringOrCommentEnd >= 0) {
                i = stringOrCommentEnd;
            } else if (source.charAt(i) == open) {
                depth++;
            } else if (source.charAt(i) == close && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * @return the index of the last character of the string literal or comment that starts at {@code start},
     * or -1 if none starts there
     */
    private int endOfStringOrComment(ASTNode node, int start) {
        Delimiter delimiter = getDelimiter(node, start);
        // Only strings and comments can hold unbalanced parentheses. A closure is scanned through,
        // as its span would end at a nested GString's `}`.
        if (delimiter == null || delimiter == CLOSURE || delimiter == ARRAY) {
            return -1;
        }
        boolean comment = delimiter == SINGLE_LINE_COMMENT || delimiter == MULTILINE_COMMENT;
        boolean interpolates = !comment && !delimiter.close.contains("'");
        for (int i = start + delimiter.open.length(); i < source.length(); i++) {
            if (interpolates && source.startsWith("${", i) && !isEscaped(i, delimiter)) {
                // A quote inside the interpolation, as in "${a(")")}", doesn't end the string
                int interpolationEnd = matchingClose(node, i + 1, source.length(), '{', '}');
                i = interpolationEnd < 0 ? source.length() : interpolationEnd;
            } else if (source.startsWith(delimiter.close, i) &&
                // An escaped quote doesn't end a string
                (comment || delimiter.isDollarSlashyStringDelimiter() || !isEscaped(i))) {
                return closingDelimiterIndex(i, delimiter.close) + delimiter.close.length() - 1;
            }
        }
        return source.length();
    }

    /**
     * @param node             the node to determine the parenthesis level of
     * @param childLineNumber  the beginning line number of the first sub node
     * @param parentLineNumber the beginning line number of the parent node
     * @param childColumn      the column on the {@code childLineNumber} line where the sub node starts
     * @param parentColumn     the column on the {@code parentLineNumber} line where the parent node starts
     * @return the level of parenthesis parsed from the source
     */
    private int determineParenthesisLevel(ASTNode node, int childLineNumber, int parentLineNumber, int childColumn, int parentColumn) {
        // Map the coordinates
        int startingLineNumber;
        int startingColumn;
        int endingLineNumber;
        int endingColumn;
        if (childLineNumber == parentLineNumber) {
            startingLineNumber = childLineNumber;
            endingLineNumber = childLineNumber;
            startingColumn = Math.min(childColumn, parentColumn);
            endingColumn = Math.max(childColumn, parentColumn);
        } else if (childLineNumber > parentLineNumber) {
            startingLineNumber = parentLineNumber;
            endingLineNumber = childLineNumber;
            startingColumn = parentColumn;
            endingColumn = childColumn;
        } else {
            startingLineNumber = childLineNumber;
            endingLineNumber = parentLineNumber;
            startingColumn = childColumn;
            endingColumn = parentColumn;
        }

        // line numbers and columns are 1-based
        int start = sourceOffset(startingLineNumber, startingColumn);
        int end = sourceOffset(endingLineNumber, endingColumn);

        // Determine level of parentheses by going through the source, don't count parentheses in comments, string literals and regexes
        int count = 0;
        for (int i = start; i < end; i++) {
            int stringOrCommentEnd = endOfStringOrComment(node, i);
            if (stringOrCommentEnd >= 0) {
                i = stringOrCommentEnd;
            } else if (source.charAt(i) == '(') {
                count++;
            } else if (source.charAt(i) == ')' && !(node instanceof ConstantExpression || node instanceof GStringExpression ||
                                                     node instanceof VariableExpression)) {
                count--;
            }
        }
        return Math.max(count, 0);
    }

    /**
     * Grabs a {@link Delimiter} from source if cursor is right in front of a delimiter.
     * Whitespace characters are NOT excluded, the cursor will not be moved.
     */
    private @Nullable Delimiter getDelimiter(@Nullable ASTNode node, int cursor) {
        boolean isPatternOperator = source.startsWith("~", cursor);
        int c = cursor;
        if (isPatternOperator) {
            c = cursor + 1;
        }

        if (source.startsWith("$/", c)) {
            return isPatternOperator ? PATTERN_DOLLAR_SLASHY_STRING : DOLLAR_SLASHY_STRING;
        } else if (source.startsWith("\"\"\"", c)) {
            return isPatternOperator ? PATTERN_TRIPLE_DOUBLE_QUOTE_STRING : TRIPLE_DOUBLE_QUOTE_STRING;
        } else if (source.startsWith("'''", c)) {
            return isPatternOperator ? PATTERN_TRIPLE_SINGLE_QUOTE_STRING : TRIPLE_SINGLE_QUOTE_STRING;
        } else if (source.startsWith("//", c)) {
            return SINGLE_LINE_COMMENT;
        } else if (source.startsWith("/*", c)) {
            return MULTILINE_COMMENT;
        } else if (source.startsWith("/", c) && validateIsDelimiter(node, c)) {
            return isPatternOperator ? PATTERN_SLASHY_STRING : SLASHY_STRING;
        } else if (source.startsWith("\"", c)) {
            return isPatternOperator ? PATTERN_DOUBLE_QUOTE_STRING : DOUBLE_QUOTE_STRING;
        } else if (source.startsWith("'", c)) {
            return isPatternOperator ? PATTERN_SINGLE_QUOTE_STRING : SINGLE_QUOTE_STRING;
        } else if (source.startsWith("[", c)) {
            return ARRAY;
        } else if (source.startsWith("{", c)) {
            return CLOSURE;
        }

        return null;
    }

    private boolean validateIsDelimiter(@Nullable ASTNode node, int c) {
        if (node == null) {
            return true;
        }
        // The visitor adds Groovy columns to the offsets of their lines, so the index has to count columns too
        int line = lineOf(c);
        int index = sourceLineNumberOffsets[line - 1] + columnOf(line, c) - 1;
        FindBinaryOperationVisitor visitor = new FindBinaryOperationVisitor(source.substring(c, c + 1), index, sourceLineNumberOffsets);
        node.visit(visitor);
        return !visitor.isFound();
    }

    private TypeTree visitTypeTree(ClassNode classNode) {
        return visitTypeTree(classNode, false);
    }

    private TypeTree visitTypeTree(ClassNode classNode, boolean inferredType) {
        JavaType.Primitive primitiveType = JavaType.Primitive.fromKeyword(classNode.getUnresolvedName());
        if (primitiveType != null) {
            return new J.Primitive(randomId(), sourceBefore(classNode.getUnresolvedName()), Markers.EMPTY, primitiveType);
        }
        return typeTree(classNode, inferredType);
    }

    private List<J.Modifier> getModifiers() {
        List<J.Modifier> modifiers = new ArrayList<>();
        String keyword;
        while ((keyword = nextModifierKeyword()) != null) {
            modifiers.add(new J.Modifier(randomId(), whitespace(), Markers.EMPTY, keyword, modifierNameToType.get(keyword), emptyList()));
            skip(keyword);
        }
        return modifiers;
    }

    /**
     * Peeks at the next token without consuming it and returns it only if it is a modifier keyword whose end falls
     * on an identifier boundary. Requiring the character after the keyword to not be an identifier part keeps a
     * variable name from being mistaken for an incidentally similar keyword (e.g. {@code defaultValue} is not the
     * {@code def} keyword), while still recognizing a keyword that is immediately followed by punctuation such as
     * {@code def(key, value)} destructuring.
     */
    private @Nullable String nextModifierKeyword() {
        int start = indexOfNextNonWhitespace(cursor, source);
        for (String keyword : modifierNameToType.keySet()) {
            if (source.startsWith(keyword, start)) {
                int after = start + keyword.length();
                if (after >= source.length() || !isJavaIdentifierPart(source.charAt(after))) {
                    return keyword;
                }
            }
        }
        return null;
    }

    private <G2 extends J> JRightPadded<G2> maybeSemicolon(G2 g) {
        int saveCursor = cursor;
        Space beforeSemi = whitespace();
        Semicolon semicolon = null;
        if (cursor < source.length() && source.charAt(cursor) == ';') {
            semicolon = new Semicolon(randomId());
            cursor++;
        } else {
            beforeSemi = EMPTY;
            cursor = saveCursor;
        }

        JRightPadded<G2> paddedG = JRightPadded.build(g).withAfter(beforeSemi);
        if (semicolon != null) {
            paddedG = paddedG.withMarkers(paddedG.getMarkers().add(semicolon));
        }

        return paddedG;
    }

    /**
     * Groovy drops empty statements from its AST, so a stray {@code ;} that no statement claims as its terminator
     * is mapped to a {@link J.Empty} here.
     */
    private void addEmptyStatements(List<JRightPadded<Statement>> statements) {
        while (sourceStartsWith(";")) {
            Space prefix = whitespace();
            skip(";");
            JRightPadded<Statement> empty = JRightPadded.build(new J.Empty(randomId(), prefix, Markers.EMPTY));
            statements.add(empty.withMarkers(empty.getMarkers().add(new Semicolon(randomId()))));
        }
    }

    private String name() {
        int i = cursor;
        for (; i < source.length(); i++) {
            char c = source.charAt(i);
            boolean isVarargs = source.length() > (i + 2) && c == '.' && source.charAt(i + 1) == '.' && source.charAt(i + 2) == '.';
            if (!(isJavaIdentifierPart(c) || c == '.' || c == '*') || isVarargs) {
                break;
            }
        }
        String result = source.substring(cursor, i);
        cursor += i - cursor;
        return result;
    }

    /**
     * Build the {@link J.FieldAccess} qualid of a {@link J.Import} by walking the
     * source dotted name segment-by-segment, assigning each class-level segment
     * its resolved {@link JavaType} directly from the {@link ImportNode}'s
     * {@link ClassNode} chain.
     * <p>
     * Layout of the dotted name:
     * <pre>
     *   pkg.pkg...pkg . OuterClass.NestedClass...LeafClass [ . staticMember ] [ . * ]
     *   ^^^^^^^^^^^^^   ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^   ^^^^^^^^^^^^^^   ^
     *   types=null      types from classChain                type=null        skipped
     * </pre>
     * The trailing {@code *} of a star import is read by the caller (or stops the
     * walk here), so this method only produces typed FieldAccess nodes for
     * identifier segments.
     */
    private J.FieldAccess buildImportQualid(ImportNode importNode, Space prefix) {
        // Build the [outermost, ..., leaf] chain of resolved class types so each class segment
        // carries its own type. ClassNode.getOuterClass() is unreliable for resolved import types
        // (it returns null even for nested classes like java.util.Map.Entry), so instead we walk
        // the owning-class links of the attributed leaf type, which proper type attribution
        // populates from the JVM enclosing-class chain. Empty for star/package imports and for
        // types that can't be resolved (asFullyQualified returns null for JavaType.Unknown).
        List<JavaType.FullyQualified> classChain = new ArrayList<>();
        if (importNode.getType() != null) {
            JavaType leaf = typeMapping.type(importNode.getType());
            if (leaf instanceof JavaType.Parameterized) {
                leaf = ((JavaType.Parameterized) leaf).getType();
            }
            for (JavaType.FullyQualified c = TypeUtils.asFullyQualified(leaf); c != null; c = c.getOwningClass()) {
                classChain.add(0, c);
            }
        }
        int packageSegmentCount = 0;
        if (!classChain.isEmpty()) {
            String pkg = classChain.get(0).getPackageName();
            if (!pkg.isEmpty()) {
                packageSegmentCount = 1;
                for (int i = 0; i < pkg.length(); i++) {
                    if (pkg.charAt(i) == '.') packageSegmentCount++;
                }
            }
        }

        // Whitespace model (mirrors TypeTree.build):
        //   identifier prefix    = whitespace AFTER the dot, BEFORE the identifier
        //   JLeftPadded.before   = whitespace BEFORE the dot (= previous segment's trailing whitespace)
        //   FieldAccess.prefix   = whitespace before the whole expression (set on outermost at the end)
        Expression expr = null;
        Space beforeIdent = EMPTY;
        Space beforeDot = EMPTY;
        int segmentIndex = 0;
        while (cursor < source.length()) {
            char c = source.charAt(cursor);
            String segment;
            if (c == '*') {
                segment = "*";
                cursor++;
            } else if (Character.isJavaIdentifierStart(c)) {
                int identStart = cursor;
                while (cursor < source.length() && isJavaIdentifierPart(source.charAt(cursor))) {
                    cursor++;
                }
                segment = source.substring(identStart, cursor);
            } else {
                break;
            }

            JavaType segmentType = null;
            if (!"*".equals(segment)) {
                int classIdx = segmentIndex - packageSegmentCount;
                if (classIdx >= 0 && classIdx < classChain.size()) {
                    segmentType = classChain.get(classIdx);
                }
            }

            if (segmentIndex == 0) {
                expr = new J.Identifier(randomId(), beforeIdent, Markers.EMPTY, emptyList(),
                        segment, segmentType, null);
            } else {
                expr = new J.FieldAccess(randomId(), EMPTY, Markers.EMPTY, expr,
                        new JLeftPadded<>(beforeDot, new J.Identifier(randomId(), beforeIdent,
                                Markers.EMPTY, emptyList(), segment, segmentType, null), Markers.EMPTY),
                        segmentType);
            }
            segmentIndex++;

            if ("*".equals(segment)) {
                break;
            }

            int savedCursor = cursor;
            Space trailingWs = whitespace();
            if (cursor < source.length() && source.charAt(cursor) == '.') {
                cursor++;
                beforeDot = trailingWs;
                beforeIdent = whitespace();
            } else {
                cursor = savedCursor;
                break;
            }
        }

        // Outermost prefix carries the whitespace after `import`/`static`. Setting
        // it on the outer FieldAccess (rather than the innermost Identifier)
        // matches what TypeTree.build did and keeps the prefix attached to the
        // qualid replacement target for recipes like ChangePackage.
        //noinspection ConstantConditions
        return ((J.FieldAccess) expr).withPrefix(prefix);
    }

    /*
       Visit the value filled into a parameterized type, such as in a variable declaration.
       Not to be confused with the declaration of a type parameter on a class or method.

       Can contain a J.Identifier, as is the case in a typical variable declaration:
           List<String>
           Map<T, Y>
       Can contain a J.Blank, as in a diamond operator:
           List<String> s = new ArrayList< >()
       Can contain a J.FieldAccess, as in a variable declaration with fully qualified type parameterization:
           List<java.lang.String>
     */
    private JContainer<Expression> visitTypeParameterizations(GenericsType @Nullable [] genericsTypes) {
        Space prefix = sourceBefore("<");
        List<JRightPadded<Expression>> parameters;

        //noinspection ConstantConditions
        if (genericsTypes == null) {
            // Groovy compiler does not always bother to record type parameter info in places it does not care about
            Space paramPrefix = whitespace();
            if (source.charAt(cursor) == '>') {
                parameters = singletonList(JRightPadded.build(new J.Empty(randomId(), paramPrefix, Markers.EMPTY)));
            } else {
                parameters = new ArrayList<>();
                while (true) {
                    Expression param = typeTree(null).withPrefix(paramPrefix);
                    Space suffix = whitespace();
                    parameters.add(JRightPadded.build(param).withAfter(suffix));
                    if (source.charAt(cursor) == '>') {
                        skip(">");
                        break;
                    }
                    cursor++;
                    paramPrefix = whitespace();
                }
            }
        } else {
            parameters = new ArrayList<>(genericsTypes.length);
            for (int i = 0; i < genericsTypes.length; i++) {
                parameters.add(JRightPadded.build(visitTypeParameterization(genericsTypes[i]))
                        .withAfter(i < genericsTypes.length - 1 ? sourceBefore(",") : sourceBefore(">")));
            }
        }

        return JContainer.build(prefix, parameters, Markers.EMPTY);
    }

    private Expression visitTypeParameterization(GenericsType genericsType) {
        int saveCursor = cursor;
        Space prefix = whitespace();
        if (source.charAt(cursor) == '?') {
            skip("?");
            JLeftPadded<J.Wildcard.Bound> bound = null;
            NameTree boundedType = null;
            if (genericsType.getUpperBounds() != null && sourceStartsWith("extends")) {
                bound = padLeft(sourceBefore("extends"), J.Wildcard.Bound.Extends);
                boundedType = visitTypeTree(genericsType.getUpperBounds()[0]);
            } else if (genericsType.getLowerBound() != null) {
                bound = padLeft(sourceBefore("super"), J.Wildcard.Bound.Super);
                boundedType = visitTypeTree(genericsType.getLowerBound());
            }
            return new J.Wildcard(randomId(), prefix, Markers.EMPTY, bound, boundedType);
        } else if (source.charAt(cursor) == '>') {
            skip(">");
            return new J.Empty(randomId(), prefix, Markers.EMPTY);
        }
        cursor = saveCursor;
        return typeTree(genericsType.getType())
                .withType(typeMapping.type(genericsType));
    }

    /*
      Visit the declaration of a type parameter as part of a class declaration or method declaration
     */
    private JContainer<J.TypeParameter> visitTypeParameters(GenericsType[] genericsTypes) {
        Space prefix = sourceBefore("<");
        List<JRightPadded<J.TypeParameter>> typeParameters = new ArrayList<>(genericsTypes.length);
        for (int i = 0; i < genericsTypes.length; i++) {
            typeParameters.add(JRightPadded.build(visitTypeParameter(genericsTypes[i]))
                    .withAfter(i < genericsTypes.length - 1 ? sourceBefore(",") : sourceBefore(">")));
        }
        return JContainer.build(prefix, typeParameters, Markers.EMPTY);
    }

    private J.TypeParameter visitTypeParameter(GenericsType genericType) {
        Space prefix = whitespace();
        Expression name = typeTree(null).withType(typeMapping.type(genericType));
        JContainer<TypeTree> bounds = null;
        if (genericType.getUpperBounds() != null) {
            Space boundsPrefix = sourceBefore("extends");
            ClassNode[] upperBounds = genericType.getUpperBounds();
            List<JRightPadded<TypeTree>> convertedBounds = new ArrayList<>(upperBounds.length);
            for (int i = 0; i < upperBounds.length; i++) {
                convertedBounds.add(JRightPadded.build(visitTypeTree(upperBounds[i]))
                        .withAfter(i < upperBounds.length - 1 ? sourceBefore("&") : EMPTY));
            }
            bounds = JContainer.build(boundsPrefix, convertedBounds, Markers.EMPTY);
        } else if (genericType.getLowerBound() != null) {
            Space boundsPrefix = sourceBefore("super");
            ClassNode lowerBound = genericType.getLowerBound();
            List<JRightPadded<TypeTree>> convertedBounds = new ArrayList<>(1);
            convertedBounds.add(JRightPadded.build(visitTypeTree(lowerBound))
                    .withAfter(EMPTY));
            bounds = JContainer.build(boundsPrefix, convertedBounds, Markers.EMPTY);
        }
        return new J.TypeParameter(randomId(), prefix, Markers.EMPTY, emptyList(), emptyList(), name, bounds);
    }

    /**
     * Sometimes the groovy compiler inserts phantom elements into argument lists and class bodies,
     * presumably to pass type information around. Other times the groovy compiler adds extra transform annotations.
     * These elements do not appear in source code and should not be represented in our LST.
     *
     * @param node possible phantom node
     * @return true if the node reports that it does have a position within the source code
     */
    private boolean appearsInSource(ASTNode node) {
        if (node instanceof AnnotationNode) {
            String name = ((AnnotationNode) node).getClassNode().getUnresolvedName();
            String[] parts = name.split("\\.");
            return sourceStartsWithName("@" + name) || sourceStartsWithName("@" + parts[parts.length - 1]);
        }
        if (node instanceof ConstructorNode && ((ConstructorNode) node).getDeclaringClass().isEnum()) {
            return ((ConstructorNode) node).getAnnotations(new ClassNode(Generated.class)).isEmpty();
        }

        // An unresolved name in a trait becomes a positionless $self.name; only the name keeps its position
        if (node instanceof PropertyExpression && node.getLineNumber() < 0 &&
            isSyntheticTraitSelf(((PropertyExpression) node).getObjectExpression())) {
            return appearsInSource(((PropertyExpression) node).getProperty());
        }
        return node.getColumnNumber() >= 0 && node.getLineNumber() >= 0 && node.getLastColumnNumber() >= 0 && node.getLastLineNumber() >= 0;
    }

    private static boolean isSyntheticTraitSelf(org.codehaus.groovy.ast.expr.Expression expression) {
        return expression instanceof VariableExpression &&
               ("$self".equals(((VariableExpression) expression).getName()) ||
                "$static$self".equals(((VariableExpression) expression).getName()));
    }

    private boolean sourceStartsWithName(String name) {
        int start = indexOfNextNonWhitespace(cursor, source);
        int end = start + name.length();
        return source.startsWith(name, start) && (end >= source.length() || !isJavaIdentifierPart(source.charAt(end)));
    }

    /**
     * The longest name at the cursor that reads static field {@code fieldName} of {@code owner}, either its own name
     * or an alias it is statically imported under. Scanning an identifier would overrun the name in a GString such
     * as {@code "$PI$x"}, where it runs straight into the next interpolation.
     */
    private @Nullable String staticFieldNameAt(ClassNode owner, String fieldName) {
        String name = source.startsWith(fieldName, cursor) ? fieldName : null;
        for (Map.Entry<String, ImportNode> staticImport : staticImports.entrySet()) {
            String alias = staticImport.getKey();
            ImportNode anImport = staticImport.getValue();
            if (fieldName.equals(anImport.getFieldName()) && owner.getName().equals(anImport.getType().getName()) &&
                    source.startsWith(alias, cursor) && (name == null || alias.length() > name.length())) {
                name = alias;
            }
        }
        return name;
    }

    /**
     * Duplicate imports do work out of the box for import, star-import and static-import.
     * For static-star-import, this does work though.
     * The groovy compiler does only memoize the last duplicate import instead of all, so retrieve all static star imports by hand.
     */
    private List<ImportNode> getStaticStarImports(ModuleNode ast) {
        List<ImportNode> completeStaticStarImports = new ArrayList<>();
        Map<String, ImportNode> staticStarImports = ast.getStaticStarImports();
        if (!staticStarImports.isEmpty()) {
            // Take source code until last static star import for performance reasons
            int lastLineNumber = -1;
            for (ImportNode anImport : ast.getStaticStarImports().values()) {
                lastLineNumber = Math.max(lastLineNumber, anImport.getLastLineNumber());
            }
            String importSource = sourceLineNumberOffsets.length <= lastLineNumber ? source : source.substring(0, sourceLineNumberOffsets[lastLineNumber]);

            importSource = eraseComments(importSource);
            // Create a node for each `import static`, don't parse comments
            int offset = 0;
            int lineNo = 1;
            while (offset < importSource.length()) {
                int importIndex = importSource.indexOf("import", offset);
                if (importIndex == -1) break;
                lineNo += StringUtils.countOccurrences(importSource.substring(offset, importIndex), "\n");

                int maybeStaticIndex = indexOfNextNonWhitespace(importIndex + 6, importSource);
                if (!importSource.startsWith("static", maybeStaticIndex)) {
                    offset = importIndex + 6;
                    continue;
                }

                int packageBegin = indexOfNextNonWhitespace(maybeStaticIndex + 6, importSource);
                int packageEnd = packageBegin;
                while (packageEnd < importSource.length() && (isJavaIdentifierPart(importSource.charAt(packageEnd)) || importSource.charAt(packageEnd) == '.')) {
                    packageEnd++;
                }

                if (packageEnd < importSource.length() && importSource.charAt(packageEnd) == '*') {
                    ImportNode node = new ImportNode(staticStarImports.get(importSource.substring(packageBegin, packageEnd - 1)).getType());
                    node.setLineNumber(lineNo);
                    node.setColumnNumber(importIndex + 1);
                    completeStaticStarImports.add(node);
                }

                lineNo += StringUtils.countOccurrences(importSource.substring(importIndex, packageEnd), "\n");
                offset = packageEnd;
            }
        }
        return completeStaticStarImports;
    }

    // VisibleForTesting
    static String eraseComments(String importSource) {
        Matcher matcher = MULTILINE_COMMENT_REGEX.matcher(importSource);
        StringBuffer sb = new StringBuffer(); // appendReplacement requires Java 9+ for StringBuilder
        while (matcher.find()) {
            String match = matcher.group();
            String replacement = match.replaceAll("[^\\n]", " ");
            matcher.appendReplacement(sb, replacement);
        }
        matcher.appendTail(sb);
        String multiLineRemoved = sb.toString();
        return Arrays.stream(multiLineRemoved.split("\n", -1)).map(x -> x.split(SINGLE_LINE_COMMENT.open, -1)[0])
                .collect(joining("\n"));
    }

    /**
     * Static type checking for groovy is an add-on that places the type information it discovers into expression metadata.
     *
     * @param expression which may have more accurate type information in its metadata
     * @return most accurate available type of the supplied node
     */
    private static ClassNode staticType(org.codehaus.groovy.ast.expr.Expression expression) {
        ClassNode inferred = (ClassNode) expression.getNodeMetaData().get(StaticTypesMarker.INFERRED_TYPE);
        if (inferred == null) {
            return expression.getType();
        } else {
            return inferred;
        }
    }

    private static ClassNode staticType(Variable variable) {
        if (variable instanceof Parameter) {
            return staticType((Parameter) variable);
        } else if (variable instanceof org.codehaus.groovy.ast.expr.Expression) {
            return staticType((org.codehaus.groovy.ast.expr.Expression) variable);
        }
        return variable.getType();
    }

    private static ClassNode staticType(Parameter parameter) {
        ClassNode inferred = (ClassNode) parameter.getNodeMetaData().get(StaticTypesMarker.INFERRED_TYPE);
        if (inferred == null) {
            return parameter.getType();
        } else {
            return inferred;
        }
    }

    private boolean isInferred(ConstructorCallExpression ctor) {
        if (ctor.getNodeMetaData().containsKey(StaticTypesMarker.INFERRED_TYPE)) {
            return true;
        }

        ClassNode innerClass = ctor.getType();
        if (!(innerClass instanceof InnerClassNode)) {
            return innerClass.getGenericsTypes() != null && innerClass.getGenericsTypes().length == 0;
        }

        ClassNode superClass = innerClass.getUnresolvedSuperClass();
        GenericsType[] generics = superClass != null ? superClass.getGenericsTypes() : null;
        return generics != null && generics.length == 0;
    }

    private static final Map<String, J.Modifier.Type> modifierNameToType;

    static {
        modifierNameToType = new LinkedHashMap<>();
        modifierNameToType.put("def", J.Modifier.Type.LanguageExtension);
        modifierNameToType.put("var", J.Modifier.Type.LanguageExtension);
        modifierNameToType.put("public", J.Modifier.Type.Public);
        modifierNameToType.put("protected", J.Modifier.Type.Protected);
        modifierNameToType.put("private", J.Modifier.Type.Private);
        modifierNameToType.put("abstract", J.Modifier.Type.Abstract);
        modifierNameToType.put("static", J.Modifier.Type.Static);
        modifierNameToType.put("final", J.Modifier.Type.Final);
        modifierNameToType.put("volatile", J.Modifier.Type.Volatile);
        modifierNameToType.put("synchronized", J.Modifier.Type.Synchronized);
        modifierNameToType.put("transient", J.Modifier.Type.Transient);
        modifierNameToType.put("native", J.Modifier.Type.Native);
        modifierNameToType.put("sealed", J.Modifier.Type.Sealed);
        modifierNameToType.put("non-sealed", J.Modifier.Type.NonSealed);
        modifierNameToType.put("default", J.Modifier.Type.Default);
        modifierNameToType.put("strictfp", J.Modifier.Type.Strictfp);
    }
}
