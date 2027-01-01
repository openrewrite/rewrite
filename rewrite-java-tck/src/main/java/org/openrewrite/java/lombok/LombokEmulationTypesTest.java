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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.MinimumJava17;


import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombok;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombokWithConfig;

/**
 * The emulation of Lombok's type-level annotations: {@code @XArgsConstructor}, {@code @Data}, {@code @Value},
 * {@code @FieldDefaults}, {@code @ToString}, {@code @EqualsAndHashCode}, the logger annotations,
 * {@code @UtilityClass} and {@code @StandardException}. Many cases come from Lombok's own
 * {@code test/transform/resource/before}.
 */
class LombokEmulationTypesTest {

    /**
     * Asserts with a {@code lombok.config} in the directory of the package {@code pkg}, which the sources declare.
     */
    static void withConfig(String pkg, String config, String... sources) {
        assertEmulationMatchesLombokWithConfig(pkg, config, sources);
    }

    private static final String ANNOTATION_A = """
      package onx;
      public @interface A {
      }
      """;
    private static final String ANNOTATION_B = """
      package onx;
      public @interface B {
          String value() default "";
      }
      """;

    @Nested
    class Constructors {

        @Test
        void onConstructor() {
            assertEmulationMatchesLombok(
              ANNOTATION_A,
              ANNOTATION_B,
              """
                package onx;

                import lombok.AllArgsConstructor;
                import lombok.NoArgsConstructor;
                import lombok.RequiredArgsConstructor;

                @NoArgsConstructor(onConstructor_ = @A)
                @RequiredArgsConstructor(onConstructor = @__({@A, @B("r")}), staticName = "of")
                @AllArgsConstructor(onConstructor_ = {@B, @A})
                class OnConstructor {
                    final String name;
                    int count;
                    long size;

                    OnConstructor(String name, int count) {
                        this.name = name;
                    }
                }
                """,
              """
                package onx;

                import lombok.AllArgsConstructor;

                @AllArgsConstructor(onConstructor = @__(@A), access = lombok.AccessLevel.NONE)
                class NoneOnConstructor {
                    String name;
                }
                """,
              """
                package onx;

                class UseOnConstructor {
                    void use() {
                        OnConstructor.of("n");
                        new OnConstructor("n", 1, 2L);
                    }
                }
                """
            );
        }

        @Test
        void onConstructorWithConstructorProperties() {
            withConfig("onx", "config.stopBubbling = true\nlombok.anyConstructor.addConstructorProperties = true\n",
              ANNOTATION_A,
              """
                package onx;

                @lombok.AllArgsConstructor(onConstructor_ = @A)
                class WithProperties {
                    String name;
                    int count;
                }
                """
            );
        }

        @Test
        void constructorsOnUnsupportedTypes() {
            assertEmulationMatchesLombok(
              ANNOTATION_A,
              """
                package onx;

                @lombok.NoArgsConstructor
                @lombok.RequiredArgsConstructor(onConstructor_ = @A)
                @lombok.AllArgsConstructor
                interface NoConstructors {
                }
                """,
              """
                package onx;

                @lombok.AllArgsConstructor
                @interface NoConstructorsEither {
                }
                """
            );
        }

        @Test
        void malformedOnConstructor() {
            assertEmulationMatchesLombok(
              ANNOTATION_A,
              """
                package onx;

                @lombok.NoArgsConstructor(onConstructor = @A)
                @lombok.AllArgsConstructor(onConstructor = @__(other = @A))
                class Malformed {
                    String name;
                }
                """
            );
        }

        @Test
        void requiredAllAndNoArgs() {
            assertEmulationMatchesLombok(
              """
                @lombok.RequiredArgsConstructor class RequiredArgsConstructor1 {
                    final int x;
                    String name;
                }
                @lombok.RequiredArgsConstructor(access=lombok.AccessLevel.PROTECTED) class RequiredArgsConstructorAccess {
                    final int x;
                    String name;
                }
                @lombok.RequiredArgsConstructor(staticName="staticname") class RequiredArgsConstructorStaticName {
                    final int x;
                    String name;
                }
                @lombok.AllArgsConstructor class AllArgsConstructor1 {
                    final int x;
                    String name;
                }
                @lombok.NoArgsConstructor class NoArgsConstructor1 {
                    int x;
                    String name;
                }
                @lombok.AllArgsConstructor(access=lombok.AccessLevel.PACKAGE) class AllArgsConstructorPackageAccess {
                    final String x;
                }
                @lombok.NoArgsConstructor(force = true) class NoArgsConstructor2 {
                    final int x;
                    final double y;
                    final char c;
                    final boolean b;
                    final float f;
                    final String s;
                    byte z;
                }
                """,
              """
                class Use {
                    void use() {
                        new RequiredArgsConstructor1(1);
                        new RequiredArgsConstructorAccess(1);
                        RequiredArgsConstructorStaticName.staticname(1);
                        new AllArgsConstructor1(1, "a");
                        new NoArgsConstructor1();
                        new AllArgsConstructorPackageAccess("x");
                        new NoArgsConstructor2();
                    }
                }
                """
            );
        }

