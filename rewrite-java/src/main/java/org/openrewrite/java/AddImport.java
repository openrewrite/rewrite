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
package org.openrewrite.java;

import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.internal.PackageNameUtils;
import org.openrewrite.java.internal.StaticImportBindings;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.search.FindMethods;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.java.service.SourceFileStatementService;
import org.openrewrite.java.style.ImportLayoutStyle;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.Style;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Collections.emptyList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.ShortenFullyQualifiedTypeReferences.isTypeReferenceSafeToShorten;
import static org.openrewrite.java.format.AutodetectGeneralFormatStyle.autodetectGeneralFormatStyle;
import static org.openrewrite.java.tree.TypeUtils.isOfClassType;

/**
 * A Java refactoring visitor that can be used to add an import (or static import) to a given compilation unit.
 * This visitor can also be configured to only add the import if the imported class/method are referenced within the
 * compilation unit.
 * <p>
 * The {@link AddImport#typeName} must be supplied and together with the optional {@link AddImport#packageName}
 * represents the fully qualified class name.
 * <p>
 * The {@link AddImport#member} is an optional method within the imported type. The staticMethod can be set to "*"
 * to represent a static wildcard import.
 * <p>
 * The {@link AddImport#onlyIfReferenced} is a flag (defaulted to true) to indicate if the import should only be added
 * if there is a reference to the imported class/method.
 */
@EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
public class AddImport<P> extends JavaIsoVisitor<P> {

    @Nullable
    private final String packageName;

    private final String typeName;

    @EqualsAndHashCode.Include
    private final String fullyQualifiedName;

    @EqualsAndHashCode.Include
    @Nullable
    private final String member;

    @EqualsAndHashCode.Include
    private final boolean onlyIfReferenced;

    @EqualsAndHashCode.Include
    @Nullable
    private final String alias;

    @EqualsAndHashCode.Include
    private final boolean explicitOnly;

    public AddImport(String type, @Nullable String member, boolean onlyIfReferenced) {
        this(type, member, onlyIfReferenced, false);
    }

    // Cleanup recipes can request an explicit import without rewriting other references or folding existing imports.
    AddImport(String type, @Nullable String member, boolean onlyIfReferenced, boolean explicitOnly) {
        int lastDotIdx = type.lastIndexOf('.');
        this.packageName = lastDotIdx != -1 ? type.substring(0, lastDotIdx) : null;
        this.typeName = lastDotIdx != -1 ? type.substring(lastDotIdx + 1) : type;
        this.fullyQualifiedName = type;
        this.member = member;
        this.onlyIfReferenced = onlyIfReferenced;
        alias = null;
        this.explicitOnly = explicitOnly;
    }

    public AddImport(@Nullable String packageName, String typeName, @Nullable String member, @Nullable String alias, boolean onlyIfReferenced) {
        this.packageName = packageName;
        this.typeName = typeName.replace('.', '$');
        this.fullyQualifiedName = packageName == null ? typeName : packageName + "." + typeName;
        this.member = member;
        this.onlyIfReferenced = onlyIfReferenced;
        this.alias = alias;
        this.explicitOnly = false;
    }

