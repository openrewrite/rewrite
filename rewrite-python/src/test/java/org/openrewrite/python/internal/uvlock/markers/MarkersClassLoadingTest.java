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
package org.openrewrite.python.internal.uvlock.markers;

import org.junit.jupiter.api.Test;
import org.openrewrite.marketplace.RecipeClassLoader;
import org.openrewrite.python.internal.pep440.PythonVersion;

import java.net.URL;

import static org.assertj.core.api.Assertions.assertThat;

class MarkersClassLoadingTest {

    /**
     * A recipe class loader takes every package with a {@code marker} segment from its host. These classes compare the
     * recipe's own versions, so the host's copy of them fails with a ClassCastException.
     */
    @Test
    void loadedWithTheVersionsTheyCompare() throws Exception {
        URL classes = Ranges.class.getProtectionDomain().getCodeSource().getLocation();
        try (RecipeClassLoader loader = new RecipeClassLoader(new URL[]{classes}, Ranges.class.getClassLoader())) {
            for (Class<?> type : new Class<?>[]{Ranges.class, MarkerInterner.class,
              PythonVersion.class}) {
                assertThat(loader.loadClass(type.getName()).getClassLoader()).as(type.getName()).isSameAs(loader);
            }
        }
    }
}
