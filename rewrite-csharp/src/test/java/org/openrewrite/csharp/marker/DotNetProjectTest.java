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
package org.openrewrite.csharp.marker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DotNetProjectTest {

    @Test
    void deserializesWithoutGlobalUsings() throws Exception {
        DotNetProject project = new ObjectMapper().registerModule(new ParameterNamesModule()).readValue(
          """
            {"@c":"org.openrewrite.csharp.marker.DotNetProject","@ref":1,"id":"7f0c1b1e-2f43-4b0a-8a35-0f6f4f0a3f11","projectName":"App","targetFrameworks":["net8.0"],"sdk":"Microsoft.NET.Sdk"}
            """,
          DotNetProject.class);

        assertThat(project.getTargetFrameworks()).containsExactly("net8.0");
        assertThat(project.getGlobalUsings()).isNull();
    }
}