    @Override
    public @Nullable J preVisit(J tree, P p) {
        stopAfterPreVisit();
        J j = tree;
        if (tree instanceof JavaSourceFile) {
            JavaSourceFile cu = (JavaSourceFile) tree;
            // Languages that don't model imports as J.Import (e.g. JavaScript, Python) leave these null
            //noinspection ConstantValue
            if (cu.getPadding().getImports() == null) {
                return cu;
            }
            if (packageName == null || JavaType.Primitive.fromKeyword(fullyQualifiedName) != null) {
                return cu;
            }

            boolean javaLang = "java.lang".equals(packageName) && StringUtils.isBlank(member);
            if (javaLang && explicitOnly) {
                return cu;
            }
            // Nor if the classes are within the same package
            if (!"Record".equals(typeName) && cu.getPackageDeclaration() != null &&
                    packageName.equals(PackageNameUtils.getPackageName(cu.getPackageDeclaration()))) {
                // For static imports, only skip if the target type is declared in this compilation unit
                if (member == null) {
                    return explicitOnly ? cu : qualifyWhereHidden(cu, p);
                }
                for (J.ClassDeclaration clazz : cu.getClasses()) {
                    if (TypeUtils.isOfClassType(clazz.getType(), fullyQualifiedName)) {
                        return cu;
                    }
                }
            }
            Optional<JavaType> typeReference = findTypeReference(cu);
            if (onlyIfReferenced && !typeReference.isPresent()) {
                return cu;
            }

            ImportStatus importStatus = checkImportsForType(cu.getImports());
            if (javaLang && importStatus == ImportStatus.NOT_IMPORTED) {
                importStatus = ImportStatus.IMPLICITLY_IMPORTED;
            }

            if (importStatus == ImportStatus.EXPLICITLY_IMPORTED) {
                return cu;
            }

            if (!explicitOnly && (javaLang || !"Record".equals(typeName)) && importStatus == ImportStatus.IMPLICITLY_IMPORTED) {
                if (member != null || !(typeReference.orElse(null) instanceof JavaType.FullyQualified)) {
                    return cu;
                }
                // a type parameter or class of the same name in scope hides an implicitly imported type too
                cu = (JavaSourceFile) new QualifyHiddenReferences((JavaType.FullyQualified) typeReference.get()).visitNonNull(cu, p);
                if (!implicitImportIsHidden(cu, p)) {
                    return cu;
                }
            }

            if (importStatus == ImportStatus.IMPORT_AMBIGUITY && typeReference.isPresent()) {
                if (typeReference.get() instanceof JavaType.FullyQualified) {
                    return new FullyQualifyTypeReference<P>((JavaType.FullyQualified) typeReference.get()).visit(cu, p);
                }
                if (typeReference.get() instanceof JavaType.Method || typeReference.get() instanceof JavaType.Variable) {
                    return new FullyQualifyMemberReference<P>(typeReference.get()).visit(cu, p);
                }
            }

            if (member == null && !explicitOnly && !typeReference.isPresent() &&
                    (importStatus == ImportStatus.IMPORT_AMBIGUITY || importWouldRebindOtherReferences(cu))) {
                return cu;
            }

            if (member == null && !explicitOnly && typeReference.isPresent() && typeReference.get() instanceof JavaType.FullyQualified) {
                JavaType.FullyQualified referencedType = (JavaType.FullyQualified) typeReference.get();
                // no import reaches a reference where a type parameter or class of the same name is in scope
                cu = (JavaSourceFile) new QualifyHiddenReferences(referencedType).visitNonNull(cu, p);
                // an import would change what the file's other references of the same simple name mean
                if (importWouldRebindOtherReferences(cu)) {
                    return new FullyQualifyTypeReference<P>(referencedType).visit(cu, p);
                }
                if (!findTypeReference(cu).isPresent() && onlyIfReferenced) {
                    return cu;
                }
            }

            J.FieldAccess qualid = TypeTree.<J.FieldAccess>build(fullyQualifiedName + (member == null ? "" : "." + member))
                    .withPrefix(Space.SINGLE_SPACE);
            JavaType.FullyQualified owner = member == null ? null : declaringType(typeReference.orElse(null));
            if (owner != null && TypeUtils.isOfClassType(owner, fullyQualifiedName)) {
                // as the parser does, and it tells which names a wildcard import of this type brings in
                qualid = qualid.withTarget(qualid.getTarget().withType(owner instanceof JavaType.Parameterized ?
                        ((JavaType.Parameterized) owner).getType() : owner));
            }
            J.Import importToAdd = new J.Import(randomId(),
                    Space.EMPTY,
                    Markers.EMPTY,
                    new JLeftPadded<>(member == null ? Space.EMPTY : Space.SINGLE_SPACE,
                            member != null, Markers.EMPTY),
                    qualid,
                    // Java has no import alias to print, so this stays null there; it carries the
                    // alias for languages that share this visitor and do print one, such as Groovy.
                    alias == null ? null : new JLeftPadded<>(Space.SINGLE_SPACE,
                            new J.Identifier(randomId(), Space.SINGLE_SPACE, Markers.EMPTY,
                                    emptyList(), alias, null, null),
                            Markers.EMPTY));

            List<JRightPadded<J.Import>> imports = new ArrayList<>(cu.getPadding().getImports());

            SourceFileStatementService statementService = cu.service(SourceFileStatementService.class);
            boolean startsScript = imports.isEmpty() && cu.getPackageDeclaration() == null &&
                    !statementService.getStatements(cu).isEmpty();
            if (startsScript) {
                // as for a class below, for the first statement of a script
                List<Statement> statements = statementService.getStatements(cu);
                Space firstPrefix = statements.get(0).getPrefix();
                importToAdd = importToAdd.withPrefix(firstPrefix
                        .withComments(ListUtils.filter(firstPrefix.getComments(), comment -> !isDocumentation(comment)))
                        .withWhitespace(""));
                cu = statementService.withStatements(cu, ListUtils.mapFirst(statements, statement ->
                        statement.withPrefix(statement.getPrefix()
                                .withComments(ListUtils.filter(statement.getComments(), AddImport::isDocumentation)))));
            } else if (imports.isEmpty() && !cu.getClasses().isEmpty() && cu.getPackageDeclaration() == null) {
                // leave javadocs on the class and move other comments up to the import
                // (which could include license headers and the like)
                Space firstClassPrefix = cu.getClasses().get(0).getPrefix();
                importToAdd = importToAdd.withPrefix(firstClassPrefix
                        .withComments(ListUtils.filter(firstClassPrefix.getComments(), comment -> !(comment instanceof Javadoc)))
                        .withWhitespace(""));

                cu = cu.withClasses(ListUtils.mapFirst(cu.getClasses(), clazz ->
                        clazz.withComments(ListUtils.filter(clazz.getComments(), comment -> comment instanceof Javadoc))
                ));
            }

            ImportLayoutStyle layoutStyle = Optional.ofNullable(Style.from(ImportLayoutStyle.class, ((SourceFile) cu)))
                    .orElse(IntelliJ.importLayout());
            if (explicitOnly) {
                layoutStyle = new ImportLayoutStyle(Integer.MAX_VALUE, Integer.MAX_VALUE, layoutStyle.getLayout(), emptyList());
            }

            Optional<JavaSourceSet> sourceSet = cu.getMarkers().findFirst(JavaSourceSet.class);
            List<JavaType.FullyQualified> classpath = sourceSet.map(JavaSourceSet::getClasspath).orElse(emptyList());
            boolean classpathDirty = p instanceof ExecutionContext && JavaSourceSet.isDirty((ExecutionContext) p, cu);

            List<JRightPadded<J.Import>> newImports = layoutStyle.addImport(cu.getPadding().getImports(), importToAdd, cu.getPackageDeclaration(), classpath, classpathDirty);

            if (!explicitOnly && member != null && typeReference.isPresent()) {
                cu = (JavaSourceFile) new ShortenFullyQualifiedMemberReferences(typeReference.get()).visit(cu, p);
            } else if (!explicitOnly && member == null && typeReference.isPresent()) {
                cu = (JavaSourceFile) new ShortenFullyQualifiedTypeReferences((JavaType.FullyQualified) typeReference.get()).visit(cu, p);
            }

            // A static wildcard import can make a name ambiguous that the file has from another one. A fold leaves no
            // more imports than there were.
            if (member != null && cu instanceof J.CompilationUnit && newImports.size() <= cu.getImports().size()) {
                List<JRightPadded<J.Import>> named = new ImportLayoutStyle(Integer.MAX_VALUE, Integer.MAX_VALUE, layoutStyle.getLayout(), emptyList())
                        .addImport(cu.getPadding().getImports(), importToAdd, cu.getPackageDeclaration(), classpath, classpathDirty);
                J.CompilationUnit unfolded = ((J.CompilationUnit) cu).getPadding().withImports(named);
                newImports = StaticImportBindings.preserve(unfolded, unfolded.getPadding().withImports(newImports))
                        .getPadding().getImports();
            }

            // ImportLayoutStyle::addImport always adds `\n`. An auto-detected GeneralFormatStyle describes the whole project,
            // so a file whose line endings differ from it keeps its own unless a style was explicitly configured
            boolean crlf = usesCRLF(cu);
            newImports = checkCRLF(newImports, crlf);

            if (startsScript) {
                cu = statementService.withStatements(cu, ListUtils.mapFirst(statementService.getStatements(cu), statement ->
                        StringUtils.countOccurrences(statement.getPrefix().getWhitespace(), "\n") > 1 ? statement :
                                statement.withPrefix(statement.getPrefix().withWhitespace(crlf ? "\r\n\r\n" : "\n\n"))));
            }

            cu = cu.getPadding().withImports(newImports);

            Cursor cuCursor = new Cursor(getCursor().getParentOrThrow(), cu);
            cu = cu.withClasses(ListUtils.mapFirst(cu.getClasses(), clazz -> {
                J.ClassDeclaration cl = autoFormat(clazz, clazz.getName(), p, cuCursor);
                return clazz.withPrefix(clazz.getPrefix().withWhitespace(cl.getPrefix().getWhitespace()));
            }));

            j = cu;
        }
        return j;
    }

