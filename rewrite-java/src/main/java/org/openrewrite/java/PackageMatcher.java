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

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.internal.ToBeRemoved;
import org.openrewrite.trait.Reference;

@Getter
public class PackageMatcher implements Reference.Matcher {

    private final @Nullable String targetPackage;

    @Getter
    private final Boolean recursive;

    /// @deprecated Use [#PackageMatcher(String, boolean)].
    @Deprecated
    @ToBeRemoved(after = "2027-04-02", reason = "Unused")
    public PackageMatcher(@Nullable String targetPackage) {
        this(targetPackage, false);
    }

    public PackageMatcher(@Nullable String targetPackage, boolean recursive) {
        this.targetPackage = targetPackage;
        this.recursive = recursive;
    }

    @Override
    public boolean matchesReference(Reference reference) {
        if (reference.getKind() == Reference.Kind.TYPE || reference.getKind() == Reference.Kind.PACKAGE) {
            return matchesValue(reference.getValue());
        }
        return false;
    }

    /**
     * Matches the target package itself and, when non-recursive, types declared directly in it.
     * Subpackages and the types in them match only when recursive.
     */
    boolean matchesValue(String value) {
        if (targetPackage == null) {
            return false;
        }
        return value.equals(targetPackage) ||
               value.startsWith(targetPackage + ".") && (recursive || namesTypeDirectlyIn(value, targetPackage));
    }

    /**
     * Whether the segment following {@code pkg} names a type rather than a subpackage, inferred from
     * a leading capital. A dotted string alone cannot say where the package ends, so this convention
     * is what the reference model already uses to tell {@link Reference.Kind#TYPE} from
     * {@link Reference.Kind#PACKAGE} when the providers in rewrite-properties, rewrite-yaml,
     * rewrite-xml and the service-provider reader build these references in the first place.
     */
    private boolean namesTypeDirectlyIn(String value, String pkg) {
        return value.length() > pkg.length() + 1 && Character.isUpperCase(value.charAt(pkg.length() + 1));
    }

    @Override
    public Reference.Renamer createRenamer(String newName) {
        return reference -> getReplacement(reference.getValue(), targetPackage, newName);
    }

    String getReplacement(String value, @Nullable String oldValue, String newValue) {
        if (oldValue != null) {
            if (value.equals(oldValue)) {
                return newValue;
            } else if (value.startsWith(oldValue)) {
                if (recursive || namesTypeDirectlyIn(value, oldValue)) {
                    return newValue + value.substring(oldValue.length());
                }
            }
        }
        return value;
    }
}
