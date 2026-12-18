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

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.openrewrite.internal.ObjectMappers;
import org.openrewrite.java.tree.JavaType;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

class JavaTypePackageSerializationTest {

    @Test
    void packageSurvivesFieldBasedSerialization() throws Exception {
        // NullMarked's own package is marked with it, so the graph is cyclic
        JavaType.Package jspecify = new JavaType.Package("org.jspecify.annotations", null);
        JavaType.Class nullMarked = new JavaType.Class(null, 1L, "org.jspecify.annotations.NullMarked",
          JavaType.FullyQualified.Kind.Annotation, null, null, null, null, null, null, null).unsafeSetPackage(jspecify);
        jspecify.unsafeSet("org.jspecify.annotations", singletonList(new JavaType.Annotation(nullMarked, emptyList())));

        ObjectMapper mapper = ObjectMappers.propertyBasedMapper(null);
        mapper.setVisibility(mapper.getSerializationConfig().getDefaultVisibilityChecker()
          .withGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withIsGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withFieldVisibility(JsonAutoDetect.Visibility.ANY));

        JavaType.Class read = mapper.readValue(mapper.writeValueAsBytes(nullMarked), JavaType.Class.class);

        JavaType.Package pkg = read.getPackage();
        assertThat(pkg).isNotNull();
        assertThat(pkg.getFullyQualifiedName()).isEqualTo("org.jspecify.annotations");
        assertThat(((JavaType.Annotation) pkg.getAnnotations().get(0)).getType()).isSameAs(read);
    }
}