    private static JavaType.@Nullable FullyQualified declaringType(@Nullable JavaType member) {
        if (member instanceof JavaType.Method) {
            return ((JavaType.Method) member).getDeclaringType();
        }
        return member instanceof JavaType.Variable ? TypeUtils.asFullyQualified(((JavaType.Variable) member).getOwner()) : null;
    }

    /**
    /**
     * A type of the file's own package needs no import, but an import of another type, or a type, variable or type
     * parameter in scope, can hide its simple name.
     */
    private J qualifyWhereHidden(JavaSourceFile cu, P p) {
        JavaType reference = findTypeReference(cu).orElse(null);
        if (!(reference instanceof JavaType.FullyQualified)) {
            return cu;
        }
        JavaType.FullyQualified type = (JavaType.FullyQualified) reference;
        return checkImportsForType(cu.getImports()) == ImportStatus.IMPORT_AMBIGUITY ?
                new FullyQualifyTypeReference<P>(type).visitNonNull(cu, p) :
                new QualifyHiddenReferences(type).visitNonNull(cu, p);
    }

    private ImportStatus checkImportsForType(List<J.Import> imports) {
        String dottedName = dottedName();
        String simpleName = simpleName();
        // a single-type import of the name outranks an on-demand import, wherever it appears
        boolean onDemand = false;
        for (J.Import imp : imports) {
            String ending = imp.getQualid().getSimpleName();
            if (imp.isStatic() && member == null) {
                // a single-static-import may bring in a member type, which clashes with a type import of its name
                if (ending.equals(simpleName)) {
                    JavaType.FullyQualified owner = TypeUtils.asFullyQualified(imp.getQualid().getTarget().getType());
                    if (owner == null || !hasFieldOrMethodNamed(owner, ending)) {
                        return owner != null && dottedName.equals(TypeUtils.toFullyQualifiedName(owner.getFullyQualifiedName()) + "." + ending) ?
                                ImportStatus.EXPLICITLY_IMPORTED : ImportStatus.IMPORT_AMBIGUITY;
                    }
                }
                continue;
            }
            if (!imp.isStatic() && member != null) {
                continue;
            }
            if (imp.isStatic()) {
                if (TypeUtils.fullyQualifiedNamesAreEqual(imp.getTypeName(), fullyQualifiedName)) {
                    if (ending.equals(member)) {
                        return ImportStatus.EXPLICITLY_IMPORTED;
                    } else if ("*".equals(ending)) {
                        return ImportStatus.IMPLICITLY_IMPORTED;
                    }
                }
                if (!"*".equals(ending) && ending.equals(member)) {
                    return ImportStatus.IMPORT_AMBIGUITY;
                }
            } else {
                String impTypeName = imp.getTypeName().replace('$', '.');
                if (dottedName.equals(impTypeName)) {
                    return ImportStatus.EXPLICITLY_IMPORTED;
                } else if ("*".equals(ending)) {
                    String prefix = impTypeName.substring(0, impTypeName.length() - 1);
                    if (dottedName.startsWith(prefix) && !dottedName.substring(prefix.length()).contains(".")) {
                        onDemand = true;
                    }
                }
                if (!"*".equals(ending) && ending.equals(simpleName)) {
                    return ImportStatus.IMPORT_AMBIGUITY;
                }
            }
        }
        return onDemand ? ImportStatus.IMPLICITLY_IMPORTED : ImportStatus.NOT_IMPORTED;
    }