        @Test
        void staticNameWithGenerics() {
            assertEmulationMatchesLombok(
              """
                import java.util.List;

                @lombok.RequiredArgsConstructor(staticName="of") class Gen<T extends Number & Comparable<T>, U> {
                    final T x;
                    final Class<T> type;
                    final List<? extends U> us;
                    String name;
                }
                @lombok.AllArgsConstructor(staticName="of", access=lombok.AccessLevel.PROTECTED) class Gen2<T> {
                    T t;
                }
                """,
              """
                import java.util.Collections;

                class Use {
                    Object use() {
                        Gen<Integer, String> g = Gen.of(1, Integer.class, Collections.<String>emptyList());
                        return Gen2.of("x");
                    }
                }
                """
            );
        }

        @Test
        void nonNullStaticDollarAndInitializedFields() {
            assertEmulationMatchesLombok(
              """
                import lombok.NonNull;
                import lombok.RequiredArgsConstructor;
                import lombok.AllArgsConstructor;

                @RequiredArgsConstructor
                @AllArgsConstructor
                class Fields {
                    static final String CONSTANT = "c";
                    static int counter;
                    final int $hidden = 1;
                    int $hidden2;
                    final String initialized = "x";
                    @NonNull String nonNull;
                    @NonNull String nonNullInitialized = "y";
                    @javax.annotation.Nonnull String notInTheList;
                    final long required;
                    String optional;
                }
                """,
              """
                class Use {
                    void use() {
                        new Fields("a", "b", 2L);
                        new Fields("a", "b", null, 2L, "c");
                    }
                }
                """,
              """
                package javax.annotation;
                public @interface Nonnull {
                }
                """
            );
        }

        @Test
        void enumConstructorIsPrivate() {
            assertEmulationMatchesLombok(
              """
                @lombok.RequiredArgsConstructor
                enum Planet {
                    MERCURY(1.0), VENUS(2.0);
                    private final double mass;
                }
                @lombok.AllArgsConstructor(access = lombok.AccessLevel.PUBLIC)
                enum Color {
                    RED("r");
                    final String code;
                }
                """,
              """
                class Use {
                    Object use() {
                        return Planet.VENUS;
                    }
                }
                """
            );
        }

        @Test
        void nestedInnerAndAnonymous() {
            assertEmulationMatchesLombok(
              """
                import lombok.AllArgsConstructor;
                import lombok.NoArgsConstructor;
                import lombok.NonNull;
                import lombok.RequiredArgsConstructor;

                public class Outer<A> {
                    @AllArgsConstructor(staticName = "of")
                    static class StaticNested<B> {
                        B b;
                    }

                    @RequiredArgsConstructor
                    class Inner {
                        final A a;
                    }

                    Object annonymous = new Object() {
                        @AllArgsConstructor
                        @RequiredArgsConstructor
                        @NoArgsConstructor
                        class Inner {
                            private String string;
                            @NonNull
                            private String string2;
                        }
                    };

                    void local() {
                        @AllArgsConstructor
                        class Local {
                            int x;
                        }
                        new Local(1);
                    }
                }
                """,
              """
                class Use {
                    Object use(Outer<String> o) {
                        o.new Inner("a");
                        return Outer.StaticNested.of(1);
                    }
                }
                """
            );
        }

        @Test
        void accessorsPrefixNamesParameters() {
            assertEmulationMatchesLombok(
              """
                @lombok.AllArgsConstructor @lombok.experimental.Accessors(prefix={"p", "_"}) class ConstructorsWithAccessors {
                    int plower;
                    int pUpper;
                    int _huh;
                    int __huh2;
                }

                @lombok.AllArgsConstructor @lombok.experimental.Accessors(prefix={"p", "_"}) class ConstructorsWithAccessorsNonNull {
                    @lombok.NonNull Integer plower;
                    @lombok.NonNull Integer pUpper;
                    @lombok.NonNull Integer _huh;
                    @lombok.NonNull final Integer __huh2;
                }

                @lombok.experimental.Accessors(prefix = "m")
                class Outer {
                    @lombok.RequiredArgsConstructor
                    static class Inner {
                        final int mValue;
                        @lombok.experimental.Accessors(prefix = "f") final int fOther;
                    }
                }
                """,
              """
                class Use {
                    void use() {
                        new ConstructorsWithAccessors(1, 2, 3, 4);
                        new Outer.Inner(1, 2);
                    }
                }
                """
            );
        }

        @Test
        void userConstructorDoesNotSuppressExplicitAnnotation() {
            assertEmulationMatchesLombok(
              """
                import lombok.NoArgsConstructor;
                import lombok.AllArgsConstructor;

                @NoArgsConstructor
                @AllArgsConstructor
                class Person {
                    String name;
                    Person(String name, int unused) {
                        this.name = name;
                    }
                }
                """,
              """
                class Use {
                    void use() {
                        new Person();
                        new Person("a");
                        new Person("a", 1);
                    }
                }
                """
            );
        }

