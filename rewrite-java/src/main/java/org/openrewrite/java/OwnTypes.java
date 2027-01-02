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
package org.openrewrite.java;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;

import java.util.*;
import java.util.function.Function;

/**
 * Renames the types that the repository declares where the {@link JavaSourceSet} marker of a file lists them.
 * <p>
 * Every file of a source set has the same marker, which lists tens of thousands of types. What is read off it is kept on
 * the root cursor for the next file, so those files share the updated marker too. It follows from the marker and the
 * recipe's options alone.
 */
class OwnTypes {
    private static final String CACHE_KEY = "org.openrewrite.java.ownTypes";

    /**
     * No recipe renames these. A marker lists them without the dependency they are from, as it does the repository's own.
     */
    private static final List<String> JDK_PACKAGES = Arrays.asList("java.", "javax.", "jdk.", "sun.", "com.sun.");

    private @Nullable JavaSourceSet listedBy;
    private NavigableSet<String> names = Collections.emptyNavigableSet();

    /**
     * The last marker that each rename got, and what it made of it.
     */
    private final Map<Object, JavaSourceSet[]> renames = new HashMap<>();

    private OwnTypes() {
    }

    /**
     * @param rename   identifies the rename, with its {@link Object#equals}
     * @param newNames the new names by old of those that the rename changes among the names of the repository's types
     * @return the file with the marker updated, or the same file where the rename changes no name on it
     */
    static JavaSourceFile rename(JavaSourceFile cu, Cursor cursor, Object rename,
                                 Function<NavigableSet<String>, Map<String, String>> newNames) {
        return (JavaSourceFile) JavaSourceSet.updateOnSourceFile(cu, sourceSet -> {
            OwnTypes ownTypes = cursor.getRoot().computeMessageIfAbsent(CACHE_KEY, k -> new OwnTypes());
            JavaSourceSet[] last = ownTypes.renames.get(rename);
            // By identity, as a marker equals the one it was updated from
            if (last == null || last[0] != sourceSet) {
                last = new JavaSourceSet[]{sourceSet, sourceSet.renameTypes(newNames.apply(ownTypes.in(sourceSet)))};
                ownTypes.renames.put(rename, last);
            }
            return last[1];
        });
    }

    private NavigableSet<String> in(JavaSourceSet sourceSet) {
        if (listedBy != sourceSet) {
            Set<String> fromDependencies = new HashSet<>();
            for (List<JavaType.FullyQualified> types : sourceSet.getGavToTypes().values()) {
                for (JavaType.FullyQualified type : types) {
                    fromDependencies.add(type.getFullyQualifiedName());
                }
            }
            NavigableSet<String> own = new TreeSet<>();
            for (JavaType.FullyQualified type : sourceSet.getClasspath()) {
                String name = type.getFullyQualifiedName();
                if (!fromDependencies.contains(name) && JDK_PACKAGES.stream().noneMatch(name::startsWith)) {
                    own.add(name);
                }
            }
            names = Collections.unmodifiableNavigableSet(own);
            listedBy = sourceSet;
        }
        return names;
    }

    static String packageOf(String name) {
        int nested = name.indexOf('$');
        int packageEnd = (nested < 0 ? name : name.substring(0, nested)).lastIndexOf('.');
        return packageEnd < 0 ? "" : name.substring(0, packageEnd);
    }
}