    // A class of the same name in the file's package shadows an on-demand import, and another on-demand import or
    // java.lang makes the name ambiguous. A single-type import outranks both.
    private boolean implicitImportIsHidden(JavaSourceFile cu, P p) {
        String dottedName = dottedName();
        String simpleName = simpleName();
        String container = dottedName.substring(0, dottedName.lastIndexOf('.'));
        Set<String> otherOnDemand = new HashSet<>();
        for (J.Import imp : cu.getImports()) {
            if ("*".equals(imp.getQualid().getSimpleName())) {
                otherOnDemand.add(qualifiedName(imp.getQualid().getTarget()));
            }
        }
        otherOnDemand.remove(container);
        otherOnDemand.remove("java.lang");
        // as in ChangeType, a classpath made stale by a dependency change cannot prove the name is unclaimed
        if (!otherOnDemand.isEmpty() && !"java.lang".equals(container) && p instanceof ExecutionContext &&
                JavaSourceSet.isDirty((ExecutionContext) p, cu)) {
            return true;
        }

        Set<String> candidates = new HashSet<>(otherOnDemand);
        candidates.add("java.lang");
        candidates.add(cu.getPackageDeclaration() == null ? "" : cu.getPackageDeclaration().getPackageName());
        candidates.remove(container);

        Optional<JavaSourceSet> sourceSet = cu.getMarkers().findFirst(JavaSourceSet.class);
        if (!sourceSet.isPresent()) {
            return false;
        }
        for (JavaType.FullyQualified type : sourceSet.get().getClasspath()) {
            String fqn = type.getFullyQualifiedName();
            if (!fqn.endsWith(simpleName)) {
                continue;
            }
            int separator = fqn.length() - simpleName.length() - 1;
            if (separator < 0) {
                if (candidates.contains("")) {
                    return true;
                }
                continue;
            }
            char c = fqn.charAt(separator);
            if ((c == '.' || c == '$') && candidates.contains(fqn.substring(0, separator).replace('$', '.'))) {
                return true;
            }
        }
        return false;
    }