                @Test
        void builderDefaultFieldsWithoutBuilder() {
            assertEmulationMatchesLombok(
              """
                import lombok.Builder;

                @lombok.NoArgsConstructor
                @lombok.AllArgsConstructor
                class ConstructorsWithBuilderDefaults {
                    @Builder.Default private final int x = 5;
                    private final int y;
                }
                """
            );
        }

                @Test
        void noArgsConstructorWithUninitializedFinalField() {
            assertEmulationMatchesLombok(
              """
                @lombok.NoArgsConstructor
                class Broken {
                    final String name;
                }
                """
            );
        }

        @Test
        void accessNone() {
            assertEmulationMatchesLombok(
              """
                @lombok.NoArgsConstructor(access = lombok.AccessLevel.NONE)
                @lombok.AllArgsConstructor
                class NoNoArgs {
                    int x;
                }
                """,
              """
                class Use {
                    Object use() {
                        return new NoNoArgs(1);
                    }
                }
                """
            );
        }

        @Test
        void addConstructorPropertiesFromConfig() {
            withConfig("lombokemu.ctorprops", "config.stopBubbling = true\nlombok.anyConstructor.addConstructorProperties = true\n",
                """
                  package lombokemu.ctorprops;

                  @lombok.AllArgsConstructor
                  @lombok.NoArgsConstructor
                  class Point {
                      int x;
                      int y;
                  }
                  """,
                """
                  package lombokemu.ctorprops;

                  class Use {
                      Object use() {
                          return new Point(1, 2);
                      }
                  }
                  """
            );
        }

        @Test
        void accessorsPrefixFromConfig() {
            withConfig("lombokemu.prefix", "config.stopBubbling = true\nlombok.accessors.prefix += m_\n",
                """
                  package lombokemu.prefix;

                  @lombok.AllArgsConstructor
                  class Point {
                      int m_x;
                      int y;
                  }
                  """
            );
        }

        @Test
        void staticConstructorWithNullAnnotations() {
            withConfig("lombokemu.nullannos", "config.stopBubbling = true\nlombok.addNullAnnotations = javax\n",
                """
                  package lombokemu.nullannos;

                  @lombok.AllArgsConstructor(staticName = "of")
                  @lombok.ToString
                  @lombok.EqualsAndHashCode
                  class Point {
                      int x;
                  }
                  """,
                """
                  package javax.annotation;
                  public @interface Nonnull {
                  }
                  """,
                """
                  package javax.annotation;
                  public @interface Nullable {
                  }
                  """
            );
        }

        @MinimumJava17
        @Test
        void notOnRecords() {
            assertEmulationMatchesLombok(
              """
                record Point(int x, int y) {
                    @lombok.AllArgsConstructor
                    static class Inner {
                        int z;
                    }
                }
                """,
              """
                class Use {
                    Object use() {
                        return new Point.Inner(1);
                    }
                }
                """
            );
        }
    }

    @Nested
    class FieldDefaults {

        @Test
        void levelAndMakeFinal() {
            assertEmulationMatchesLombok(
              """
                import lombok.AccessLevel;
                import lombok.experimental.FieldDefaults;
                import lombok.experimental.NonFinal;
                import lombok.experimental.PackagePrivate;

                @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
                class FieldDefaults1 {
                    static int STATIC = 3;
                    int x;
                    @NonFinal int y;
                    @PackagePrivate int z;
                    public int w;
                    FieldDefaults1(int x, int y, int z, int w) {
                        this.x = x;
                        this.z = z;
                        this.w = w;
                    }
                }

                @FieldDefaults(level = AccessLevel.PROTECTED)
                class FieldDefaults2 {
                    int x;
                    @PackagePrivate int y;
                    private int z;
                    int $dollar;
                }

                @FieldDefaults(makeFinal = true)
                enum FieldDefaults3 {
                    A(1);
                    int value;
                    FieldDefaults3(int value) {
                        this.value = value;
                    }
                }
                """,
              """
                class Use {
                    int use(FieldDefaults2 f) {
                        return f.x;
                    }
                }
                """
            );
        }

        @Test
        void fieldDefaultsErrors() {
            assertEmulationMatchesLombok(
              """
                @lombok.experimental.FieldDefaults
                class DoesNothing {
                    int x;
                }
                @lombok.experimental.FieldDefaults(level = lombok.AccessLevel.NONE)
                class LevelNone {
                    int x;
                }
                @lombok.experimental.FieldDefaults(makeFinal = true)
                interface FieldDefaultsOnInterface {
                }
                """
            );
        }

