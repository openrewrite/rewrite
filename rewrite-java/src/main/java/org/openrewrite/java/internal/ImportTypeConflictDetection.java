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
package org.openrewrite.java.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.java.marker.ImportTypeConflicts;
import org.openrewrite.java.tree.J;

import javax.lang.model.element.Element;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.openrewrite.Tree.randomId;

/** Reads the compiler's existing package and member tables during normal compilation-unit conversion. */
public final class ImportTypeConflictDetection {
    private ImportTypeConflictDetection() {
    }

    public static J.CompilationUnit add(J.CompilationUnit cu, @Nullable PackageElement sourcePackage,
                                       Map<String, TypeElement> staticOwners,
                                       Function<String, Iterable<? extends Element>> packageMembers,
                                       BiFunction<TypeElement, String, Iterable<? extends Element>> typeMembers) {
        Map<String, String> directTypes = new LinkedHashMap<>();
        boolean hasWildcard = false;
        for (J.Import anImport : cu.getImports()) {
            if (!anImport.isStatic()) {
                if ("*".equals(anImport.getQualid().getSimpleName())) {
                    hasWildcard = true;
                } else {
                    String name = canonical(anImport.getTypeName());
                    directTypes.put(name, name.substring(name.lastIndexOf('.') + 1));
                }
            }
        }
        if (!hasWildcard || directTypes.isEmpty() || sourcePackage == null) {
            return cu;
        }
        String packageName = sourcePackage.getQualifiedName().toString();
        Set<String> checked = new LinkedHashSet<>();
        Set<String> packageConflicts = new LinkedHashSet<>();
        try {
            for (Map.Entry<String, String> direct : directTypes.entrySet()) {
                checked.add(direct.getKey());
                for (Element member : packageMembers.apply(direct.getValue())) {
                    if (member instanceof TypeElement &&
                        !canonical(((TypeElement) member).getQualifiedName().toString()).equals(direct.getKey())) {
                        packageConflicts.add(direct.getKey());
                    }
                }
            }
        } catch (RuntimeException incompletePackage) {
            // A failed completion cannot establish the absence of another type.
            return cu;
        }
        Map<String, Set<String>> checkedStatic = new LinkedHashMap<>();
        Map<String, Set<String>> staticConflicts = new LinkedHashMap<>();
        for (Map.Entry<String, TypeElement> owner : staticOwners.entrySet()) {
            Set<String> known = new LinkedHashSet<>();
            Set<String> conflicts = new LinkedHashSet<>();
            for (Map.Entry<String, String> direct : directTypes.entrySet()) {
                Answer answer = memberType(owner.getValue(), direct.getValue(), direct.getKey(), packageName, new HashSet<>(), typeMembers);
                if (answer != Answer.UNKNOWN) {
                    known.add(direct.getKey());
                }
                if (answer == Answer.CONFLICT) {
                    conflicts.add(direct.getKey());
                }
            }
            checkedStatic.put(canonical(owner.getKey()), Collections.unmodifiableSet(known));
            staticConflicts.put(canonical(owner.getKey()), Collections.unmodifiableSet(conflicts));
        }
        return cu.withMarkers(cu.getMarkers().add(new ImportTypeConflicts(randomId(), packageName,
                Collections.unmodifiableSet(checked), Collections.unmodifiableSet(packageConflicts),
                Collections.unmodifiableMap(checkedStatic), Collections.unmodifiableMap(staticConflicts))));
    }

    private enum Answer { NONE, CONFLICT, UNKNOWN }

    private static Answer memberType(TypeElement owner, String simpleName, String importedName, String sourcePackage,
                                     Set<String> seen,
                                     BiFunction<TypeElement, String, Iterable<? extends Element>> typeMembers) {
        if (!seen.add(owner.getQualifiedName().toString())) {
            return Answer.NONE;
        }
        try {
            boolean declaresName = false;
            for (Element member : typeMembers.apply(owner, simpleName)) {
                if (member instanceof TypeElement && member.getSimpleName().contentEquals(simpleName)) {
                    declaresName = true;
                    Set<Modifier> modifiers = member.getModifiers();
                    if (modifiers.contains(Modifier.STATIC) && !modifiers.contains(Modifier.PRIVATE) &&
                        (modifiers.contains(Modifier.PUBLIC) || packageOf(member).equals(sourcePackage)) &&
                        !canonical(((TypeElement) member).getQualifiedName().toString()).equals(importedName)) {
                        return Answer.CONFLICT;
                    }
                }
            }
            // A private declaration still hides a type of that name from a supertype.
            if (declaresName) {
                return Answer.NONE;
            }
            List<? extends TypeMirror> interfaces = owner.getInterfaces();
            List<TypeMirror> parents = new ArrayList<>(interfaces.size() + 1);
            parents.add(owner.getSuperclass());
            parents.addAll(interfaces);
            boolean unknown = false;
            for (TypeMirror parent : parents) {
                if (parent.getKind() == TypeKind.ERROR) {
                    unknown = true;
                } else if (parent.getKind() == TypeKind.DECLARED) {
                    Element element = ((DeclaredType) parent).asElement();
                    if (element instanceof TypeElement) {
                        Answer answer = memberType((TypeElement) element, simpleName, importedName, sourcePackage, seen, typeMembers);
                        if (answer == Answer.CONFLICT) {
                            return answer;
                        }
                        unknown |= answer == Answer.UNKNOWN;
                    }
                }
            }
            return unknown ? Answer.UNKNOWN : Answer.NONE;
        } catch (RuntimeException incompleteType) {
            return Answer.UNKNOWN;
        }
    }

    private static String packageOf(Element element) {
        for (Element enclosing = element.getEnclosingElement(); enclosing != null; enclosing = enclosing.getEnclosingElement()) {
            if (enclosing instanceof PackageElement) {
                return ((PackageElement) enclosing).getQualifiedName().toString();
            }
        }
        return "";
    }

    private static String canonical(String name) {
        return name.replace('$', '.');
    }
}
