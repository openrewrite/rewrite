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

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;

import java.util.*;

/**
 * The names of the types a source file declares that other files can name, so none declared inside a method.
 */
class DeclaredTypeNames {

    private DeclaredTypeNames() {
    }

    /**
     * The names as a source set lists them, so with a $ before that of a nested type. A recipe given the name with dots
     * may have left it so in the tree.
     */
    private static List<String> in(JavaSourceFile cu) {
        List<String> names = new ArrayList<>();
        addNames(cu.getClasses(), null, null, names);
        return names;
    }

    private static void addNames(List<? extends Statement> statements, @Nullable String outerInTree,
                                 @Nullable String outer, List<String> names) {
        for (Statement statement : statements) {
            if (statement instanceof J.ClassDeclaration) {
                J.ClassDeclaration classDecl = (J.ClassDeclaration) statement;
                String inTree = classDecl.getType() == null ? null : classDecl.getType().getFullyQualifiedName();
                String name = inTree;
                if (inTree != null && outerInTree != null &&
                    (inTree.startsWith(outerInTree + "$") || inTree.startsWith(outerInTree + "."))) {
                    name = outer + "$" + inTree.substring(outerInTree.length() + 1);
                }
                if (name != null) {
                    names.add(name);
                }
                addNames(classDecl.getBody().getStatements(), inTree, name, names);
            }
        }
    }

    static List<JavaType.FullyQualified> typesIn(JavaSourceFile cu) {
        List<JavaType.FullyQualified> types = new ArrayList<>();
        add(cu.getClasses(), types);
        return types;
    }

    private static void add(List<? extends Statement> statements, List<JavaType.FullyQualified> types) {
        for (Statement statement : statements) {
            if (statement instanceof J.ClassDeclaration) {
                J.ClassDeclaration classDecl = (J.ClassDeclaration) statement;
                if (classDecl.getType() != null) {
                    types.add(classDecl.getType());
                }
                add(classDecl.getBody().getStatements(), types);
            }
        }
    }

    static String packageOf(String name) {
        int nested = name.indexOf('$');
        int packageEnd = (nested < 0 ? name : name.substring(0, nested)).lastIndexOf('.');
        return packageEnd < 0 ? "" : name.substring(0, packageEnd);
    }

    static String inPackage(String packageName, String name) {
        String oldPackage = packageOf(name);
        String className = oldPackage.isEmpty() ? name : name.substring(oldPackage.length() + 1);
        return packageName.isEmpty() ? className : packageName + "." + className;
    }

    /**
     * The listed names of the types in a package and its subpackages.
     */
    static SortedSet<String> under(String packageName, NavigableSet<String> listed) {
        return packageName.isEmpty() ? listed : listed.subSet(packageName + ".", packageName + "/");
    }

    /**
     * Records what a recipe that keeps the structure of a file renamed among the types the file declares.
     */
    static void recordRenamed(JavaSourceFile before, @Nullable Tree after, ExecutionContext ctx) {
        if (after == before || !(after instanceof JavaSourceFile) ||
            !before.getMarkers().findFirst(JavaSourceSet.class).isPresent()) {
            return;
        }
        List<String> oldNames = in(before);
        List<String> newNames = in((JavaSourceFile) after);
        if (oldNames.size() != newNames.size()) {
            return;
        }
        Map<String, String> renamed = new LinkedHashMap<>();
        for (int i = 0; i < oldNames.size(); i++) {
            String oldName = oldNames.get(i);
            String newName = newNames.get(i);
            if (!oldName.equals(newName)) {
                renamed.put(oldName, newName);
            }
        }
        JavaSourceSet.renameDeclaredTypes(ctx, renamed);
    }
}