        @Test
        void fieldDefaultsWithRequiredArgsConstructor() {
            assertEmulationMatchesLombok(
              """
                @lombok.experimental.FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
                @lombok.RequiredArgsConstructor
                class Person {
                    String name;
                    int age;
                    @lombok.experimental.NonFinal String nickname;
                }
                """,
              """
                class Use {
                    Object use() {
                        return new Person("a", 1);
                    }
                }
                """
            );
        }

        @Test
        void viaConfig() {
            withConfig("lombokemu.fielddefaults",
              "config.stopBubbling = true\nlombok.fieldDefaults.defaultPrivate = true\nlombok.fieldDefaults.defaultFinal = true\n",
                  """
                    package lombokemu.fielddefaults;

                    @lombok.RequiredArgsConstructor
                    class FieldDefaultsViaConfig {
                        int x;
                        @lombok.experimental.PackagePrivate int y;
                        @lombok.experimental.NonFinal int z;
                    }

                    class NoLombokAtAll {
                        int a = 1;
                        static class Nested {
                            String b = "b";
                        }
                    }

                    interface NotAnInterface {
                        int C = 1;
                    }

                    @lombok.experimental.FieldDefaults(level = lombok.AccessLevel.PROTECTED)
                    class Overridden {
                        int d = 1;
                    }
                    """,
                  """
                    package lombokemu.fielddefaults;

                    class Use {
                        Object use() {
                            return new FieldDefaultsViaConfig(1, 2);
                        }
                    }
                    """
                );
        }

        @Test
        void withUtilityClass() {
            assertEmulationMatchesLombok(
              """
                @lombok.experimental.UtilityClass
                @lombok.experimental.FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
                class Util {
                    int counter = 0;
                    int next() {
                        return counter;
                    }
                }
                """
            );
        }
    }

    @Nested
    class ToStringAndEquals {

        @Test
        void toStringPlainEnumAndInner() {
            assertEmulationMatchesLombok(
              """
                import lombok.ToString;

                @ToString class ToString1 {
                    final int x;
                    String name;
                    ToString1(int x) { this.x = x; }
                }
                @ToString(includeFieldNames = false, callSuper = true, doNotUseGetters = true) class ToString2 extends ToString1 {
                    ToString2() { super(1); }
                    @ToString.Exclude int y;
                    @ToString.Include int computed() { return 1; }
                }
                @ToString enum ToStringEnum {
                    A, B;
                    int x;
                }
                class ToStringOuter {
                    @ToString class Inner<T> { T t; }
                    @ToString static class Nested {}
                }
                @ToString class Existing {
                    @Override public String toString() { return ""; }
                }
                """,
              """
                class Use {
                    String use(ToString2 t, ToStringOuter.Nested n, Existing e) {
                        return t.toString() + n.toString() + ToStringEnum.A.toString() + e.toString();
                    }
                }
                """
            );
        }

        @Test
        void equalsAndHashCode() {
            assertEmulationMatchesLombok(
              """
                import lombok.EqualsAndHashCode;

                @EqualsAndHashCode class EqualsAndHashCode1 {
                    int x;
                    boolean[] y;
                    Object[] z;
                    String a;
                    @EqualsAndHashCode.Exclude String b;
                }
                @EqualsAndHashCode final class FinalClass {
                    int x;
                }
                @EqualsAndHashCode(callSuper = true) final class FinalSubclass extends EqualsAndHashCode1 {
                    int x;
                }
                @EqualsAndHashCode(callSuper = false) class Subclass extends EqualsAndHashCode1 {
                    @EqualsAndHashCode.Include int computed() { return 1; }
                }
                @EqualsAndHashCode(cacheStrategy = EqualsAndHashCode.CacheStrategy.LAZY) final class Cached {
                    int x;
                }
                @EqualsAndHashCode class ExistingCanEqual {
                    protected boolean canEqual(Object other) { return true; }
                }
                @EqualsAndHashCode class ExistingEquals {
                    @Override public boolean equals(Object o) { return false; }
                }
                @EqualsAndHashCode class ExistingHashCode {
                    @Override public int hashCode() { return 1; }
                }
                """,
              """
                class Use {
                    Object use(Subclass s, FinalSubclass f, Cached c, ExistingEquals e) {
                        return s.equals(f) + "" + c.hashCode() + e.hashCode();
                    }
                }
                """
            );
        }

        @Test
        void equalsAndHashCodeWithGenericsOnInners() {
            assertEmulationMatchesLombok(
              """
                public class EqualsAndHashCodeWithGenericsOnInners<A> {
                    @lombok.EqualsAndHashCode class Inner<B> {
                        int x;
                    }
                }
                """,
              """
                interface EqualsAndHashCodeWithGenericsOnInnersInInterfaces<A> {
                    @lombok.EqualsAndHashCode class Inner<B> {
                        int x;
                    }
                }
                """
            );
        }

