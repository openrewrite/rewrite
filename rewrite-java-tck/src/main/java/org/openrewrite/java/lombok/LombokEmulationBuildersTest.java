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
package org.openrewrite.java.lombok;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.MinimumJava11;
import org.openrewrite.java.MinimumJava17;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombok;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombokWithConfig;

/**
 * {@code @Builder}, {@code @SuperBuilder}, {@code @Singular} and {@code @Jacksonized}: each test compiles its sources
 * once with Lombok and once with rewrite's emulation of it, and expects the same types.
 */
class LombokEmulationBuildersTest {

    @Test
    void staticallyImportedBuilderDefault() {
        assertEmulationMatchesLombok(
          """
            import static lombok.Builder.Default;
            @lombok.Builder
            class Point {
                @Default final int x = 1;
                Point origin() { return builder().x(0).build(); }
            }
            """
        );
    }

    @Test
    void builderRequiresMatchingConstructor() {
        assertEmulationMatchesLombok("@lombok.Builder class Point { int x; Point(String s) {} }");
    }

    @Test
    void accessorsOnAFieldWithoutAPrefixLeavesTheTypesPrefix() {
        assertEmulationMatchesLombok(
          """
            import lombok.AllArgsConstructor;
            import lombok.Builder;
            import lombok.experimental.Accessors;

            @Builder
            @AllArgsConstructor
            @Accessors(prefix = "f")
            class Person {
                @Accessors(chain = true)
                private String fName;
                private int fAge;
            }
            """,
          """
            class Use {
                Person use() {
                    return Person.builder().name("x").age(1).build();
                }
            }
            """
        );
    }

