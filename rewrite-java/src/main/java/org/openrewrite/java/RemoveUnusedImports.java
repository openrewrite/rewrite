/*
 * Copyright 2020 the original author or authors.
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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.internal.ImportComments;
import org.openrewrite.java.internal.PackageNameUtils;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.style.ImportLayoutStyle;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.style.Style;

import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.style.ImportLayoutStyle.isPackageAlwaysFolded;
import static org.openrewrite.java.tree.TypeUtils.fullyQualifiedNamesAreEqual;
import static org.openrewrite.java.tree.TypeUtils.toFullyQualifiedName;

/**
 * This recipe will remove any imports for types that are not referenced within the compilation unit. This recipe
 * is aware of the import layout style and will correctly handle unfolding of wildcard imports if the import counts
 * drop below the configured values.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveUnusedImports extends Recipe {

    String displayName = "Remove unused imports";

    String description = "Remove imports for types that are not referenced. As a precaution against incorrect changes no imports " +
               "will be removed from any source where unknown types are referenced.";

    Set<String> tags = singleton("RSPEC-S1128");

    Duration estimatedEffortPerOccurrence = Duration.ofMinutes(5);

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new NoMissingTypes(), new RemoveUnusedImportsVisitor());
    }

    private static class RemoveUnusedImportsVisitor extends JavaIsoVisitor<ExecutionContext> {

        @Override
        public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
            ImportLayoutStyle layoutStyle = Optional.ofNullable(Style.from(ImportLayoutStyle.class, cu))
                    .orElse(IntelliJ.importLayout());
            String sourcePackage = cu.getPackageDeclaration() == null ? "" :
                    PackageNameUtils.getPackageName(cu.getPackageDeclaration());
            Map<String, TreeSet<String>> methodsAndFieldsByTypeName = new HashMap<>();
            Map<String, Set<JavaType.FullyQualified>> typesByPackage = new HashMap<>();

            // Collect all unqualified type references upfront for efficiency
            Set<String> unqualifiedTypeNames = collectUnqualifiedTypeNames(cu);

            Set<String> sourceIdentifierNames = RemoveImport.namesInSource(cu);

            for (JavaType.Method method : cu.getTypesInUse().getUsedMethods()) {
                if (method.hasFlags(Flag.Static)) {
                    methodsAndFieldsByTypeName.computeIfAbsent(method.getDeclaringType().getFullyQualifiedName(), t -> new TreeSet<>())
                            .add(method.getName());
                }
            }

            for (JavaType.Variable variable : cu.getTypesInUse().getVariables()) {
                JavaType.FullyQualified fq = TypeUtils.asFullyQualified(variable.getOwner());
                if (fq != null && !"class".equals(variable.getName())) {
                    methodsAndFieldsByTypeName.computeIfAbsent(fq.getFullyQualifiedName(), f -> new TreeSet<>())
                            .add(variable.getName());
                }
            }

            for (JavaType javaType : cu.getTypesInUse().getTypesInUse()) {
                if (javaType instanceof JavaType.Parameterized) {
                    JavaType.Parameterized parameterized = (JavaType.Parameterized) javaType;
                    addByImportTarget(typesByPackage, parameterized.getType());
                    for (JavaType typeParameter : parameterized.getTypeParameters()) {
                        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(typeParameter);
                        if (fq != null) {
                            addByImportTarget(typesByPackage, fq);
                        }
                    }
                } else if (javaType instanceof JavaType.FullyQualified) {
                    addByImportTarget(typesByPackage, (JavaType.FullyQualified) javaType);
                }
            }

            boolean changed = false;

            // the key is a list because a star import may get replaced with multiple unfolded imports
            List<ImportUsage> importUsage = new ArrayList<>(cu.getPadding().getImports().size());
            for (JRightPadded<J.Import> anImport : cu.getPadding().getImports()) {
                // assume initially that all imports are unused
                ImportUsage singleUsage = new ImportUsage();
                singleUsage.imports.add(anImport);
                importUsage.add(singleUsage);
            }

            // whenever an import statement is found to be used and not already in use it should be marked true
            Set<String> checkedImports = new HashSet<>();
            Set<String> usedWildcardImports = new HashSet<>();
            Set<String> usedStaticWildcardImports = new HashSet<>();
            for (ImportUsage anImport : importUsage) {
                J.Import elem = anImport.imports.get(0).getElement();
                J.FieldAccess qualid = elem.getQualid();
                J.Identifier name = qualid.getName();

                if (checkedImports.contains(importKey(elem))) {
                    anImport.used = false;
                    changed = true;
                } else if (elem.isStatic()) {
                    String outerType = elem.getTypeName();
                    SortedSet<String> methodsAndFields = methodsAndFieldsByTypeName.get(outerType);

                    // some class names are not handled properly by `getTypeName()`
                    // see https://github.com/openrewrite/rewrite/issues/1698 for more detail
                    String target = qualifiedName(qualid.getTarget());
                    String modifiedTarget = methodsAndFieldsByTypeName.keySet().stream()
                            .filter((fqn) -> fullyQualifiedNamesAreEqual(target, fqn))
                            .findFirst()
                            .orElse(target);
                    SortedSet<String> targetMethodsAndFields = methodsAndFieldsByTypeName.get(modifiedTarget);

                    Set<JavaType.FullyQualified> staticClasses = null;
                    for (JavaType.FullyQualified maybeStatic : typesByPackage.getOrDefault(target, emptySet())) {
                        if (maybeStatic.getOwningClass() != null && toFullyQualifiedName(outerType).startsWith(toFullyQualifiedName(maybeStatic.getOwningClass().getFullyQualifiedName()))) {
                            if (staticClasses == null) {
                                staticClasses = new HashSet<>();
                            }
                            staticClasses.add(maybeStatic);
                        }
                    }

                    if (methodsAndFields == null && targetMethodsAndFields == null && staticClasses == null) {
                        anImport.used = false;
                        changed = true;
                    } else if ("*".equals(qualid.getSimpleName())) {
                        SortedSet<String> unfoldedMethodsAndFields = methodsAndFields != null ? methodsAndFields : targetMethodsAndFields;
                        if (isPackageAlwaysFolded(layoutStyle.getPackagesToFold(), elem)) {
                            anImport.used = true;
                            usedStaticWildcardImports.add(elem.getTypeName());
                        } else if (((unfoldedMethodsAndFields == null ? 0 : unfoldedMethodsAndFields.size()) +
                                (staticClasses == null ? 0 : staticClasses.size())) < layoutStyle.getNameCountToUseStarImport()) {
                            List<JRightPadded<J.Import>> unfolded = new ArrayList<>();
                            if (unfoldedMethodsAndFields != null) {
                                for (String method : unfoldedMethodsAndFields) {
                                    unfolded.add(new JRightPadded<>(elem
                                            .withId(randomId())
                                            .withQualid(qualid.withName(name.withSimpleName(method)))
                                            .withPrefix(Space.format("\n")), Space.EMPTY, Markers.EMPTY));
                                }
                            }

                            if (staticClasses != null) {
                                for (JavaType.FullyQualified fqn : staticClasses) {
                                    unfolded.add(new JRightPadded<>(elem
                                            .withId(randomId())
                                            .withQualid(qualid.withName(name.withSimpleName(fqn.getClassName().contains(".") ? fqn.getClassName().substring(fqn.getClassName().lastIndexOf(".") + 1) : fqn.getClassName())))
                                            .withPrefix(Space.format("\n")), Space.EMPTY, Markers.EMPTY));
                                }
                            }

                            replaceWithUnfolded(anImport, unfolded, checkedImports);
                            changed = true;
                        } else {
                            usedStaticWildcardImports.add(elem.getTypeName());
                        }
                    } else if (staticClasses != null && staticClasses.stream().anyMatch(c -> fullyQualifiedNamesAreEqual(elem.getTypeName(), c.getFullyQualifiedName())) ||
                            (methodsAndFields != null && methodsAndFields.contains(qualid.getSimpleName())) ||
                            (targetMethodsAndFields != null && targetMethodsAndFields.contains(qualid.getSimpleName()))) {
                        anImport.used = true;
                    } else {
                        anImport.used = false;
                        changed = true;
                    }
                } else {
                    String target = qualifiedName(qualid.getTarget());
                    Set<JavaType.FullyQualified> types = typesByPackage.getOrDefault(target, new HashSet<>());
                    Set<JavaType.FullyQualified> typesByFullyQualifiedClassPath = typesByPackage.getOrDefault(toFullyQualifiedName(target), new HashSet<>());
                    Set<String> topLevelTypeNames = Stream.concat(types.stream(), typesByFullyQualifiedClassPath.stream())
                            .filter(fq -> fq.getOwningClass() == null)
                            .map(JavaType.FullyQualified::getFullyQualifiedName)
                            .collect(toSet());
                    Set<JavaType.FullyQualified> combinedTypes = Stream.concat(types.stream(), typesByFullyQualifiedClassPath.stream())
                            .filter(fq -> fq.getOwningClass() == null || !topLevelTypeNames.contains(fq.getOwningClass().getFullyQualifiedName()))
                            .collect(toSet());
                    JavaType.FullyQualified qualidType = TypeUtils.asFullyQualified(elem.getQualid().getType());
                    boolean noEvidenceOfUse = combinedTypes.isEmpty() &&
                            !unqualifiedTypeNames.contains(elem.getTypeName()) &&
                            !sourceIdentifierNames.contains(qualid.getSimpleName());
                    boolean shadowedBySourcePackage = sourcePackage.equals(elem.getPackageName()) &&
                            qualidType != null && !qualidType.getFullyQualifiedName().contains("$");
                    if (noEvidenceOfUse || shadowedBySourcePackage) {
                        anImport.used = false;
                        changed = true;
                    } else if ("*".equals(elem.getQualid().getSimpleName())) {
                        if (isPackageAlwaysFolded(layoutStyle.getPackagesToFold(), elem)) {
                            anImport.used = true;
                            usedWildcardImports.add(elem.getPackageName());
                        } else if (combinedTypes.size() < layoutStyle.getClassCountToUseStarImport()) {
                            // unfold only the types that are used unqualified
                            List<JRightPadded<J.Import>> unfolded = new ArrayList<>();
                            combinedTypes.stream()
                                    .filter(fqType -> unqualifiedTypeNames.contains(fqType.getFullyQualifiedName()))
                                    .map(JavaType.FullyQualified::getClassName)
                                    .sorted()
                                    .distinct()
                                    .forEach(type -> unfolded.add(new JRightPadded<>(elem
                                            .withId(randomId())
                                            .withQualid(qualid.withName(name.withSimpleName(type.substring(type.lastIndexOf('.') + 1))))
                                            .withPrefix(Space.format("\n")), Space.EMPTY, Markers.EMPTY))
                                    );

                            replaceWithUnfolded(anImport, unfolded, checkedImports);
                            changed = true;
                        } else {
                            usedWildcardImports.add(target);
                        }
                    } else if (!sourceIdentifierNames.contains(qualid.getSimpleName())) {
                        // The imported type's simple name doesn't appear anywhere in the source code;
                        // it only appears in type attribution (e.g., as a parameter type of a statically imported method)
                        anImport.used = false;
                        changed = true;
                    } else if (!combinedTypes.isEmpty() &&
                            combinedTypes.stream().noneMatch(c -> fullyQualifiedNamesAreEqual(c.getFullyQualifiedName(), elem.getTypeName())) &&
                            !unqualifiedTypeNames.contains(elem.getTypeName())) {
                        // Empty combinedTypes means type attribution is partial; the simple-name check
                        // above is the only reliable signal, so keep the import.
                        anImport.used = false;
                        changed = true;
                    }
                }
                checkedImports.add(importKey(elem));
            }

            // Do not use direct imports that are imported by a wildcard import
            Set<String> ambiguousStaticImportNames = getAmbiguousStaticImportNames(cu);
            Set<String> primitiveOverloadImports = primitiveOverloadImportsToRetain(cu, usedStaticWildcardImports);
            Namesakes namesakes = new Namesakes(cu, sourcePackage, usedStaticWildcardImports, ctx);
            for (ImportUsage anImport : importUsage) {
                if (anImport.imports.isEmpty()) {
                    continue; // Skip import usages that have been completely removed
                }
                J.Import elem = anImport.imports.get(0).getElement();
                if (!"*".equals(elem.getQualid().getSimpleName())) {
                    if (elem.isStatic()) {
                        if (usedStaticWildcardImports.contains(elem.getTypeName()) &&
                                !ambiguousStaticImportNames.contains(elem.getQualid().getSimpleName()) &&
                                !primitiveOverloadImports.contains(elem.getQualid().getSimpleName())) {
                            anImport.used = false;
                            changed = true;
                        }
                    } else {
                        if (usedWildcardImports.size() == 1 && usedWildcardImports.contains(elem.getPackageName()) && !elem.getTypeName().contains("$") && !conflictsWithJavaLang(elem) &&
                            !namesakes.mayHide(elem)) {
                            anImport.used = false;
                            changed = true;
                        }
                    }
                }
            }

            if (changed) {
                List<JRightPadded<J.Import>> imports = new ArrayList<>();
                Space lastUnusedImportSpace = null;
                for (ImportUsage anImportGroup : importUsage) {
                    if (anImportGroup.used) {
                        List<JRightPadded<J.Import>> importGroup = anImportGroup.imports;
                        for (int i = 0; i < importGroup.size(); i++) {
                            JRightPadded<J.Import> anImport = importGroup.get(i);
                            if (i == 0 && lastUnusedImportSpace != null) {
                                Space prefix = anImport.getElement().getPrefix();
                                Space replacement = prefix.getLastWhitespace().chars().filter(c -> c == '\n').count() <= 1 ?
                                        lastUnusedImportSpace : prefix;
                                anImport = anImport.withElement(anImport.getElement().withPrefix(replacement.withComments(
                                        Stream.concat(lastUnusedImportSpace.getComments().stream(),
                                                prefix.getComments().stream()).collect(toList()))));
                            }
                            imports.add(anImport);
                        }
                        lastUnusedImportSpace = null;
                    } else if (!anImportGroup.imports.isEmpty()) {
                        J.Import unused = anImportGroup.imports.get(0).getElement();
                        List<Comment> comments = new ArrayList<>();
                        if (lastUnusedImportSpace == null) {
                            lastUnusedImportSpace = unused.getPrefix();
                        } else {
                            comments.addAll(lastUnusedImportSpace.getComments());
                        }
                        comments.addAll(unused.getComments());
                        comments.addAll(internalComments(unused));
                        lastUnusedImportSpace = lastUnusedImportSpace.withComments(comments);
                    }
                }

                cu = cu.getPadding().withImports(imports);
                if (lastUnusedImportSpace != null && !lastUnusedImportSpace.getComments().isEmpty()) {
                    Space following = cu.getClasses().isEmpty() ? cu.getEof() : cu.getClasses().get(0).getPrefix();
                    List<Comment> comments = new ArrayList<>(lastUnusedImportSpace.getComments());
                    comments.addAll(following.getComments());
                    following = following.withComments(comments);
                    if (cu.getClasses().isEmpty()) {
                        cu = cu.withEof(following);
                    } else {
                        J.ClassDeclaration firstClass = cu.getClasses().get(0).withPrefix(following);
                        cu = cu.withClasses(ListUtils.mapFirst(cu.getClasses(), cd -> firstClass));
                    }
                }
                if (cu.getImports().isEmpty() && !cu.getClasses().isEmpty()) {
                    cu = autoFormat(cu, cu.getClasses().get(0).getName(), ctx, getCursor().getParentOrThrow());
                }
            }

            return cu;
        }

        /**
         * Replaces a star import with its unfolded imports, less those repeating an import above them.
         * When none remain, the star import stays in place as unused, so its prefix passes to the next import.
         */
        private void replaceWithUnfolded(ImportUsage starImport, List<JRightPadded<J.Import>> unfolded, Set<String> checkedImports) {
            unfolded.removeIf(i -> !checkedImports.add(importKey(i.getElement())));
            if (unfolded.isEmpty()) {
                starImport.used = false;
                return;
            }
            J.Import star = starImport.imports.get(0).getElement();
            for (int i = 1; i < unfolded.size(); i++) {
                JRightPadded<J.Import> anImport = unfolded.get(i);
                J.Import withoutComments = (J.Import) new JavaIsoVisitor<Void>() {
                    @Override
                    public Space visitSpace(Space space, Space.Location loc, Void unused) {
                        return space.withComments(Collections.emptyList());
                    }
                }.visitNonNull(anImport.getElement(), null);
                unfolded.set(i, anImport.withElement(withoutComments));
            }
            unfolded.set(0, unfolded.get(0).withElement(unfolded.get(0).getElement().withPrefix(star.getPrefix())));
            ImportComments.unfoldComments(getCursor(), star, unfolded);
            starImport.imports.clear();
            starImport.imports.addAll(unfolded);
        }

        private static String qualifiedName(Expression name) {
            if (name instanceof J.Identifier) {
                return ((J.Identifier) name).getSimpleName();
            }
            J.FieldAccess fieldAccess = (J.FieldAccess) name;
            return qualifiedName(fieldAccess.getTarget()) + "." + fieldAccess.getSimpleName();
        }

        private static String importKey(J.Import anImport) {
            return (anImport.isStatic() ? "static " : "") + qualifiedName(anImport.getQualid()) +
                    (anImport.getAlias() == null ? "" : " as " + anImport.getAlias().getSimpleName());
        }

        private static List<Comment> internalComments(J.Import anImport) {
            List<Comment> comments = new ArrayList<>();
            new JavaIsoVisitor<List<Comment>>() {
                @Override
                public Space visitSpace(Space space, Space.Location loc, List<Comment> collected) {
                    collected.addAll(space.getComments());
                    return space;
                }
            }.visit(anImport.withPrefix(Space.EMPTY), comments);
            return comments;
        }

        private static void addByImportTarget(Map<String, Set<JavaType.FullyQualified>> typesByPackage, JavaType.FullyQualified fq) {
            typesByPackage.computeIfAbsent(
                    fq.getOwningClass() == null ?
                            fq.getPackageName() :
                            toFullyQualifiedName(fq.getOwningClass().getFullyQualifiedName()),
                    f -> new HashSet<>()).add(fq);
        }

        private static Set<String> primitiveOverloadImportsToRetain(J.CompilationUnit cu, Set<String> retainedStars) {
            if (retainedStars.size() < 2) {
                return emptySet();
            }
            Set<String> keep = new HashSet<>();
            Map<String, Set<String>> directOwners = new HashMap<>();
            for (J.Import anImport : cu.getImports()) {
                if (anImport.isStatic() && !"*".equals(anImport.getQualid().getSimpleName())) {
                    directOwners.computeIfAbsent(anImport.getQualid().getSimpleName(), n -> new HashSet<>())
                            .add(anImport.getTypeName());
                }
            }
            new JavaIsoVisitor<Set<String>>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Set<String> names) {
                    JavaType.Method selected = call.getMethodType();
                    Set<String> owners = directOwners.getOrDefault(call.getSimpleName(), emptySet());
                    if (call.getSelect() == null && selected != null && owners.size() == 1 &&
                        owners.contains(selected.getDeclaringType().getFullyQualifiedName()) &&
                        selected.hasFlags(Flag.Static) && !selected.hasFlags(Flag.Varargs) &&
                        !memberOfEnclosingType(selected) &&
                        selected.getParameterTypes().size() == call.getArguments().size() &&
                        !selected.getParameterTypes().isEmpty()) {
                        for (J.Import star : cu.getImports()) {
                            if (!star.isStatic() || !"*".equals(star.getQualid().getSimpleName()) ||
                                !retainedStars.contains(star.getTypeName()) || owners.contains(star.getTypeName())) {
                                continue;
                            }
                            JavaType.FullyQualified target = TypeUtils.asFullyQualified(star.getQualid().getTarget().getType());
                            if (target == null) {
                                continue;
                            }
                            Iterator<JavaType.Method> candidates = target.getVisibleMethods();
                            while (candidates.hasNext()) {
                                JavaType.Method candidate = candidates.next();
                                if (candidate.getName().equals(call.getSimpleName()) && candidate.hasFlags(Flag.Static) &&
                                    !candidate.hasFlags(Flag.Private) && !candidate.hasFlags(Flag.Varargs) &&
                                    (candidate.hasFlags(Flag.Public) || candidate.getDeclaringType().getPackageName().equals(
                                      cu.getPackageDeclaration() == null ? "" : PackageNameUtils.getPackageName(cu.getPackageDeclaration()))) &&
                                    !(candidate.getDeclaringType().getKind() == JavaType.FullyQualified.Kind.Interface &&
                                      !fullyQualifiedNamesAreEqual(target.getFullyQualifiedName(), candidate.getDeclaringType().getFullyQualifiedName())) &&
                                    primitiveOverloadChanges(call, selected, candidate)) {
                                    names.add(call.getSimpleName());
                                }
                            }
                        }
                    }
                    return super.visitMethodInvocation(call, names);
                }

                private boolean memberOfEnclosingType(JavaType.Method method) {
                    Cursor child = getCursor();
                    for (Cursor parent = child.getParent(); parent != null; child = parent, parent = parent.getParent()) {
                        Object value = parent.getValue();
                        JavaType type = null;
                        if (value instanceof J.ClassDeclaration) {
                            type = ((J.ClassDeclaration) value).getType();
                        } else if (value instanceof J.NewClass && ((J.NewClass) value).getBody() == child.getValue()) {
                            type = ((J.NewClass) value).getType();
                        }
                        if (method.getDeclaringType().getKind() == JavaType.FullyQualified.Kind.Interface) {
                            // Interface static methods belong only to the interface that declares them.
                            if (value instanceof J.ClassDeclaration && TypeUtils.isOfClassType(type,
                                    method.getDeclaringType().getFullyQualifiedName())) {
                                return true;
                            }
                        } else if (TypeUtils.isAssignableTo(method.getDeclaringType(), type)) {
                            return true;
                        }
                    }
                    return false;
                }
            }.visit(cu, keep);
            return keep;
        }

        private static boolean primitiveOverloadChanges(J.MethodInvocation call, JavaType.Method selected,
                                                        JavaType.Method candidate) {
            List<JavaType> original = selected.getParameterTypes();
            List<JavaType> other = candidate.getParameterTypes();
            if (original.size() != other.size() ||
                fullyQualifiedNamesAreEqual(selected.getDeclaringType().getFullyQualifiedName(),
                  candidate.getDeclaringType().getFullyQualifiedName())) {
                return false;
            }
            boolean originalMoreSpecific = true;
            boolean distinctParameters = false;
            for (int i = 0; i < original.size(); i++) {
                JavaType actual = call.getArguments().get(i).getType();
                if (!primitiveWidening(actual, original.get(i)) || !primitiveWidening(actual, other.get(i))) {
                    return false;
                }
                originalMoreSpecific &= primitiveWidening(original.get(i), other.get(i));
                distinctParameters |= original.get(i) != other.get(i);
            }
            if (originalMoreSpecific && distinctParameters) {
                return false;
            }
            // With equal signatures a method declared in a subclass remains more specific.
            return !(!distinctParameters && candidate.getDeclaringType().getKind() != JavaType.FullyQualified.Kind.Interface &&
                     selected.getDeclaringType().getKind() != JavaType.FullyQualified.Kind.Interface &&
                     TypeUtils.isAssignableTo(candidate.getDeclaringType(), selected.getDeclaringType()));
        }

        private static boolean primitiveWidening(@Nullable JavaType from, JavaType to) {
            if (!(from instanceof JavaType.Primitive) || !(to instanceof JavaType.Primitive)) {
                return false;
            }
            switch ((JavaType.Primitive) from) {
                case Boolean:
                    return to == JavaType.Primitive.Boolean;
                case Byte:
                    return to == JavaType.Primitive.Byte || primitiveWidening(JavaType.Primitive.Short, to);
                case Short:
                case Char:
                    return to == from || primitiveWidening(JavaType.Primitive.Int, to);
                case Int:
                    return to == JavaType.Primitive.Int || primitiveWidening(JavaType.Primitive.Long, to);
                case Long:
                    return to == JavaType.Primitive.Long || primitiveWidening(JavaType.Primitive.Float, to);
                case Float:
                    return to == JavaType.Primitive.Float || to == JavaType.Primitive.Double;
                case Double:
                    return to == JavaType.Primitive.Double;
                default:
                    return false;
            }
        }

        private static Set<String> getAmbiguousStaticImportNames(J.CompilationUnit cu) {
            Set<String> typesWithWildcardImport = new HashSet<>();
            for (J.Import elem : cu.getImports()) {
                if ("*".equals(elem.getQualid().getSimpleName())) {
                    typesWithWildcardImport.add(elem.getTypeName());
                }
            }
            Set<JavaType.FullyQualified> qualifiedTypes = new HashSet<>();
            for (JavaType.Variable variable : cu.getTypesInUse().getVariables()) {
                JavaType.FullyQualified fq = TypeUtils.asFullyQualified(variable.getOwner());
                if (fq != null && typesWithWildcardImport.contains(fq.getFullyQualifiedName())) {
                    qualifiedTypes.add(fq);
                }
            }
            Set<String> seen = new HashSet<>();
            Set<String> ambiguous = new HashSet<>();
            for (JavaType.FullyQualified fq : qualifiedTypes) {
                for (JavaType.Variable member : fq.getMembers()) {
                    if (!seen.add(member.getName())) {
                        ambiguous.add(member.getName());
                    }
                }
            }
            return ambiguous;
        }

        private static final Set<String> JAVA_LANG_CLASS_NAMES = new HashSet<>(Arrays.asList(
                "AbstractMethodError",
                "Appendable",
                "ArithmeticException",
                "ArrayIndexOutOfBoundsException",
                "ArrayStoreException",
                "AssertionError",
                "AutoCloseable",
                "Boolean",
                "BootstrapMethodError",
                "Byte",
                "Character",
                "CharSequence",
                "Class",
                "ClassCastException",
                "ClassCircularityError",
                "ClassFormatError",
                "ClassLoader",
                "ClassNotFoundException",
                "ClassValue",
                "Cloneable",
                "CloneNotSupportedException",
                "Comparable",
                "Deprecated",
                "Double",
                "Enum",
                "EnumConstantNotPresentException",
                "Error",
                "Exception",
                "ExceptionInInitializerError",
                "Float",
                "FunctionalInterface",
                "IllegalAccessError",
                "IllegalAccessException",
                "IllegalArgumentException",
                "IllegalCallerException",
                "IllegalMonitorStateException",
                "IllegalStateException",
                "IllegalThreadStateException",
                "IncompatibleClassChangeError",
                "IndexOutOfBoundsException",
                "InheritableThreadLocal",
                "InstantiationError",
                "InstantiationException",
                "Integer",
                "InternalError",
                "InterruptedException",
                "Iterable",
                "LayerInstantiationException",
                "LinkageError",
                "Long",
                "MatchException",
                "Math",
                "Module",
                "ModuleLayer",
                "NegativeArraySizeException",
                "NoClassDefFoundError",
                "NoSuchFieldError",
                "NoSuchFieldException",
                "NoSuchMethodError",
                "NoSuchMethodException",
                "NullPointerException",
                "Number",
                "NumberFormatException",
                "Object",
                "OutOfMemoryError",
                "Override",
                "Package",
                "Process",
                "ProcessBuilder",
                "ProcessHandle",
                "Readable",
                "Record",
                "ReflectiveOperationException",
                "Runnable",
                "Runtime",
                "RuntimeException",
                "RuntimePermission",
                "SafeVarargs",
                "ScopedValue",
                "SecurityException",
                "SecurityManager",
                "Short",
                "StackOverflowError",
                "StackTraceElement",
                "StackWalker",
                "StrictMath",
                "String",
                "StringBuffer",
                "StringBuilder",
                "StringIndexOutOfBoundsException",
                "StringTemplate",
                "SuppressWarnings",
                "System",
                "Thread",
                "ThreadDeath",
                "ThreadGroup",
                "ThreadLocal",
                "Throwable",
                "TypeNotPresentException",
                "UnknownError",
                "UnsatisfiedLinkError",
                "UnsupportedClassVersionError",
                "UnsupportedOperationException",
                "VerifyError",
                "VirtualMachineError",
                "Void",
                "WrongThreadException"
        ));

        private static boolean conflictsWithJavaLang(J.Import elem) {
            return JAVA_LANG_CLASS_NAMES.contains(elem.getClassName());
        }

        /**
         * Collect all fully qualified names of types that are used in unqualified form.
         * This is more efficient than checking each type individually during wildcard unfolding.
         *
         * @return a set of fully qualified type names that have unqualified references.
         */
        private Set<String> collectUnqualifiedTypeNames(J.CompilationUnit cu) {
            return new JavaIsoVisitor<Set<String>>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Set<String> unqualifiedTypeNames) {
                    JavaType type = identifier.getType();
                    // Check for unqualified type references (not field references), skipping `var`'s inferred type
                    if (type instanceof JavaType.FullyQualified && identifier.getFieldType() == null &&
                            !identifier.getMarkers().findFirst(JavaVarKeyword.class).isPresent() &&
                            !isQualified(identifier)) {
                        unqualifiedTypeNames.add(((JavaType.FullyQualified) type).getFullyQualifiedName());
                    }
                    return identifier;
                }

                @Override
                public J.Import visitImport(J.Import import_, Set<String> unqualifiedTypeNames) {
                    // Don't traverse into import statements
                    return import_;
                }

                private boolean isQualified(J.Identifier identifier) {
                    Object parent = getCursor().getParentTreeCursor().getValue();
                    return parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier;
                }
            }.reduce(cu, new HashSet<>());
        }
    }

    /**
     * The types that would take over the simple name of a direct import, were only a wildcard left to import it: one of
     * the file's own package, or a member type that a static wildcard imports. The {@link JavaSourceSet} tells. Where it
     * can't, the direct import stays.
     */
    private static class Namesakes {
        private final J.CompilationUnit cu;
        private final String sourcePackage;
        private final Set<String> staticWildcardImports;
        private final ExecutionContext ctx;

        /**
         * The types of the source set that share their simple name with a direct import, by name with dots only.
         * Empty where the source set doesn't list the types that the file declares, as those of an LST from an older
         * CLI, so it can't tell of the types that other files declare either.
         */
        private @Nullable Optional<Map<String, JavaType.FullyQualified>> candidates;

        Namesakes(J.CompilationUnit cu, String sourcePackage, Set<String> staticWildcardImports, ExecutionContext ctx) {
            this.cu = cu;
            this.sourcePackage = sourcePackage;
            this.staticWildcardImports = staticWildcardImports;
            this.ctx = ctx;
        }

        boolean mayHide(J.Import direct) {
            if (candidates == null) {
                candidates = candidates();
            }
            if (!candidates.isPresent()) {
                return true;
            }
            String simpleName = direct.getClassName();
            String importedName = canonical(direct.getTypeName());
            String inSourcePackage = sourcePackage.isEmpty() ? simpleName : sourcePackage + "." + simpleName;
            if (!inSourcePackage.equals(importedName) && candidates.get().containsKey(inSourcePackage)) {
                return true;
            }
            for (J.Import anImport : cu.getImports()) {
                if (anImport.isStatic() && "*".equals(anImport.getQualid().getSimpleName()) &&
                    staticWildcardImports.contains(anImport.getTypeName()) &&
                    mayDeclareMember(TypeUtils.asFullyQualified(anImport.getQualid().getTarget().getType()),
                            simpleName, importedName, new HashSet<>())) {
                    return true;
                }
            }
            return false;
        }

        private Optional<Map<String, JavaType.FullyQualified>> candidates() {
            // A rename on a file the run hasn't come to may still give a type the name
            Optional<JavaSourceSet> sourceSet = JavaSourceSet.currentWithPending(cu, ctx);
            if (!sourceSet.isPresent() || JavaSourceSet.isDirty(ctx, cu)) {
                return Optional.empty();
            }
            Set<String> declared = new HashSet<>();
            for (J.ClassDeclaration classDecl : cu.getClasses()) {
                if (classDecl.getType() != null) {
                    declared.add(classDecl.getType().getFullyQualifiedName());
                }
            }
            if (declared.isEmpty()) {
                return Optional.empty();
            }
            Set<String> simpleNames = new HashSet<>();
            for (J.Import anImport : cu.getImports()) {
                if (!anImport.isStatic()) {
                    simpleNames.add(anImport.getQualid().getSimpleName());
                }
            }
            Map<String, JavaType.FullyQualified> found = new HashMap<>();
            for (JavaType.FullyQualified type : sourceSet.get().getClasspath()) {
                String name = type.getFullyQualifiedName();
                declared.remove(name);
                if (simpleNames.contains(name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1))) {
                    found.put(canonical(name), type);
                }
            }
            return declared.isEmpty() ? Optional.of(found) : Optional.empty();
        }

        private boolean mayDeclareMember(JavaType.@Nullable FullyQualified owner, String simpleName, String importedName,
                                         Set<String> seen) {
            if (owner == null || owner instanceof JavaType.Unknown) {
                return true;
            }
            if (!seen.add(owner.getFullyQualifiedName())) {
                return false;
            }
            String memberName = canonical(owner.getFullyQualifiedName()) + "." + simpleName;
            //noinspection OptionalGetWithoutIsPresent
            JavaType.FullyQualified member = requireNonNull(candidates).get().get(memberName);
            if (member != null) {
                // A private member hides one of a supertype too, and nothing imports it
                return !memberName.equals(importedName) && !member.hasFlags(Flag.Private) &&
                       (member.hasFlags(Flag.Public) || member.getPackageName().equals(sourcePackage));
            }
            if (owner.getSupertype() == null && owner.getKind() != JavaType.FullyQualified.Kind.Interface &&
                owner.getKind() != JavaType.FullyQualified.Kind.Annotation &&
                !"java.lang.Object".equals(owner.getFullyQualifiedName())) {
                // Not the whole type, so it can have a supertype that declares the member
                return true;
            }
            if (owner.getSupertype() != null && mayDeclareMember(owner.getSupertype(), simpleName, importedName, seen)) {
                return true;
            }
            for (JavaType.FullyQualified anInterface : owner.getInterfaces()) {
                if (mayDeclareMember(anInterface, simpleName, importedName, seen)) {
                    return true;
                }
            }
            return false;
        }

        private static String canonical(String name) {
            return name.replace('$', '.');
        }
    }

    private static class ImportUsage {
        final List<JRightPadded<J.Import>> imports = new ArrayList<>();
        boolean used = true;
    }
}