        @Test
        void equalsAndHashCodeOnParam() {
            withConfig("onx", "config.stopBubbling = true\nlombok.addNullAnnotations = custom:onx.NonNull:onx.Nullable\n",
              ANNOTATION_A,
              ANNOTATION_B,
              """
                package onx;
                public @interface NonNull {
                }
                """,
              """
                package onx;
                public @interface Nullable {
                }
                """,
              """
                package onx;

                import lombok.EqualsAndHashCode;

                @EqualsAndHashCode(onParam_ = @A)
                class Raw {
                    int x;
                }

                @EqualsAndHashCode(onParam = @__({@A, @B("b")}))
                final class Dummy {
                    int x;
                }

                @EqualsAndHashCode(onParam_ = @A, callSuper = true)
                class Sub extends Raw {
                    int y;
                }
                """,
              """
                package onx;

                class UseEquals {
                    boolean use(Raw r, Dummy d, Sub s) {
                        return r.equals(d) && d.equals(s) && s.equals(r);
                    }
                }
                """
            );
        }

        @Test
        void toStringAndEqualsOnUnsupportedTypes() {
            assertEmulationMatchesLombok(
              ANNOTATION_A,
              """
                package onx;

                @lombok.ToString
                @lombok.EqualsAndHashCode(onParam_ = @A)
                interface Shape {
                }
                """,
              """
                package onx;

                @lombok.EqualsAndHashCode
                enum Color {
                    RED
                }
                """
            );
        }

        @Test
        void includeAndExcludeLombokRejects() {
            // Lombok 1.18.48 also rejects old-style exclude or of beside @Include or @Exclude, then fails with a
            // NullPointerException, whose message names the temporary directory, so that is left out here
            assertEmulationMatchesLombok(
              """
                @lombok.ToString
                class BothMarks {
                    @lombok.ToString.Include @lombok.ToString.Exclude
                    int x;
                }
                @lombok.EqualsAndHashCode
                class IncludedMethodWithArguments {
                    int x;
                    @lombok.EqualsAndHashCode.Include
                    int compute(int y) {
                        return y;
                    }
                }
                @lombok.Data
                class DataWithBothMarks {
                    @lombok.EqualsAndHashCode.Include @lombok.EqualsAndHashCode.Exclude
                    int x;
                }
                """
            );
        }

        @Test
        void equalsAndHashCodeCallSuperOnObjectIsAnError() {
            String dump = assertEmulationMatchesLombok(
              """
                @lombok.EqualsAndHashCode(callSuper = true)
                class Pointless {
                    int x;
                }
                """
            );
            assertThat(dump).doesNotContain("method equals").doesNotContain("method hashCode");
        }

        @Test
        void checkerFrameworkAndCheckReturnValueFromConfig() {
            withConfig("lombokemu.checker", "config.stopBubbling = true\ncheckerframework = true\nlombok.checkReturnValueAnnotation += lombok\n",
                """
                  package lombokemu.checker;

                  @lombok.ToString
                  @lombok.EqualsAndHashCode
                  @lombok.RequiredArgsConstructor(staticName = "of")
                  class Point<T> {
                      final T x;
                  }
                  """,
                """
                  package org.checkerframework.dataflow.qual;
                  public @interface SideEffectFree {
                  }
                  """,
                """
                  package org.checkerframework.dataflow.qual;
                  public @interface Pure {
                  }
                  """,
                """
                  package org.checkerframework.common.aliasing.qual;
                  @java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE_USE, java.lang.annotation.ElementType.TYPE_PARAMETER})
                  public @interface Unique {
                  }
                  """
            );
        }
    }

    @Nested
    class Loggers {

        @Test
        void julLogger() {
            assertEmulationMatchesLombok(
              """
                import lombok.extern.java.Log;

                @Log
                class LoggerJul {
                    void go() {
                        log.info("x");
                    }
                }
                @Log(topic = "DifferentName")
                class LoggerJulWithDifferentName {
                }
                @Log(access = lombok.AccessLevel.PUBLIC)
                class LoggerJulPublic {
                }
                @lombok.extern.java.Log
                enum LoggerJulEnum {
                    A;
                    void go() {
                        log.fine("y");
                    }
                }
                class Outer {
                    @Log
                    static class Nested {
                    }
                }
                @Log
                class AlreadyExists {
                    int log;
                }
                """,
              """
                class Use {
                    Object use() {
                        return LoggerJulPublic.log;
                    }
                }
                """
            );
        }

