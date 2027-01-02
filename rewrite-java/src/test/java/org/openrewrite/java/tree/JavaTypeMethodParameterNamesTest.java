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
package org.openrewrite.java.tree;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.ConstructorDetector;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.Test;
import org.openrewrite.Issue;
import org.openrewrite.internal.ObjectMappers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Issue("https://github.com/openrewrite/rewrite/issues/3140")
class JavaTypeMethodParameterNamesTest {

    private static final JavaType.FullyQualified OWNER = JavaType.ShallowClass.build("com.example.Test");

    private static String freshArg(int index) {
        return new String(("arg" + index).toCharArray());
    }

    private static JavaType.Method methodWithArray(String... names) {
        return new JavaType.Method(null, 1L, OWNER, "m", JavaType.Primitive.Void,
          names, null, null, null, null, null);
    }

    private static JavaType.Method methodWithList(List<String> names) {
        return new JavaType.Method(null, 1L, OWNER, "m", JavaType.Primitive.Void,
          names, null, null, null, null, null);
    }

    @Test
    void standardParameterNamesShareListAndStringInstances() {
        for (int arity = 1; arity <= 16; arity++) {
            String[] arr1 = new String[arity];
            String[] arr2 = new String[arity];
            List<String> list = new ArrayList<>(arity);
            for (int i = 0; i < arity; i++) {
                arr1[i] = freshArg(i);
                arr2[i] = freshArg(i);
                list.add(freshArg(i));
            }

            JavaType.Method m1 = methodWithArray(arr1);
            JavaType.Method m2 = methodWithArray(arr2);
            JavaType.Method m3 = methodWithList(list);

            assertThat(m1.getParameterNames()).isSameAs(m2.getParameterNames());
            assertThat(m1.getParameterNames()).isSameAs(m3.getParameterNames());
            assertThat(m1.getParameterNames()).hasSize(arity);
            for (int i = 0; i < arity; i++) {
                String expected = "arg" + i;
                assertThat(m1.getParameterNames().get(i)).isEqualTo(expected);
                assertThat(m1.getParameterNames().get(i)).isSameAs(m2.getParameterNames().get(i));
                assertThat(m1.getParameterNames().get(i)).isSameAs(m3.getParameterNames().get(i));
                // Original fresh String instances were not retained
                assertThat(m1.getParameterNames().get(i)).isNotSameAs(arr1[i]);
            }
        }
    }

    @Test
    void standardParameterNamesBeyondPrecomputedArityStillDeduplicateElements() {
        int arity = 18;
        String[] arr1 = new String[arity];
        String[] arr2 = new String[arity];
        for (int i = 0; i < arity; i++) {
            arr1[i] = freshArg(i);
            arr2[i] = freshArg(i);
        }

        JavaType.Method m1 = methodWithArray(arr1);
        JavaType.Method m2 = methodWithArray(arr2);

        assertThat(m1.getParameterNames()).isEqualTo(m2.getParameterNames());
        for (int i = 0; i < 16; i++) {
            assertThat(m1.getParameterNames().get(i)).isSameAs(m2.getParameterNames().get(i));
            assertThat(m1.getParameterNames().get(i)).isNotSameAs(arr1[i]);
        }
        assertThat(m1.getParameterNames().get(16)).isEqualTo("arg16");
        assertThat(m1.getParameterNames().get(17)).isEqualTo("arg17");
    }

    @Test
    void zeroNullAndEmptyParameterNames() {
        JavaType.Method nullArray = new JavaType.Method(null, 1L, OWNER, "m", JavaType.Primitive.Void,
          (String[]) null, null, null, null, null, null);
        JavaType.Method emptyArray = methodWithArray();
        JavaType.Method nullList = methodWithList(null);
        JavaType.Method emptyListMethod = methodWithList(emptyList());

        assertThat(nullArray.getParameterNames()).isSameAs(emptyList());
        assertThat(emptyArray.getParameterNames()).isSameAs(emptyList());
        assertThat(nullList.getParameterNames()).isSameAs(emptyList());
        assertThat(emptyListMethod.getParameterNames()).isSameAs(emptyList());
    }

    @Test
    void customParameterNamesArePreservedUnchanged() {
        String[] custom = {"userId", "requestBody"};
        JavaType.Method m = methodWithArray(custom);

        assertThat(m.getParameterNames()).containsExactly("userId", "requestBody");
        assertThat(m.getParameterNames().get(0)).isSameAs(custom[0]);
        assertThat(m.getParameterNames().get(1)).isSameAs(custom[1]);
    }

    @Test
    void mixedStandardAndCustomParameterNamesDeduplicateStandardEntriesWithoutMutatingInput() {
        String fresh0 = freshArg(0);
        String fresh2 = freshArg(2);
        String[] input = {fresh0, "custom", fresh2};
        JavaType.Method m1 = methodWithArray(input);
        JavaType.Method m2 = methodWithList(Arrays.asList(freshArg(0), "custom", freshArg(2)));

        assertThat(m1.getParameterNames()).containsExactly("arg0", "custom", "arg2");
        assertThat(m1.getParameterNames().get(0)).isSameAs(m2.getParameterNames().get(0));
        assertThat(m1.getParameterNames().get(2)).isSameAs(m2.getParameterNames().get(2));
        assertThat(m1.getParameterNames().get(0)).isNotSameAs(fresh0);
        assertThat(m1.getParameterNames().get(2)).isNotSameAs(fresh2);
        // Caller-owned array was not mutated
        assertThat(input[0]).isSameAs(fresh0);
        assertThat(input[2]).isSameAs(fresh2);
    }