    private static String qualifiedName(Expression name) {
        if (name instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) name;
            return qualifiedName(fieldAccess.getTarget()) + "." + fieldAccess.getSimpleName();
        }
        return name instanceof J.Identifier ? ((J.Identifier) name).getSimpleName() : "";
    }

    private static boolean hasFieldOrMethodNamed(JavaType.@Nullable FullyQualified type, String name) {
        if (type == null) {
            return false;
        }
        for (JavaType.Variable field : type.getMembers()) {
            if (field.getName().equals(name)) {
                return true;
            }
        }
        for (JavaType.Method method : type.getMethods()) {
            if (method.getName().equals(name)) {
                return true;
            }
        }
        for (JavaType.FullyQualified anInterface : type.getInterfaces()) {
            if (hasFieldOrMethodNamed(anInterface, name)) {
                return true;
            }
        }
        return hasFieldOrMethodNamed(type.getSupertype(), name);
    }

    /**
     * The Groovy parser leaves a documentation comment as plain text.
     */
    private static boolean isDocumentation(Comment comment) {
        return comment instanceof Javadoc ||
               comment.isMultiline() && comment instanceof TextComment && ((TextComment) comment).getText().startsWith("*");
    }

    private static boolean usesCRLF(JavaSourceFile cu) {
        GeneralFormatStyle generalFormatStyle = NamedStyles.merge(GeneralFormatStyle.class, ListUtils.filter(
                cu.getMarkers().findAll(NamedStyles.class), styles -> !styles.getName().endsWith(".Autodetect")));
        if (generalFormatStyle == null) {
            generalFormatStyle = autodetectGeneralFormatStyle(cu);
        }
        return generalFormatStyle.isUseCRLFNewLines();
    }

    private static List<JRightPadded<J.Import>> checkCRLF(List<JRightPadded<J.Import>> newImports, boolean crlf) {
        if (crlf) {
            return ListUtils.map(newImports, rp -> rp.map(
                    i -> i.withPrefix(i.getPrefix().withWhitespace(i.getPrefix().getWhitespace()
                            .replaceAll("(?<!\r)\n", "\r\n")))
            ));
        }
        return newImports;
    }

    private Optional<JavaType> getTypeReference(NameTree t) {
        // Only the type's simple name, as in `RoundingMode.HALF_EVEN`, needs the type imported, not a qualified
        // name like `Outer.Nested.CONST`, a variable like `node.next`, or a `var` that infers the type.
        if (!(t instanceof J.FieldAccess)) {
            return t.getMarkers().findFirst(JavaVarKeyword.class).isPresent() ?
                    Optional.empty() : Optional.ofNullable(t.getType());
        }
        Expression target = ((J.FieldAccess) t).getTarget();
        if (target instanceof J.Identifier && ((J.Identifier) target).getFieldType() == null &&
                isOfClassType(target.getType(), fullyQualifiedName)) {
            return Optional.ofNullable(target.getType());
        }
        return Optional.empty();
    }

    /**
     * Returns true if there is at least one matching references for this associated import.
     * An import is considered a match if:
     * It is non-static and has a field reference
     * It is static, the static method is a wildcard, and there is at least on method invocation on the given import type.
     * It is static, the static method is explicitly defined, and there is at least on method invocation matching the type and method.
     *
     * @param compilationUnit The compilation passed to the visitCompilationUnit
     * @return true if the import is referenced by the class either explicitly or through a method reference.
     */
    //Note that using anyMatch when a stream is empty ends up returning true, which is not the behavior needed here!
    private Optional<JavaType> findTypeReference(JavaSourceFile compilationUnit) {
        if (member == null) {
            //Non-static imports, we just look for field accesses.
            for (NameTree t : FindTypes.find(compilationUnit.withImports(emptyList()), fullyQualifiedName)) {
                if (!(t instanceof J.FieldAccess) || !((J.FieldAccess) t).isFullyQualifiedClassReference(fullyQualifiedName)) {
                    Optional<JavaType> mayBeTypeReference = getTypeReference(t);
                    if (mayBeTypeReference.isPresent()) {
                        return mayBeTypeReference;
                    }
                }
            }
            return Optional.empty();
        }

        // For static method imports, we are either looking for a specific method or a wildcard.
        for (J invocation : FindMethods.find(compilationUnit, fullyQualifiedName + " *(..)")) {
            if (invocation instanceof J.MethodInvocation) {
                J.MethodInvocation mi = (J.MethodInvocation) invocation;
                if (mi.getSelect() == null &&
                        ("*".equals(member) || mi.getName().getSimpleName().equals(member))) {
                    return Optional.ofNullable(mi.getMethodType());
                }
            }
        }

        // Check whether there is static-style access of the field in question
        return Optional.ofNullable(new FindStaticFieldAccess().reduce(compilationUnit, new AtomicReference<>()).get());
    }

    private enum ImportStatus {
        NOT_IMPORTED,
        IMPLICITLY_IMPORTED,
        EXPLICITLY_IMPORTED,
        IMPORT_AMBIGUITY,
    }

    private class FindStaticFieldAccess extends JavaIsoVisitor<AtomicReference<JavaType>> {
        private boolean checkIsOfClassType(@Nullable JavaType type, String fullyQualifiedName) {
            if (isOfClassType(type, fullyQualifiedName)) {
                return true;
            }
            return type instanceof JavaType.Class && isOfClassType(((JavaType.Class) type).getOwningClass(), fullyQualifiedName);
        }

        @Override
        public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, AtomicReference<JavaType> fieldAccess) {
            // If the type isn't used there's no need to proceed further
            for (JavaType.Variable varType : cu.getTypesInUse().getVariables()) {
                if (checkIsOfClassType(varType.getOwner(), fullyQualifiedName)) {
                    return super.visitCompilationUnit(cu, fieldAccess);
                }
            }
            return cu;
        }

        @Override
        public J.Identifier visitIdentifier(J.Identifier identifier, AtomicReference<JavaType> fieldAccess) {
            assert getCursor().getParent() != null;
            if (identifier.getSimpleName().equals(member) && identifier.getFieldType() != null &&
                    checkIsOfClassType(identifier.getFieldType().getOwner(), fullyQualifiedName) &&
                    !(getCursor().getParent().firstEnclosingOrThrow(J.class) instanceof J.FieldAccess)) {
                assert identifier.getType() != null;
                fieldAccess.set(identifier.getFieldType());
            }
            return identifier;
        }
    }

    private boolean isReferenceToThisType(@Nullable JavaType type) {
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(type);
        return fq != null && TypeUtils.fullyQualifiedNamesAreEqual(fq.getFullyQualifiedName(), fullyQualifiedName);
    }

    // a nested type may arrive as a.Outer$Inner, while imports read a.Outer.Inner
    private String dottedName() {
        return TypeUtils.toFullyQualifiedName(fullyQualifiedName);
    }

    private String simpleName() {
        String dottedName = dottedName();
        return dottedName.substring(dottedName.lastIndexOf('.') + 1);
    }

    private boolean importWouldRebindOtherReferences(JavaSourceFile cu) {
        String simpleName = simpleName();
        for (J.ClassDeclaration classDecl : cu.getClasses()) {
            if (simpleName.equals(classDecl.getSimpleName()) && !isReferenceToThisType(classDecl.getType())) {
                return true;
            }
        }
        AtomicBoolean rebinds = new AtomicBoolean();
        new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.Import visitImport(J.Import import_, AtomicBoolean r) {
                return import_;
            }

            @Override
            public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, AtomicBoolean r) {
                // the name of a qualified reference means the same whatever is imported
                visit(fieldAccess.getTarget(), r);
                return fieldAccess;
            }

            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, AtomicBoolean r) {
                // a name Scope does not bind resolves through this package, an on-demand import or java.lang,
                // all of which a single-type import outranks
                if (identifier.getFieldType() == null && simpleName.equals(identifier.getSimpleName()) &&
                        TypeUtils.asFullyQualified(identifier.getType()) != null &&
                        !(identifier.getType() instanceof JavaType.Unknown) && !isReferenceToThisType(identifier.getType()) &&
                        !Scope.at(getCursor()).lookup(simpleName, Scope.Namespace.TYPE).isPresent()) {
                    r.set(true);
                }
                return identifier;
            }
        }.visit(cu, rebinds);
        return rebinds.get();
    }

    @AllArgsConstructor
    private class QualifyHiddenReferences extends JavaVisitor<P> {
        private final JavaType.FullyQualified type;

        @Override
        public J visitImport(J.Import import_, P p) {
            return import_;
        }

        @Override
        public J visitFieldAccess(J.FieldAccess fieldAccess, P p) {
            if (fieldAccess.getName().getFieldType() == null && isReferenceToThisType(fieldAccess.getType())) {
                return fieldAccess;
            }
            return super.visitFieldAccess(fieldAccess, p);
        }

        @Override
        public J visitIdentifier(J.Identifier identifier, P p) {
            JavaType.FullyQualified referenced = TypeUtils.asFullyQualified(identifier.getType());
            if (identifier.getFieldType() == null && referenced != null && isReferenceToThisType(referenced) &&
                    identifier.getSimpleName().equals(simpleName()) &&
                    !isTypeReferenceSafeToShorten(getCursor(), identifier.getSimpleName(), type)) {
                return FullyQualifyTypeReference.qualifiedName(referenced, identifier.getPrefix(), identifier.getAnnotations());
            }
            return super.visitIdentifier(identifier, p);
        }
    }

    @AllArgsConstructor
    private class ShortenFullyQualifiedTypeReferences extends ShortenFullyQualifiedReference {
        private final JavaType.FullyQualified typeToShorten;

        @Override
        public J visitFieldAccess(J.FieldAccess fieldAccess, P p) {
            if (fieldAccess.isFullyQualifiedClassReference(typeToShorten.getFullyQualifiedName()) &&
                    isTypeReferenceSafeToShorten(getCursor(), fieldAccess.getSimpleName(), typeToShorten)) {
                return fieldAccess.getName().withPrefix(fieldAccess.getPrefix());
            }
            return super.visitFieldAccess(fieldAccess, p);
        }

        @Override
        public J visitIdentifier(J.Identifier identifier, P p) {
            if (isFullyQualifiedClassReference(identifier, typeToShorten.getFullyQualifiedName()) &&
                    isTypeReferenceSafeToShorten(getCursor(), typeToShorten.getClassName(), typeToShorten)) {
                return identifier.withSimpleName(typeToShorten.getClassName());
            }
            return super.visitIdentifier(identifier, p);
        }
    }

    @AllArgsConstructor
    private class ShortenFullyQualifiedMemberReferences extends ShortenFullyQualifiedReference {
        private final JavaType memberToShorten;

        @Override
        public J visitMethodInvocation(J.MethodInvocation methodInvocation, P p) {
            J.MethodInvocation mi = (J.MethodInvocation) super.visitMethodInvocation(methodInvocation, p);
            if (!(memberToShorten instanceof JavaType.Method)) {
                return mi;
            }
            JavaType.Method m = (JavaType.Method) memberToShorten;
            JavaType.FullyQualified targetType = m.getDeclaringType();

            if (isFullyQualifiedClassReference(mi.getSelect(), targetType.getFullyQualifiedName()) && mi.getSimpleName().equals(m.getName())) {
                return methodInvocation.withSelect(null);
            }
            return mi;
        }

        @Override
        public J visitFieldAccess(J.FieldAccess fieldAccess, P p) {
            if (!(memberToShorten instanceof JavaType.Variable)) {
                return super.visitFieldAccess(fieldAccess, p);
            }
            JavaType.Variable var = (JavaType.Variable) memberToShorten;
            JavaType.FullyQualified targetType = (JavaType.FullyQualified) var.getOwner();
            if (targetType != null) {
                if (fieldAccess.getTarget() instanceof J.FieldAccess) {
                    J.FieldAccess target = (J.FieldAccess) fieldAccess.getTarget();
                    if (target.isFullyQualifiedClassReference(targetType.getFullyQualifiedName())) {
                        return fieldAccess.getName().withPrefix(fieldAccess.getPrefix());
                    }
                }
            }
            return super.visitFieldAccess(fieldAccess, p);
        }
    }

    private abstract class ShortenFullyQualifiedReference extends JavaVisitor<P> {
        @Override
        public J visitImport(J.Import _import, P p) {
            return _import;
        }

        @Override
        protected JavadocVisitor<P> getJavadocVisitor() {
            return new JavadocVisitor<P>(new JavaVisitor<>()) {
                @Override
                public Javadoc visitReference(Javadoc.Reference reference, P p) {
                    return reference;
                }
            };
        }

        protected boolean isFullyQualifiedClassReference(@Nullable Expression expr, String className) {
            if (expr instanceof J.FieldAccess) {
                return ((J.FieldAccess) expr).isFullyQualifiedClassReference(className);
            }
            if (expr instanceof J.Identifier) {
                J.Identifier id = (J.Identifier) expr;
                return id.getFieldType() == null && id.getSimpleName().equals(className);
            }
            return false;
        }
    }
}