        @Test
        void loggersWhoseLibrariesAreMissing() {
            assertEmulationMatchesLombok(
              """
                @lombok.extern.apachecommons.CommonsLog class LoggerCommons {}
                @lombok.extern.log4j.Log4j class LoggerLog4j {}
                @lombok.extern.log4j.Log4j2(topic = "t") class LoggerLog4j2 {}
                @lombok.extern.slf4j.Slf4j class LoggerSlf4j {}
                @lombok.extern.slf4j.XSlf4j class LoggerXSlf4j {}
                @lombok.extern.jbosslog.JBossLog class LoggerJBossLog {}
                @lombok.extern.flogger.Flogger class LoggerFlogger {}
                """,
              """
                package org.apache.commons.logging;
                public interface Log {}
                """,
              """
                package org.apache.commons.logging;
                public class LogFactory {
                    public static Log getLog(Class<?> c) { return null; }
                    public static Log getLog(String s) { return null; }
                }
                """,
              """
                package org.apache.log4j;
                public class Logger {
                    public static Logger getLogger(Class<?> c) { return null; }
                    public static Logger getLogger(String s) { return null; }
                }
                """,
              """
                package org.apache.logging.log4j;
                public interface Logger {}
                """,
              """
                package org.apache.logging.log4j;
                public class LogManager {
                    public static Logger getLogger(Class<?> c) { return null; }
                    public static Logger getLogger(String s) { return null; }
                }
                """,
              """
                package org.slf4j;
                public interface Logger {}
                """,
              """
                package org.slf4j;
                public class LoggerFactory {
                    public static Logger getLogger(Class<?> c) { return null; }
                    public static Logger getLogger(String s) { return null; }
                }
                """,
              """
                package org.slf4j.ext;
                public class XLogger {}
                """,
              """
                package org.slf4j.ext;
                public class XLoggerFactory {
                    public static XLogger getXLogger(Class<?> c) { return null; }
                    public static XLogger getXLogger(String s) { return null; }
                }
                """,
              """
                package org.jboss.logging;
                public class Logger {
                    public static Logger getLogger(Class<?> c) { return null; }
                    public static Logger getLogger(String s) { return null; }
                }
                """,
              """
                package com.google.common.flogger;
                public class FluentLogger {
                    public static FluentLogger forEnclosingClass() { return null; }
                }
                """
            );
        }

        @Test
        void loggerConfig() {
            withConfig("lombokemu.logconfig", "config.stopBubbling = true\nlombok.log.fieldName = LOGGER\nlombok.log.fieldIsStatic = false\n",
                """
                  package lombokemu.logconfig;

                  @lombok.extern.java.Log
                  class LoggerWithConfig {
                      void go() {
                          LOGGER.info("x");
                      }
                      class Inner {
                      }
                  }
                  """
            );
        }

        @Test
        void customLog() {
            withConfig("lombokemu.customlog",
              "config.stopBubbling = true\nlombok.log.custom.declaration = java.util.logging.Logger java.util.logging.Logger.getLogger(NAME)(TOPIC,NULL)\n",
                  """
                    package lombokemu.customlog;

                    @lombok.CustomLog
                    class LoggerCustom {
                        void go() {
                            log.info("x");
                        }
                    }
                    @lombok.CustomLog(topic = "t", access = lombok.AccessLevel.PROTECTED)
                    class LoggerCustomTopic {
                    }
                    """
                );
        }

        @Test
        void loggerErrors() {
            assertEmulationMatchesLombok(
              """
                @lombok.extern.java.Log
                interface LogOnInterface {
                }
                class LogOuter {
                    @lombok.extern.java.Log
                    class Inner {
                    }
                }
                @lombok.CustomLog
                class CustomLogNotConfigured {
                }
                """
            );
        }

        @Test
        void customLogRequiresTopic() {
            withConfig("lombokemu.customlogrequirestopic",
              "config.stopBubbling = true\nlombok.log.custom.declaration = java.util.logging.Logger java.util.logging.Logger.getLogger(TOPIC)\n",
              """
                package lombokemu.customlogrequirestopic;

                @lombok.CustomLog
                class NeedsTopic {
                }
                """
            );
        }

        @Test
        void customLogDoesNotAllowTopic() {
            withConfig("lombokemu.customlognotopic",
              "config.stopBubbling = true\nlombok.log.custom.declaration = java.util.logging.Logger java.util.logging.Logger.getLogger(NAME)\n",
              """
                package lombokemu.customlognotopic;

                @lombok.CustomLog(topic = "t")
                class GivesTopic {
                }
                """
            );
        }

        @MinimumJava17
        @Test
        void nonStaticLoggerOnRecord() {
            withConfig("lombokemu.recordlog", "config.stopBubbling = true\nlombok.log.fieldIsStatic = false\n",
              """
                package lombokemu.recordlog;

                @lombok.extern.java.Log
                record LoggerRecord(int x) {
                }
                """
            );
        }

        @MinimumJava17
        @Test
        void loggerOnRecord() {
            assertEmulationMatchesLombok(
              """
                @lombok.extern.java.Log
                record LoggerRecord(int x) {
                    void go() {
                        log.info("x");
                    }
                }
                """
            );
        }
    }

    @Nested
    class UtilityClasses {

