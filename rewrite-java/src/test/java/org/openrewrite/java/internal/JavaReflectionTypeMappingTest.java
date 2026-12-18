/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.java.internal;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaTypeGoat;
import org.openrewrite.java.JavaTypeMappingTest;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import static org.assertj.core.api.Assertions.assertThat;

@SuppressWarnings("ConstantConditions")
class JavaReflectionTypeMappingTest implements JavaTypeMappingTest {
    JavaReflectionTypeMapping typeMapping = new JavaReflectionTypeMapping(new JavaTypeCache());
    JavaType.Parameterized goat = TypeUtils.asParameterized(typeMapping.type(JavaTypeGoat.class));

    @Override
    public JavaType.Parameterized goatType() {
        return goat;
    }

    @Override
    public JavaType.FullyQualified classType(String fqn) {
        try {
            return TypeUtils.asFullyQualified(typeMapping.type(Class.forName(fqn)));
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    // Tests for enum supertypes are disabled in JavaReflection, because through reflection the supertype will be based on the byte code.
    // In byte code, the supertype of an `enum` instanceof Java.lang.Enum<E extends java.lang.Enum<E>>.
    // However, the Javac compiler will type attribute the generic type of `E`, which is more accurate.
    // I.E. From the Javac compiler, the JavaTypeGoat$EnumTypeA will have a supertype of `java.lang.Enum<org.openrewrite.java.JavaTypeGoat$EnumTypeA>`.
    @Disabled
    @Test
    @Override
    public void enumTypeA() {
    }

    @Disabled
    @Test
    @Override
    public void enumTypeB() {
    }

    @Test
    @Override
    // The JavaReflectionTypeMapping cannot include source retention annotations
    public void includeSourceRetentionAnnotations() {
        JavaType.Parameterized goat = goatType();
        assertThat(goat.getAnnotations()).satisfiesExactlyInAnyOrder(
          a -> assertThat(a.getClassName()).isEqualTo("AnnotationWithRuntimeRetention")
        );

        JavaType.Method clazzMethod = methodType("clazz");
        assertThat(clazzMethod.getAnnotations()).satisfiesExactlyInAnyOrder(
          a -> assertThat(a.getClassName()).isEqualTo("AnnotationWithRuntimeRetention")
        );
    }

    @Test
    void packageAnnotationsOfAClassFromAJar() {
        // junit-jupiter-api's package-info.class is annotated with JSpecify's @NullMarked
        JavaType.Package pkg = TypeUtils.asFullyQualified(typeMapping.type(Test.class)).getPackage();
        assertThat(pkg).isNotNull();
        assertThat(pkg.getFullyQualifiedName()).isEqualTo("org.junit.jupiter.api");
        assertThat(pkg.getAnnotations())
          .extracting(JavaType.FullyQualified::getFullyQualifiedName)
          .contains("org.jspecify.annotations.NullMarked");
        assertThat(TypeUtils.asFullyQualified(typeMapping.type(Disabled.class)).getPackage()).isSameAs(pkg);
    }

    @Test
    void noPackageWithoutPackageAnnotations() {
        assertThat(TypeUtils.asFullyQualified(typeMapping.type(java.util.ArrayList.class)).getPackage()).isNull();
    }

    @Test
    void syntheticEnumConstructorParametersAreExcluded() {
        JavaType.FullyQualified roundingMode = TypeUtils.asFullyQualified(typeMapping.type(java.math.RoundingMode.class));
        JavaType.Method constructor = null;
        for (JavaType.Method method : roundingMode.getMethods()) {
            if (method.isConstructor()) {
                constructor = method;
                break;
            }
        }
        assertThat(constructor).isNotNull();
        // An enum constructor carries synthetic name/ordinal parameters in the byte
        // code. They are excluded from parameterTypes, so they must also be excluded
        // from parameterNames -- otherwise the names list has null holes for the
        // synthetic slots and a different length than the types list.
        assertThat(constructor.getParameterNames()).doesNotContainNull();
        assertThat(constructor.getParameterNames()).hasSameSizeAs(constructor.getParameterTypes());
    }


    @Test
    void varargsMethod() {
        // Reflection gives a varargs method the modifier bit a field uses for transient.
        JavaType.Method format = classType("java.lang.String").getMethods().stream()
          .filter(m -> "format".equals(m.getName()) && m.getParameterTypes().size() == 2)
          .findFirst().orElseThrow();
        assertThat(format.getFlags()).contains(Flag.Varargs).doesNotContain(Flag.Transient);

        JavaType.Method length = classType("java.lang.String").getMethods().stream()
          .filter(m -> "length".equals(m.getName()))
          .findFirst().orElseThrow();
        assertThat(length.getFlags()).doesNotContain(Flag.Varargs);
    }
}
