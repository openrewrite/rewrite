/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript.internal;

import org.jspecify.annotations.Nullable;

import java.util.Collection;

/**
 * A dependency recipe whose edit can be decided together with those of others, so that a package manager accepts or
 * rejects them as one.
 */
public interface NodeDependencyEdit extends NodeDependencyEdits.Decider {

    /**
     * The names, or the glob patterns of {@link PackageJsonHelper#compileGlobPattern(String)}, of the packages this
     * recipe's options ask to edit.
     */
    Collection<String> editedPackages();

    /**
     * Why this recipe's options keep its edit from being decided together with others; null when they do not.
     */
    default @Nullable String unsupportedTogether() {
        return null;
    }

    /**
     * Whether this recipe asks for npm's stale peer conflicts to be reconciled, a setting of the whole edit; null
     * when its options do not say.
     */
    default @Nullable Boolean reconcilesNpmPeerDependencies() {
        return null;
    }
}