        @Test
        void utilityClass() {
            assertEmulationMatchesLombok(
              """
                @lombok.experimental.UtilityClass
                class UtilityClass {
                    private long someField = System.currentTimeMillis();

                    void someMethod() {
                        System.out.println();
                        new InnerClass();
                        new InnerStaticClass();
                    }

                    protected class InnerClass {
                        private String innerInnerMember;
                    }

                    protected static class InnerStaticClass {
                        private String innerInnerMember;
                    }
                }

                class UtilityInner {
                    static class InnerInner {
                        @lombok.experimental.UtilityClass
                        class InnerInnerInner {
                            int member;
                        }
                    }

                    enum UtilityInsideEnum {
                        FOO, BAR;

                        @lombok.experimental.UtilityClass
                        class InsideEnum {
                            int member;
                        }
                    }

                    interface UtilityInsideInterface {
                        @lombok.experimental.UtilityClass
                        class InsideInterface {
                            int member;
                        }
                    }
                }
                """,
              """
                class Use {
                    void use() {
                        UtilityClass.someMethod();
                        int m = UtilityInner.InnerInner.InnerInnerInner.member;
                    }
                }
                """
            );
        }

        @Test
        void utilityClassErrors() {
            assertEmulationMatchesLombok(
              """
                @lombok.experimental.UtilityClass
                interface UtilityInterface {
                }
                @lombok.experimental.UtilityClass
                class UtilityWithConstructor {
                    UtilityWithConstructor() {
                    }
                }
                class UtilityHolder {
                    class Inner {
                        @lombok.experimental.UtilityClass
                        class CannotBeStatic {
                        }
                    }
                    void m() {
                        @lombok.experimental.UtilityClass
                        class Local {
                        }
                    }
                }
                """
            );
        }

        @Test
        void utilityClassGeneric() {
            assertEmulationMatchesLombok(
              """
                import java.util.List;

                @lombok.experimental.UtilityClass
                class UtilityClassGeneric {
                    <T> T convertValue(Class<T> toValueType) {
                        return null;
                    }

                    DTO convert(Object json) {
                        return convertValue(DTO.class);
                    }

                    class DTO {
                    }
                }
                """
            );
        }
    }

    @Nested
    class StandardExceptions {

        @Test
        void standardExceptions() {
            assertEmulationMatchesLombok(
              """
                import lombok.AccessLevel;
                import lombok.experimental.StandardException;

                @StandardException class EmptyException extends Exception {
                }
                @StandardException(access = AccessLevel.PROTECTED) class NoArgsException extends Exception {
                    public NoArgsException() {
                    }
                }
                @StandardException class WithMessage extends RuntimeException {
                    WithMessage(String message) {
                        super(message);
                    }
                    WithMessage(java.lang.Throwable cause, int code) {
                        super(cause);
                    }
                }
                """,
              """
                class Use {
                    Object use() {
                        new EmptyException("a", new RuntimeException());
                        new EmptyException(new RuntimeException());
                        return new WithMessage(new RuntimeException());
                    }
                }
                """
            );
        }

        @Test
        void standardExceptionErrors() {
            assertEmulationMatchesLombok(
              """
                import lombok.AccessLevel;
                import lombok.experimental.StandardException;

                @StandardException class NotThrowable {
                }
                @StandardException interface ExceptionInterface {
                }
                @StandardException(access = AccessLevel.NONE) class NoneAccessException extends Exception {
                }
                """,
              """
                class Use {
                    Object use() {
                        return new NoneAccessException("a");
                    }
                }
                """
            );
        }
    }

    @Nested
    class DataAndValue {

        @Test
        void dataPlain() {
            assertEmulationMatchesLombok(
              """
                import lombok.Data;

                @Data class Data1 {
                    final int x;
                    String name;
                }
                @Data(staticConstructor = "of") class Data2<T> {
                    final T x;
                    String name;
                    boolean active;
                }
                @Data final class Data3 {
                    final int x;
                    String name;
                }
                @Data class Data4 extends java.util.Timer {
                    int x;
                    Data4() {
                        super();
                    }
                }
                """,
              """
                class Use {
                    Object use(Data1 d, Data2<String> d2) {
                        d.setName(d.getName());
                        d2.setActive(!d2.isActive());
                        return Data2.of(1).getX() + d.toString() + d.hashCode() + d.equals(d2) + new Data3(1).getX();
                    }
                }
                """
            );
        }

        @Test
        void dataWithUserMembersAndExplicitAnnotations() {
            assertEmulationMatchesLombok(
              """
                import lombok.*;

                @Data
                @NoArgsConstructor
                @ToString(callSuper = false)
                class DataWithAnnotations {
                    private int x;
                    public int getX() { return x; }
                    @Override public boolean equals(Object o) { return false; }
                    @Override public int hashCode() { return 1; }
                }
                @Data
                class DataWithConstructor {
                    final int z;
                    DataWithConstructor() {
                        z = 1;
                    }
                }
                """,
              """
                class Use {
                    Object use() {
                        new DataWithAnnotations().setX(2);
                        return new DataWithConstructor().getZ();
                    }
                }
                """
            );
        }

        @Test
        void dataWithBuilderLeavesTheConstructorToTheBuilder() {
            assertEmulationMatchesLombok(
              """
                @lombok.Data
                @lombok.Builder
                class DataWithBuilder {
                    final int y;
                }
                """
            );
        }