    @Test
    void nonStandardArgLookalikesAndNullElementsAreHandledSafely() {
        String leadingZero = new String("arg00".toCharArray());
        String negative = new String("arg-1".toCharArray());
        String bare = new String("arg".toCharArray());
        String nonDigit = new String("argX".toCharArray());
        String outOfRange = new String("arg99".toCharArray());

        JavaType.Method lookalikes = methodWithArray(leadingZero, negative, bare, nonDigit, outOfRange);
        assertThat(lookalikes.getParameterNames()).containsExactly("arg00", "arg-1", "arg", "argX", "arg99");
        assertThat(lookalikes.getParameterNames().get(0)).isSameAs(leadingZero);
        assertThat(lookalikes.getParameterNames().get(1)).isSameAs(negative);
        assertThat(lookalikes.getParameterNames().get(2)).isSameAs(bare);
        assertThat(lookalikes.getParameterNames().get(3)).isSameAs(nonDigit);
        assertThat(lookalikes.getParameterNames().get(4)).isSameAs(outOfRange);

        JavaType.Method withNull = methodWithArray(freshArg(0), null);
        assertThat(withNull.getParameterNames()).containsExactly("arg0", null);
    }

    @Test
    void sharedStandardParameterNameListIsUnmodifiable() {
        JavaType.Method m1 = methodWithArray(freshArg(0), freshArg(1));
        JavaType.Method m2 = methodWithArray(freshArg(0), freshArg(1));

        assertThatThrownBy(() -> m1.getParameterNames().set(0, "corrupted"))
          .isInstanceOf(UnsupportedOperationException.class);
        assertThat(m2.getParameterNames()).containsExactly("arg0", "arg1");
    }

    @Test
    void withParameterNamesAndUnsafeSetCanonicalize() {
        JavaType.Method base = methodWithArray("a");
        JavaType.Method standard = base.withParameterNames(Arrays.asList(freshArg(0), freshArg(1)));
        JavaType.Method other = methodWithArray(freshArg(0), freshArg(1));

        assertThat(standard.getParameterNames()).isSameAs(other.getParameterNames());
        // No-op withParameterNames returns same Method instance
        assertThat(standard.withParameterNames(Arrays.asList(freshArg(0), freshArg(1)))).isSameAs(standard);
        assertThat(standard.withParameterNames(emptyList()).getParameterNames()).isSameAs(emptyList());

        JavaType.Method viaUnsafeSet = new JavaType.Method();
        viaUnsafeSet.unsafeSet("m", 1L, OWNER, JavaType.Primitive.Void,
          new String[]{freshArg(0), freshArg(1)}, null, null, null, null, null);
        assertThat(viaUnsafeSet.getParameterNames()).isSameAs(other.getParameterNames());
    }

    @Test
    void equalityAndHashCodePreserved() {
        JavaType.Method m1 = new JavaType.Method(null, 1L, OWNER, "m", JavaType.Primitive.Void,
          new String[]{freshArg(0), freshArg(1)},
          new JavaType[]{JavaType.Primitive.Int, JavaType.Primitive.String},
          null, null, null, null);
        JavaType.Method m2 = new JavaType.Method(null, 1L, OWNER, "m", JavaType.Primitive.Void,
          Arrays.asList(freshArg(0), freshArg(1)),
          Arrays.asList(JavaType.Primitive.Int, JavaType.Primitive.String),
          null, null, null, null);

        assertThat(m1).isEqualTo(m2);
        assertThat(m1.getParameterNames()).isEqualTo(Arrays.asList("arg0", "arg1"));
        assertThat(m1.getParameterNames().hashCode()).isEqualTo(Arrays.asList("arg0", "arg1").hashCode());
    }

    @Test
    void jacksonRoundTripCanonicalizesStandardParameterNames() throws Exception {
        ObjectMapper fieldMapper = JsonMapper.builder()
          .constructorDetector(ConstructorDetector.USE_PROPERTIES_BASED)
          .configure(MapperFeature.PROPAGATE_TRANSIENT_MARKER, true)
          .build()
          .registerModule(new ParameterNamesModule())
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .setSerializationInclusion(JsonInclude.Include.NON_NULL);
        fieldMapper.setVisibility(fieldMapper.getSerializationConfig().getDefaultVisibilityChecker()
          .withCreatorVisibility(JsonAutoDetect.Visibility.PUBLIC_ONLY)
          .withGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withIsGetterVisibility(JsonAutoDetect.Visibility.NONE)
          .withFieldVisibility(JsonAutoDetect.Visibility.ANY));

        JavaType.Method original = methodWithArray(freshArg(0), freshArg(1), freshArg(2));
        String json = fieldMapper.writeValueAsString(original);
        assertThat(json).contains("\"parameterNames\":[\"arg0\",\"arg1\",\"arg2\"]");

        JavaType.Method restored1 = fieldMapper.readValue(json, JavaType.Method.class);
        JavaType.Method restored2 = fieldMapper.readValue(json, JavaType.Method.class);

        assertThat(restored1.getParameterNames()).isSameAs(original.getParameterNames());
        assertThat(restored2.getParameterNames()).isSameAs(original.getParameterNames());

        // Also verify property-based ObjectMapper round-trip
        ObjectMapper propMapper = ObjectMappers.propertyBasedMapper(null);
        JavaType.Method restoredProp = propMapper.readValue(json, JavaType.Method.class);
        assertThat(restoredProp.getParameterNames()).isSameAs(original.getParameterNames());

        // Custom names round-trip unchanged
        JavaType.Method custom = methodWithArray("foo", "bar");
        String customJson = fieldMapper.writeValueAsString(custom);
        JavaType.Method restoredCustom = fieldMapper.readValue(customJson, JavaType.Method.class);
        assertThat(restoredCustom.getParameterNames()).containsExactly("foo", "bar");
    }
}