    @Test
    void builderOnConstructor() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            class Person {
                private final String name;
                private final int age;

                @Builder
                Person(String name, int age) throws Exception {
                    this.name = name;
                    this.age = age;
                }
            }
            """,
          """
            class Use {
                Person use() throws Exception {
                    Person.PersonBuilder b = Person.builder().name("x").age(1);
                    String s = b.toString();
                    return b.build();
                }
            }
            """
        );
    }

    @Test
    void builderOnStaticMethod() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.Builder;

            class Factory {
                @Builder(builderMethodName = "make", buildMethodName = "create", builderClassName = "Maker")
                static <T extends Comparable<T>> List<T> of(T first, T second) {
                    return null;
                }
            }
            """,
          """
            import java.util.List;

            class Use {
                List<String> use() {
                    return Factory.<String>make().first("a").second("b").create();
                }
            }
            """
        );
    }

    @Test
    void builderOnStaticMethodNamedForReturnType() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            class Point {
                final int x;
                final int y;

                private Point(int x, int y) {
                    this.x = x;
                    this.y = y;
                }

                @Builder(toBuilder = true, setterPrefix = "with")
                static Point of(int x, int y) {
                    return new Point(x, y);
                }

                @Builder(builderMethodName = "voidBuilder")
                static void log(String message) {
                }

                @Builder(builderMethodName = "intBuilder")
                static int sum(int a, int b) {
                    return a + b;
                }
            }
            """,
          """
            class Use {
                Point use() {
                    Point.log("x");
                    Point.voidBuilder().message("m").build();
                    int s = Point.intBuilder().a(1).b(2).build();
                    return Point.builder().withX(1).withY(2).build().toBuilder().withX(3).build();
                }
            }
            """
        );
    }

    @Test
    void builderOnInstanceMethod() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            class Greeter<T> {
                @Builder
                String greet(T who, String greeting) {
                    return greeting + who;
                }
            }
            """,
          """
            class Use {
                String use(Greeter<Integer> g) {
                    return g.builder().who(1).greeting("hi").build();
                }
            }
            """
        );
    }

    @Test
    void builderAccessAndOldStyle() {
        assertEmulationMatchesLombok(
          """
            import lombok.AccessLevel;
            import lombok.Builder;

            class Thing {
                @Builder(access = AccessLevel.PROTECTED)
                Thing(String name) {
                }

                static class Sub {
                    Thing make() {
                        return Thing.builder().name("x").build();
                    }
                }
            }
            """
        );
    }

    @Test
    void existingBuilderClassIsRespected() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            class Car {
                @Builder
                Car(String make, int wheels) {
                }

                public static class CarBuilder {
                    private int wheels = 4;

                    public CarBuilder make(String make, String model) {
                        return this;
                    }

                    public CarBuilder wheels(int wheels) {
                        this.wheels = wheels;
                        return this;
                    }

                    public String toString() {
                        return "car";
                    }
                }

                public static CarBuilder builder() {
                    return new CarBuilder();
                }
            }
            """,
          """
            class Use {
                Car use() {
                    return Car.builder().make("a", "b").wheels(3).build();
                }
            }
            """
        );
    }

    @Test
    void singularListsSetsAndMaps() {
        assertEmulationMatchesLombok(
          """
            import java.util.*;
            import lombok.Builder;
            import lombok.Singular;

            class Bag<T> {
                @Builder
                Bag(@Singular List<T> items,
                    @Singular Set<? extends Number> numbers,
                    @Singular("child") SortedSet<String> children,
                    @Singular Map<String, ? extends T> entries,
                    @Singular NavigableMap<Integer, String> indices,
                    @Singular Collection<String> buses,
                    @Singular Iterable<String> qualities,
                    @Singular(ignoreNullCollections = true) List<String> statuses,
                    @Singular("rawList") List rawList) {
                }
            }
            """,
          """
            import java.util.*;

            class Use {
                Bag<String> use(List<String> l) {
                    return Bag.<String>builder()
                      .item("a").items(l).clearItems()
                      .number(1).numbers(Arrays.asList(1, 2L)).clearNumbers()
                      .child("c").children(l).clearChildren()
                      .entry("k", "v").entries(new HashMap<String, String>()).clearEntries()
                      .index(1, "x").indices(new TreeMap<Integer, String>()).clearIndices()
                      .bus("b").buses(l).clearBuses()
                      .quality("q").qualities(l).clearQualities()
                      .status("s").statuses(null).clearStatuses()
                      .rawList(new Object()).rawList(l).clearRawList()
                      .build();
                }
            }
            """
        );
    }

    @Test
    void singularNotFluentAndPrefixed() {
        assertEmulationMatchesLombok(
          """
            import java.util.*;
            import lombok.Builder;
            import lombok.Singular;

            class Pets {
                @Builder(setterPrefix = "with")
                static Pets of(@Singular List<String> mice, @Singular Map<String, Integer> leaves, String name) {
                    return null;
                }
            }
            """,
          """
            import java.util.*;

            class Use {
                Pets use() {
                    return Pets.builder().withMouse("m").withMice(new ArrayList<String>()).clearMice()
                      .withLeaf("l", 1).withLeaves(new HashMap<String, Integer>()).clearLeaves()
                      .withName("n").build();
                }
            }
            """
        );
    }

    @Test
    void deprecatedParameterAndTolerate() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;
            import lombok.experimental.Tolerate;

            class Legacy {
                @Builder
                Legacy(@Deprecated String old, String fresh) {
                }

                static class LegacyBuilder {
                    @Tolerate
                    LegacyBuilder fresh(int i) {
                        return this;
                    }
                }
            }
            """,
          """
            class Use {
                Legacy use() {
                    return Legacy.builder().old("o").fresh("f").fresh(1).build();
                }
            }
            """
        );
    }

    @Test
    void builderOnNestedStaticClassWithAllArgsConstructor() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            class Outer<X> {
                @Builder
                static class Inner<T> {
                    private final T value;
                    private final String name;

                    Inner(T value, String name) {
                        this.value = value;
                        this.name = name;
                    }
                }
            }
            """,
          """
            class Use {
                Outer.Inner<Integer> use() {
                    return Outer.Inner.<Integer>builder().value(1).name("n").build();
                }
            }
            """
        );
    }

    @Test
    void builderOnClass() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.Builder;
            import lombok.Singular;

            @Builder(toBuilder = true)
            class Order<T> {
                private final String id;
                private int count;
                private static String ignored;
                @Singular private List<T> items;
                @Builder.ObtainVia(method = "note") private String note;

                String note() {
                    return note;
                }
            }
            """,
          """
            class Use {
                Order<String> use() {
                    Order<String> o = Order.<String>builder().id("1").count(2).item("a").note("n").build();
                    return o.toBuilder().clearItems().build();
                }
            }
            """
        );
    }

    @Test
    void builderOnUnsupportedTargets() {
        assertEmulationMatchesLombok(
          """
            @lombok.Builder
            enum BuilderOnEnum {
                A
            }
            class BuilderOuter {
                @lombok.Builder
                class Inner {
                    int x;
                }
            }
            class BuilderOnGenericConstructor {
                @lombok.Builder
                <T> BuilderOnGenericConstructor(T t) {
                }
            }
            class BuilderReturningTypeParameter {
                @lombok.Builder
                static <T> T make(T t) {
                    return t;
                }
            }
            """
        );
    }

    @Test
    void builderNamesLombokRejects() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            @lombok.Builder(builderMethodName = "1x")
            class BadBuilderMethodName {
                int x;
            }
            @lombok.Builder(buildMethodName = "")
            class EmptyBuildMethodName {
                int x;
            }
            @lombok.Builder(builderClassName = "class")
            class KeywordBuilderClassName {
                int x;
            }
            @Builder(builderClassName = "Builder")
            class BuilderNamedForAnnotation {
                int x;
            }
            @lombok.Builder(builderClassName = "Builder")
            class BuilderNamedForQualifiedAnnotation {
                int x;
            }
            @lombok.Builder(access = lombok.AccessLevel.NONE)
            class BuilderAccessNone {
                int x;
            }
            """
        );
    }

    @Test
    void toBuilderLombokRejects() {
        assertEmulationMatchesLombok(
          """
            class ToBuilderOfOtherType {
                @lombok.Builder(toBuilder = true)
                static String make(int x) {
                    return null;
                }
            }
            class ToBuilderOfArray {
                @lombok.Builder(toBuilder = true, builderClassName = "ArrayBuilder")
                static ToBuilderOfArray[] make(int x) {
                    return null;
                }
            }
            class ToBuilderOfVoid {
                @lombok.Builder(toBuilder = true, builderClassName = "VoidBuilder")
                static void make(int x) {
                }
            }
            class ToBuilderTypeParameter<A> {
                @lombok.Builder(toBuilder = true)
                static <T> ToBuilderTypeParameter<String> make(T x) {
                    return null;
                }
            }
            """
        );
    }

    @Test
    void existingBuilderClassesLombokRejects() {
        assertEmulationMatchesLombok(
          """
            @lombok.Builder
            class ExistingNonStatic {
                int x;
                class ExistingNonStaticBuilder {
                }
            }
            @lombok.Builder
            class ExistingWithGetter {
                int x;
                @lombok.Getter
                static class ExistingWithGetterBuilder {
                }
            }
            @lombok.Builder
            class ExistingWithMany {
                int x;
                @lombok.ToString @lombok.EqualsAndHashCode @lombok.experimental.FieldDefaults
                static class ExistingWithManyBuilder {
                }
            }
            @lombok.experimental.SuperBuilder
            class SuperExistingNotAbstract {
                int x;
                static class SuperExistingNotAbstractBuilder {
                }
            }
            """
        );
    }

    @Test
    void singularAndObtainViaLombokRejects() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;

            @lombok.Builder
            class CantSingularize {
                @lombok.Singular
                List<String> sheep;
            }
            @lombok.Builder
            class UnknownSingularType {
                @lombok.Singular
                String[] items;
            }
            @lombok.Builder
            class SingularAndDefault {
                @lombok.Singular @lombok.Builder.Default
                List<String> names = null;
            }
            @lombok.Builder
            class SingularWrittenByHand {
                @lombok.Singular
                List<String> names;
                static class SingularWrittenByHandBuilder {
                    void name(String name) {
                    }
                }
            }
            @lombok.Builder(toBuilder = true)
            class ObtainViaNeither {
                @lombok.Builder.ObtainVia
                int x;
            }
            @lombok.Builder(toBuilder = true)
            class ObtainViaStaticField {
                @lombok.Builder.ObtainVia(field = "y", isStatic = true)
                int x;
                int y;
            }
            @lombok.experimental.SuperBuilder
            class SuperSingularAndDefault {
                @lombok.Singular @lombok.Builder.Default
                List<String> names = null;
            }
            """
        );
    }

    @Test
    void builderDefault() {
        assertEmulationMatchesLombok(
          """
            import java.util.ArrayList;
            import java.util.List;
            import lombok.Builder;

            @Builder
            class Config {
                @Builder.Default private List<String> names = new ArrayList<>();
                @Builder.Default private int retries = 3;
                private String host;
            }
            """,
          """
            class Use {
                Config use() {
                    return Config.builder().names(null).retries(1).host("h").build();
                }
            }
            """
        );
    }

    @Test
    void builderClassNameFromConfigPatternAndCustomName() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            @Builder(builderClassName = "Maker", builderMethodName = "maker")
            class Widget {
                private String name;
            }
            """,
          """
            class Use {
                Widget use() {
                    Widget.Maker m = Widget.maker();
                    return m.name("n").build();
                }
            }
            """
        );
    }

    @Test
    void builderOnNestedClassAndEnum() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            enum Kind {
                A;

                @Builder
                static class Holder {
                    private Kind kind;
                }
            }
            """,
          """
            class Use {
                Kind.Holder use() {
                    return Kind.Holder.builder().kind(Kind.A).build();
                }
            }
            """
        );
    }

    @Test
    void builderWithAccessorsPrefixAndDeprecated() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.Builder;
            import lombok.Singular;
            import lombok.experimental.Accessors;

            @Builder
            @Accessors(prefix = "f")
            class Prefixed {
                private String fName;
                @Singular private List<String> fTags;
                @Deprecated private String fOld;
            }
            """,
          """
            class Use {
                Prefixed use() {
                    return Prefixed.builder().name("n").tag("t").old("o").build();
                }
            }
            """
        );
    }

    @Test
    void superBuilder() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.Singular;
            import lombok.experimental.SuperBuilder;

            @SuperBuilder(toBuilder = true)
            class Animal {
                private final String name;
                @Singular private List<String> tags;
            }
            """,
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder(toBuilder = true)
            class Dog extends Animal {
                private final int barks;
            }
            """,
          """
            class Use {
                Dog use() {
                    Dog d = Dog.builder().name("rex").tag("good").barks(3).build();
                    Animal a = Animal.builder().name("a").build();
                    return d.toBuilder().barks(4).build();
                }
            }
            """
        );
    }

    @Test
    void superBuilderGenericAndAbstract() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder(setterPrefix = "with")
            abstract class Shape<B> {
                private final B base;
                private C color;
            }
            """,
          """
            class C {
            }
            """,
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder(setterPrefix = "with", builderMethodName = "make")
            class Square extends Shape<Integer> {
                private final int side;
            }
            """,
          """
            class Use {
                Square use() {
                    return Square.make().withBase(1).withColor(new C()).withSide(2).build();
                }
            }
            """
        );
    }

    @Test
    void superBuilderNested() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.SuperBuilder;

            class Outer {
                @SuperBuilder
                static class Base<T> {
                    private T value;
                }

                @SuperBuilder
                static class Child extends Outer.Base<String> {
                    private int extra;
                }
            }
            """,
          """
            class Use {
                Outer.Child use() {
                    return Outer.Child.builder().value("v").extra(1).build();
                }
            }
            """
        );
    }

    /**
     * Stand-ins for the Jackson annotations {@code @Jacksonized} adds and copies, in Jackson 2's packages.
     */
    private static final String[] JACKSON2 = {
      """
        package com.fasterxml.jackson.databind.annotation;

        public @interface JsonDeserialize {
            Class<?> builder() default Void.class;
        }
        """,
      """
        package com.fasterxml.jackson.databind.annotation;

        public @interface JsonPOJOBuilder {
            String buildMethodName() default "build";
            String withPrefix() default "with";
        }
        """,
      """
        package com.fasterxml.jackson.annotation;

        public @interface JsonIgnoreProperties {
            boolean ignoreUnknown() default false;
        }
        """,
      """
        package com.fasterxml.jackson.annotation;

        public @interface JsonProperty {
            String value() default "";
        }
        """,
      """
        package com.fasterxml.jackson.annotation;

        public @interface JsonIgnore {
        }
        """
    };

    /**
     * The same in Jackson 3's packages, which keep Jackson 2's annotations package for the annotations.
     */
    private static final String[] JACKSON3 = {
      """
        package tools.jackson.databind.annotation;

        public @interface JsonDeserialize {
            Class<?> builder() default Void.class;
        }
        """,
      """
        package tools.jackson.databind.annotation;

        public @interface JsonPOJOBuilder {
            String buildMethodName() default "build";
            String withPrefix() default "with";
        }
        """
    };

    private static String[] withJackson(String[] jackson, String... sources) {
        String[] all = new String[jackson.length + sources.length];
        System.arraycopy(sources, 0, all, 0, sources.length);
        System.arraycopy(jackson, 0, all, sources.length, jackson.length);
        return all;
    }

    /**
     * Lombok's {@code @Jacksonized} adds {@code @JsonDeserialize(builder = ...)} to the class, and the class's
     * {@code @JsonIgnoreProperties} and {@code @JsonPOJOBuilder} to the builder.
     */
    @Test
    void jacksonizedBuilder() {
        String types = assertEmulationMatchesLombok(withJackson(JACKSON2,
          """
            import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
            import lombok.Builder;
            import lombok.extern.jackson.Jacksonized;

            import java.util.List;

            @Jacksonized
            @Builder(setterPrefix = "with", buildMethodName = "create")
            @JsonIgnoreProperties(ignoreUnknown = true)
            class Dto<T> {
                private String name;
                private List<T> items;
            }
            """,
          """
            class Use {
                Dto<String> use() {
                    return Dto.<String>builder().withName("n").create();
                }
            }
            """
        ));
        assertThat(types)
          .contains("@@com.fasterxml.jackson.databind.annotation.JsonDeserialize(")
          .contains("@@com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder(");
    }

    @Test
    void jacksonizedSuperBuilder() {
        assertEmulationMatchesLombok(withJackson(JACKSON2,
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder
            class Base {
                private String id;
            }
            """,
          """
            import lombok.experimental.SuperBuilder;
            import lombok.extern.jackson.Jacksonized;

            @Jacksonized
            @SuperBuilder
            class Child extends Base {
                private int size;
            }
            """,
          """
            class Use {
                Child use() {
                    return Child.builder().id("i").size(1).build();
                }
            }
            """
        ));
    }

    /**
     * The builder class the user wrote gets the annotations as one Lombok generates does.
     */
    @Test
    void jacksonizedOwnBuilderClass() {
        assertEmulationMatchesLombok(withJackson(JACKSON2,
          """
            import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
            import lombok.Builder;
            import lombok.extern.jackson.Jacksonized;

            @Jacksonized
            @Builder
            @JsonIgnoreProperties(ignoreUnknown = true)
            class Dto {
                private final String name;
                private final int count;

                static class DtoBuilder {
                    private int count = 1;

                    DtoBuilder twice() {
                        count *= 2;
                        return this;
                    }
                }
            }
            """,
          """
            class Use {
                Dto use() {
                    return Dto.builder().name("n").twice().build();
                }
            }
            """
        ));
    }

    /**
     * {@code @Jacksonized} on a static factory method's {@code @Builder}, which names the builder for the type it
     * returns.
     */
    @Test
    void jacksonizedBuilderOnMethod() {
        assertEmulationMatchesLombok(withJackson(JACKSON2,
          """
            import lombok.Builder;
            import lombok.extern.jackson.Jacksonized;

            class Point {
                private final int x;

                private Point(int x) {
                    this.x = x;
                }

                @Jacksonized
                @Builder
                static Point of(int x) {
                    return new Point(x);
                }
            }
            """,
          """
            class Use {
                Point use() {
                    return Point.builder().x(1).build();
                }
            }
            """
        ));
    }

    /**
     * {@code lombok.jacksonized.jacksonVersion} asks for Jackson 2's annotations, Jackson 3's or both, and
     * {@code lombok.builder.className} names the builder.
     */
    @Test
    void jacksonizedWithConfiguration() {
        assertEmulationMatchesLombokWithConfig("com.example",
          """
            lombok.jacksonized.jacksonVersion += 2
            lombok.jacksonized.jacksonVersion += 3
            lombok.builder.className = Make*
            """,
          withJackson(withJackson(JACKSON2, JACKSON3),
            """
              package com.example;

              import lombok.Builder;
              import lombok.experimental.Accessors;
              import lombok.Getter;
              import lombok.extern.jackson.Jacksonized;

              @Jacksonized
              @Builder
              @Accessors(fluent = true)
              @Getter
              public class Dto {
                  private final String name;
                  private final transient int hidden;
              }
              """,
            """
              package com.example;

              class Use {
                  String use() {
                      Dto.MakeDto b = Dto.builder();
                      return b.name("n").hidden(1).build().name();
                  }
              }
              """
          ));
    }

    /**
     * Only Jackson 3's, of which the sources declare none, so that javac reports what is missing, as with Lombok.
     * Javac 8 attributes nothing once it reported an error in a round of annotation processing, as it does with
     * Lombok, so this is compared from Java 11 on.
     */
    @MinimumJava11
    @Test
    void jacksonizedJackson3Missing() {
        assertEmulationMatchesLombokWithConfig("com.example",
          """
            lombok.jacksonized.jacksonVersion += 3
            """,
          """
            package com.example;

            import lombok.Builder;
            import lombok.extern.jackson.Jacksonized;

            @Jacksonized
            @Builder
            public class Dto {
                private final String name;
            }
            """
        );
    }

    /**
     * A final field with an initializer is left out of the builder and the constructor.
     */
    @Test
    void finalInitializedFieldIsNotBuilt() {
        String types = assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            @Builder
            class Constants {
                private final String constant = "c";
                private final String name;
            }
            """
        );
        assertThat(types)
          .contains("method name(name: java.lang.String) : Constants$ConstantsBuilder")
          .contains("method <constructor>(name: java.lang.String) : Constants")
          .doesNotContain("method constant(");
    }

    /**
     * With {@code @Value}, a {@code @Builder.Default} field is final with an initializer, and still built.
     */
    @Test
    void builderDefaultWithValueIsBuilt() {
        String types = assertEmulationMatchesLombok(
          """
            import lombok.Builder;
            import lombok.Value;

            @Value
            @Builder
            class Settings {
                @Builder.Default int retries = 3;
                String host;
            }
            """
        );
        assertThat(types)
          .contains("method retries(retries: int) : Settings$SettingsBuilder")
          .contains("method host(host: java.lang.String) : Settings$SettingsBuilder");
    }

    @MinimumJava17
    @Test
    void builderOnRecord() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.Builder;
            import lombok.Singular;

            @Builder(toBuilder = true)
            record Point<T>(int x, T y, @Singular List<String> labels) {
                static final int ORIGIN = 0;
            }
            """,
          """
            class Use {
                Point<String> use() {
                    return Point.<String>builder().x(1).y("y").label("l").build().toBuilder().x(2).build();
                }
            }
            """
        );
    }

    @MinimumJava17
    @Test
    void builderOnNestedRecord() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;

            class Holder {
                @Builder
                record Entry(String key, String value) {
                }
            }
            """,
          """
            class Use {
                Holder.Entry use() {
                    return Holder.Entry.builder().key("k").value("v").build();
                }
            }
            """
        );
    }

    @Test
    void builderWithValue() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.Builder;
            import lombok.Singular;
            import lombok.Value;

            @Value
            @Builder(toBuilder = true)
            class Money {
                long amount;
                String currency;
                @Singular List<String> notes;
            }
            """,
          """
            class Use {
                long use() {
                    Money m = Money.builder().amount(1).currency("EUR").note("n").build();
                    return m.toBuilder().amount(2).build().getAmount();
                }
            }
            """
        );
    }

    @Test
    void builderWithDataAndConstructors() {
        assertEmulationMatchesLombok(
          """
            import lombok.AllArgsConstructor;
            import lombok.Builder;
            import lombok.Data;
            import lombok.NoArgsConstructor;

            @Data
            @Builder
            @NoArgsConstructor
            @AllArgsConstructor
            class Account {
                private String owner;
                private int balance;
            }
            """,
          """
            class Use {
                Account use() {
                    Account a = new Account();
                    a.setOwner("o");
                    return Account.builder().owner(a.getOwner()).balance(1).build();
                }
            }
            """
        );
    }

    @Test
    void superBuilderWithValueAndDefault() {
        assertEmulationMatchesLombok(
          """
            import java.util.ArrayList;
            import java.util.List;
            import lombok.Builder;
            import lombok.Getter;
            import lombok.experimental.SuperBuilder;

            @Getter
            @SuperBuilder
            class Event {
                private final String id;
                @Builder.Default private List<String> tags = new ArrayList<>();
            }
            """,
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder
            class Click extends Event {
                private final int x;

                static Click of() {
                    return Click.builder().id("i").x(1).tags(null).build();
                }
            }
            """
        );
    }

    @Test
    void superBuilderWithExistingConstructorAndBuilderMethod() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder
            class Base {
                private final String name;

                protected Base(BaseBuilder<?, ?> b) {
                    this.name = b.name;
                }

                public static BaseBuilder<?, ?> builder() {
                    return new BaseBuilderImpl().name("default");
                }
            }
            """,
          """
            class Use {
                Base use() {
                    return Base.builder().name("n").build();
                }
            }
            """
        );
    }

    @Test
    void builderWithData() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;
            import lombok.Data;

            @Data
            @Builder
            class Item {
                private final String sku;
                private int quantity;
            }
            """,
          """
            class Use {
                int use() {
                    Item i = Item.builder().sku("s").quantity(1).build();
                    i.setQuantity(2);
                    return i.getQuantity();
                }
            }
            """
        );
    }

    @Test
    void superBuilderGenericHierarchyWithSingularsAndToBuilder() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import java.util.Map;
            import lombok.Getter;
            import lombok.Singular;
            import lombok.experimental.SuperBuilder;

            @Getter
            @SuperBuilder(toBuilder = true)
            class Node<V extends Comparable<V>> {
                private final V value;
                @Singular private List<Node<V>> children;
                @Singular("attribute") private Map<String, Object> attributes;
            }
            """,
          """
            import lombok.experimental.SuperBuilder;

            @SuperBuilder(toBuilder = true)
            class Leaf extends Node<String> {
                private final boolean terminal;
            }
            """,
          """
            class Use {
                String use() {
                    Leaf l = Leaf.builder().value("v").child(Node.<String>builder().value("c").build())
                      .attribute("k", 1).clearAttributes().terminal(true).build();
                    return l.toBuilder().value("w").build().getValue();
                }
            }
            """
        );
    }

    @Test
    void builderOnClassWithExplicitConstructorAndGenerics() {
        assertEmulationMatchesLombok(
          """
            import java.util.Map;
            import lombok.Builder;

            @Builder(toBuilder = true, setterPrefix = "set")
            class Pair<K extends Comparable<K>, V> {
                private final K key;
                private final Map<K, ? extends V> values;

                Pair(K key, Map<K, ? extends V> values) {
                    this.key = key;
                    this.values = values;
                }
            }
            """,
          """
            import java.util.HashMap;

            class Use {
                Pair<String, Integer> use() {
                    Pair<String, Integer> p = Pair.<String, Integer>builder().setKey("k").setValues(new HashMap<String, Integer>()).build();
                    return p.toBuilder().setKey("j").build();
                }
            }
            """
        );
    }

    /**
     * Lombok moves a {@code @Builder.Default} initializer into {@code $default$x()}, so the constructor @Value makes
     * sets the final field. The emulation moves it there for javac too, and back onto the field for rewrite's parser.
     */
    @Test
    void builderDefaultOnFinalFieldOfValue() {
        String emulatedDump = assertEmulationMatchesLombok(
          """
            import lombok.Builder;
            import lombok.Value;

            @Value
            @Builder
            class ValueWithDefault {
                @Builder.Default int x = 5;
                String y;

                static ValueWithDefault make() {
                    return ValueWithDefault.builder().x(1).y("y").build();
                }
            }
            """
        );
        assertThat(emulatedDump).contains("method <constructor>(x: int, y: java.lang.String) : ValueWithDefault ");
    }

    /**
     * With the initializer moved into {@code $default$x()}, a constructor of the user's own may assign the final field.
     */
    @Test
    void builderDefaultAssignedByOwnConstructor() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;
            import lombok.Value;

            import java.util.UUID;

            @Value
            @Builder
            class Text {
                @Builder.Default
                UUID id = UUID.randomUUID();
                String text;

                Text(UUID id, String text) {
                    this.id = id;
                    this.text = text;
                }
            }
            """,
          """
            class Use {
                Text use() {
                    return Text.builder().text("t").build();
                }
            }
            """
        );
    }

    /**
     * Handlers that run after the builder see the field without its initializer, as Lombok's do: {@code @With}
     * generates a wither for a final {@code @Builder.Default} field, and the constructors take it.
     */
    @Test
    void builderDefaultWithWither() {
        assertEmulationMatchesLombok(
          """
            import lombok.Builder;
            import lombok.Value;
            import lombok.With;

            import java.util.Collections;
            import java.util.Map;

            @Value
            @With
            @Builder
            class Pom {
                String name;
                @Builder.Default
                Map<String, String> properties = Collections.emptyMap();
                @Builder.Default
                int[] sizes = {1, 2};
            }
            """,
          """
            import java.util.Collections;

            class Use {
                Pom use() {
                    return Pom.builder().name("n").build().withProperties(Collections.singletonMap("a", "b"));
                }
            }
            """
        );
    }
}
