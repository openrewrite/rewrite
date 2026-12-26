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
package org.openrewrite.gradle.marker;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.marker.JavaProject;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markers;
import org.openrewrite.text.PlainText;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;

class GradleProjectIdentityTest {

    @Test
    void aChangedBuildFileMarksOnlyItsOwnProjectsSourcesDirty() {
        ExecutionContext ctx = new InMemoryExecutionContext();

        JavaSourceSet.markDirty(ctx, file(GradleProject.builder().name("api").path(":orders:api").build()));

        assertThat(JavaSourceSet.isDirty(ctx, file(new JavaProject(randomId(), ":orders:api", null)))).isTrue();
        assertThat(JavaSourceSet.isDirty(ctx, file(new JavaProject(randomId(), ":billing:api", null)))).isFalse();
    }

    private static SourceFile file(Marker marker) {
        return PlainText.builder()
          .sourcePath(Path.of("file"))
          .text("")
          .markers(Markers.EMPTY.add(marker))
          .build();
    }
}
