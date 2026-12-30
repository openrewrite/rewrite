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
package org.openrewrite.maven.internal;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.openrewrite.Recipe;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Tells dependency recipes from recipes that wrap one, which may scan with it and then decide not to edit.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class WrappedRecipes {
    // The recipes in rewrite-java-dependencies wrap a Maven and a Gradle recipe without conditions of their own
    private static final Set<String> PACKAGES = new HashSet<>(Arrays.asList(
            "org.openrewrite.maven",
            "org.openrewrite.gradle",
            "org.openrewrite.gradle.plugins",
            "org.openrewrite.java.dependencies"));

    /**
     * @param running The recipe that is running while a dependency recipe scans.
     * @return Whether the dependency recipe also gets to edit what it scanned, when the YAML preconditions hold.
     */
    public static boolean editsWhatItScanned(Recipe running) {
        Recipe recipe = running;
        while (recipe instanceof Recipe.DelegatingRecipe) {
            recipe = ((Recipe.DelegatingRecipe) recipe).getDelegate();
        }
        String name = recipe.getClass().getName();
        return PACKAGES.contains(name.substring(0, Math.max(0, name.lastIndexOf('.'))));
    }
}
