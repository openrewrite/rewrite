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

import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The names of the types a source file declares that other files can name, so none declared inside a method.
 */
class DeclaredTypeNames {

    private DeclaredTypeNames() {
    }

    static Set<String> in(JavaSourceFile cu) {
        Set<String> names = new LinkedHashSet<>();
        for (JavaType.FullyQualified type : typesIn(cu)) {
            names.add(type.getFullyQualifiedName());
        }
        return names;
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
     * Adds the new names of a renamed type and of those nested in it.
     */
    static void rename(Set<String> declared, String oldName, String newName, Map<String, String> renamed) {
        for (String name : declared) {
            if (name.equals(oldName) || name.startsWith(oldName + "$")) {
                renamed.put(name, newName + name.substring(oldName.length()));
            }
        }
    }
}