        @Test
        void dataHonorsGetterAccessNone() {
            String dump = assertEmulationMatchesLombok(
              """
                @lombok.Data
                class DataGetterNone {
                    private int x;
                    @lombok.Getter(lombok.AccessLevel.NONE) private String hidden;
                }
                """
            );
            assertThat(dump).contains("method getX()").contains("method setHidden(").doesNotContain("getHidden");
        }

        @Test
        void dataOnUnsupportedTypes() {
            String dump = assertEmulationMatchesLombok(
              """
                @lombok.Data
                enum DataOnEnum {
                    A;
                    String x;
                }
                @lombok.Value
                interface ValueOnInterface {
                }
                """
            );
            assertThat(dump).doesNotContain("method toString").doesNotContain("method hashCode");
        }

        @Test
        void dataStructure() {
            // what @Data adds itself, apart from the getters and setters
            String dump = assertEmulationMatchesLombok(
              """
                @lombok.Data(staticConstructor = "of")
                class D<T> {
                    final T x;
                    String name;
                }
                """
            );
            assertThat(dump)
              .contains("method <constructor>(x: Generic{T}) : D [private]")
              .contains("method of(x: Generic{T}) : D<Generic{T}> [public static]")
              .contains("method equals(o: java.lang.Object) : boolean [public]")
              .contains("method canEqual(other: java.lang.Object) : boolean [protected]")
              .contains("method hashCode() : int [public]")
              .contains("method toString() : java.lang.String [public]");
        }

        @Test
        void valuePlain() {
            assertEmulationMatchesLombok(
              """
                import lombok.Value;

                @Value class Value1 {
                    final int x;
                    String name;
                }
                @Value @lombok.experimental.NonFinal class Value2<T> {
                    public int x;
                    T name;
                }
                @Value class Value3 {
                    @lombok.experimental.NonFinal int x;
                    int y;
                }
                @Value class Value4 {
                    @lombok.experimental.PackagePrivate int x;
                    static int COUNT = 1;
                    final String initialized = "x";
                }
                """,
              """
                class Use {
                    Object use(Value2<String> v, Value4 v4) {
                        return new Value1(1, "a").getName() + v.getName() + new Value3(1, 2).getX() + v4.x;
                    }
                }
                """
            );
        }

        @Test
        void valueStaticConstructorOf() {
            assertEmulationMatchesLombok(
              """
                import lombok.Value;
                @Value(staticConstructor = "of")
                public class ValueStaticConstructorOf {
                    String name;
                    Double price;

                    private ValueStaticConstructorOf(String name, Double price) {
                        this.name = name;
                        this.price = price;
                    }
                }
                """,
              """
                class Use {
                    Object use() {
                        return ValueStaticConstructorOf.of("a", 1.0).getPrice();
                    }
                }
                """
            );
        }

        @Test
        void valueWithFieldDefaultsAndExplicitConstructor() {
            assertEmulationMatchesLombok(
              """
                import lombok.*;
                import lombok.experimental.FieldDefaults;

                @Value
                @FieldDefaults(level = AccessLevel.PROTECTED)
                class ValueFieldDefaults {
                    int x;
                }
                @Value
                @AllArgsConstructor(access = AccessLevel.PRIVATE)
                class ValuePrivateConstructor {
                    int y;
                    public static ValuePrivateConstructor make() {
                        return new ValuePrivateConstructor(1);
                    }
                }
                @Value
                class ValueCallSuper extends java.util.Timer {
                    int z;
                }
                """,
              """
                class Use {
                    Object use(ValueFieldDefaults v) {
                        return v.x + ValuePrivateConstructor.make().getY();
                    }
                }
                """
            );
        }

        @Test
        void valueStructure() {
            String dump = assertEmulationMatchesLombok(
              """
                @lombok.Value
                class V {
                    int x;
                    @lombok.experimental.NonFinal String y;
                    @lombok.experimental.PackagePrivate long z;
                }
                """
            );
            assertThat(dump)
              .contains("class V [final]")
              .contains("field x : int [final private]")
              .contains("field y : java.lang.String [private]")
              .contains("field z : long [final]")
              .contains("method <constructor>(x: int, y: java.lang.String, z: long) : V [public]")
              .contains("method equals(o: java.lang.Object) : boolean [public]")
              .doesNotContain("canEqual");
        }

        @Test
        void extraPrivateNoArgsConstructorFromConfig() {
            withConfig("lombokemu.extraprivate", "config.stopBubbling = true\nlombok.noArgsConstructor.extraPrivate = true\n",
                """
                  package lombokemu.extraprivate;

                  @lombok.Data
                  class DataExtra {
                      final int x;
                  }
                  @lombok.Value
                  class ValueExtra {
                      int y;
                  }
                  @lombok.Data
                  class DataNoFields {
                  }
                  """
            );
        }
    }
}
