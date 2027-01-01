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
package org.openrewrite.gradle.internal;

import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.internal.ToBeRemoved;

import java.nio.file.Path;

/**
 * Guesses from a file's name whether it is a version catalog and what scripts call it. Gradle allows any name for both.
 *
 * @deprecated Only for LSTs without {@link GradleProject#getVersionSources()}, which says where the catalogs are.
 */
@Deprecated
@ToBeRemoved(after = "2027-02-01", reason = "LSTs record their catalogs in GradleProject#versionSources")
public final class CatalogFileNames {
    private static final String SUFFIX = ".versions.toml";

    private CatalogFileNames() {
    }

    public static boolean isCatalog(Path file) {
        return file.toString().endsWith(SUFFIX);
    }

    /**
     * @return what scripts call the catalog, like {@code tools} for {@code tools.versions.toml}.
     */
    static String catalogName(Path file) {
        String name = file.getFileName().toString();
        return isCatalog(file) ? name.substring(0, name.length() - SUFFIX.length()) : name;
    }
}
