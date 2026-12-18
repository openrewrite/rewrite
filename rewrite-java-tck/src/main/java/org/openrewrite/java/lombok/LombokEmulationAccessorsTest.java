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
import org.openrewrite.java.MinimumJava17;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombok;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombokWithConfig;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.emulatedTypes;

/**
 * {@code @Getter}, {@code @Setter}, {@code @With}, {@code @WithBy}, {@code @FieldNameConstants} and how
 * {@code @Accessors} names what they generate. Most tests compile their sources twice, once with Lombok and once with
 * rewrite's emulation of it, and expect the same types. The {@code lombok.accessors.*} keys of {@code lombok.config}
 * are covered through the {@code @Accessors} attributes that share their code.
 */
class LombokEmulationAccessorsTest {

    @Test
    void importedConfigHonorsLocalOverridesAndCycles() {
        Map<String, String> configs = new HashMap<>();
        configs.put("defaults", "lombok.accessors.fluent = false\n");
        configs.put("shared", """
          import ../model/lombok.config
          lombok.accessors.fluent = true
          lombok.accessors.chain = true
          """);
        configs.put("model", """
          import ../defaults/lombok.config
          import ../shared/lombok.config
          config.stopBubbling = true
          lombok.accessors.chain = false
          """);
        assertEmulationMatchesLombok(configs, Collections.emptyList(),
          """
            package model;
            @lombok.Getter @lombok.Setter
            class Person {
                String name;
                String read() { return name(); }
            }
            """
        );
    }

    @Test
    void configImportedFromAnArchive() {
        Map<String, String> configs = new HashMap<>();
        configs.put("zip:shared", "lombok.accessors.fluent = true\n");
        configs.put("model", "import ../shared.zip\n");
        assertEmulationMatchesLombok(configs, Collections.emptyList(),
          """
            package model;
            @lombok.Getter
            class Person {
                String name;
                String read() { return name(); }
            }
            """
        );
    }

    @Test
    void listValueAddedAgainIsRemovedByOneRemoval() {
        Map<String, String> configs = new HashMap<>();
        configs.put("model", "lombok.accessors.prefix += m\n");
        configs.put("model.sub", "lombok.accessors.prefix += m\nlombok.accessors.prefix -= m\n");
        assertEmulationMatchesLombok(configs, Collections.emptyList(),
          """
            package model.sub;
            @lombok.Getter
            class Person {
                String mName;
                String read() { return getMName(); }
            }
            """
        );
    }

    @Test
    void stopBubblingSetBackToFalse() {
        Map<String, String> configs = new HashMap<>();
        configs.put("model", "lombok.accessors.fluent = true\n");
        configs.put("model.sub", "config.stopBubbling = true\nconfig.stopBubbling = false\n");
        assertEmulationMatchesLombok(configs, Collections.emptyList(),
          """
            package model.sub;
            @lombok.Getter
            class Person {
                String name;
                String read() { return name(); }
            }
            """
        );
    }

    @Test
    void withRequiresMatchingConstructor() {
        assertEmulationMatchesLombok("@lombok.With class Point { int x; }");
    }

    @Test
    void getterAndSetterOnFields() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;
            import java.util.List;
            import java.util.Map;

            class Person {
                @Getter @Setter private String name;
                @Getter @Setter private boolean active;
                @Getter @Setter private Boolean boxed;
                @Getter @Setter private boolean isRunning;
                @Getter @Setter private boolean hasBaz;
                @Getter @Setter private int[] numbers;
                @Getter @Setter private String matrix[][];
                @Getter @Setter private List<String> tags;
                @Getter @Setter private Map<String, ? extends List<Integer>> nested;
                @Getter @Setter private java.util.Date when;
                @Getter @Setter private char c;
                @Getter @Setter private long xValue;
                @Getter @Setter private int a;
                @Getter @Setter private int uRL;
                @Getter @Setter private int is;
                @Getter @Setter private boolean isa;
            }
            """,
          """
            import java.util.*;

            class Use {
                Object use(Person p) {
                    p.setName(p.getName());
                    p.setActive(p.isActive());
                    p.setBoxed(p.getBoxed());
                    p.setRunning(p.isRunning());
                    p.setHasBaz(p.isHasBaz());
                    p.setNumbers(p.getNumbers());
                    p.setMatrix(p.getMatrix());
                    p.setTags(p.getTags());
                    p.setNested(p.getNested());
                    p.setWhen(p.getWhen());
                    p.setC(p.getC());
                    p.setXValue(p.getXValue());
                    p.setA(p.getA());
                    p.setURL(p.getURL());
                    p.setIs(p.getIs());
                    p.setIsa(p.isIsa());
                    return p;
                }
            }
            """
        );
    }

    @Test
    void severalFieldsInOneDeclaration() {
        assertEmulationMatchesLombok(
          """
            class Pair {
                @lombok.Getter @lombok.Setter int left, right;
                @lombok.Setter @lombok.Getter String x, y;
            }
            """,
          """
            class Use {
                int use(Pair p) {
                    p.setLeft(p.getRight());
                    p.setX(p.getY());
                    return p.getLeft();
                }
            }
            """
        );
    }

    @Test
    void staticFields() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;

            class Statics {
                @Getter @Setter private static String name;
                @Getter private static final int MAX = 3;
                @Getter @Setter @lombok.experimental.Accessors(chain = true) private static int chained;
            }
            """,
          """
            class Use {
                int use() {
                    Statics.setName(Statics.getName());
                    Statics.setChained(Statics.getMAX());
                    return Statics.getChained();
                }
            }
            """
        );
    }

    @Test
    void getterAndSetterOnType() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;

            @Getter
            @Setter
            class Bean {
                private String name;
                private final int id = 1;
                private boolean enabled;
                private static String shared;
                private int $hidden;
                private transient int cache;
                private volatile long version;
            }
            """,
          """
            class Use {
                Object use(Bean b) {
                    b.setName(b.getName());
                    b.setEnabled(b.isEnabled());
                    b.setCache(b.getId());
                    b.setVersion(b.getVersion());
                    return b.getCache();
                }
            }
            """
        );
    }

    @Test
    void getterOnEnum() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;

            @Getter
            enum Planet {
                MERCURY(1), VENUS(2);
                private final int order;
                private static int count;
                Planet(int order) {
                    this.order = order;
                }
            }
            """,
          """
            enum Color {
                RED("r");
                @lombok.Getter private final String code;
                Color(String code) {
                    this.code = code;
                }
            }
            """,
          """
            class Use {
                Object use() {
                    return Planet.VENUS.getOrder() + Color.RED.getCode();
                }
            }
            """
        );
    }

    @Test
    void genericTypes() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;
            import lombok.experimental.Accessors;
            import java.util.List;

            @Getter
            @Setter
            @Accessors(chain = true)
            class Box<T extends Comparable<T>, L extends List<? super T>> {
                private T value;
                private L list;
                private List<? extends T> more;
            }
            """,
          """
            import java.util.ArrayList;

            class Use {
                Object use(Box<String, ArrayList<String>> b) {
                    return b.setValue(b.getValue()).setList(b.getList()).setMore(b.getMore());
                }
            }
            """
        );
    }

    @Test
    void existingGetters() {
        assertEmulationMatchesLombok(
          """
            class Getter1 {
                @lombok.Getter boolean foo;
                boolean hasFoo() { return true; }
            }
            class Getter2 {
                @lombok.Getter boolean foo;
                boolean isFoo() { return true; }
            }
            class Getter3 {
                @lombok.Getter boolean foo;
                boolean getFoo() { return true; }
            }
            class Getter4 {
                @lombok.Getter String foo;
                String isFoo() { return null; }
            }
            class Getter5 {
                @lombok.Getter String foo;
                static String getFoo() { return ""; }
            }
            class Getter6 {
                @lombok.Getter String foo;
                String getfoo() { return ""; }
            }
            class Getter7 {
                @lombok.Getter String foo;
                String getFoo(int x) { return ""; }
            }
            class Getter8 {
                @lombok.Getter boolean isFoo;
                boolean getIsFoo() { return true; }
            }
            class Getter9 {
                @lombok.Getter boolean isFoo;
                boolean getFoo() { return true; }
            }
            @lombok.Getter
            class Getter10 {
                String foo;
                String bar;
                public String getFoo() { return ""; }
            }
            """,
          """
            class Use {
                Object use(Getter1 g1, Getter4 g4, Getter6 g6, Getter7 g7, Getter10 g10) {
                    return "" + g1.isFoo() + g1.hasFoo() + g4.isFoo() + g6.getfoo() + g7.getFoo(1) + g10.getFoo() + g10.getBar();
                }
            }
            """
        );
    }

    @Test
    void existingSetters() {
        assertEmulationMatchesLombok(
          """
            class Setter1 {
                @lombok.Setter boolean foo;
                void setFoo(boolean foo) {}
            }
            class Setter2 {
                @lombok.Setter boolean foo;
                void setFoo(String foo) {}
            }
            class Setter3 {
                @lombok.Setter String foo;
                void setFoo() {}
            }
            class Setter4 {
                @lombok.Setter String foo;
                void setFoo(String foo, int x) {}
            }
            class Setter5 {
                @lombok.Setter String foo;
                void setFoo(String foo, Object... x) {}
            }
            class Setter6 {
                @lombok.Setter boolean isFoo;
                void setIsFoo(boolean foo) {}
            }
            class Setter7 {
                @lombok.Setter boolean isFoo;
                void setFoo(boolean foo) {}
            }
            class Setter8 {
                @lombok.Setter String foo;
                void SETFOO(String foo) {}
            }
            """,
          """
            class Use {
                void use(Setter3 s3, Setter4 s4) {
                    s3.setFoo();
                    s3.setFoo("x");
                    s4.setFoo("x");
                    s4.setFoo("x", 1);
                }
            }
            """
        );
    }

    @Test
    void tolerate() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;
            import lombok.experimental.Tolerate;

            @Getter
            @Setter
            class Tolerant {
                private String name;
                private int size;

                @Tolerate
                public void setName(int name) {}

                @Tolerate
                public String getSize(String unit) { return unit; }
            }
            """,
          """
            class Use {
                Object use(Tolerant t) {
                    t.setName(1);
                    t.setName(t.getName());
                    return t.getSize() + t.getSize("cm");
                }
            }
            """
        );
    }

    @Test
    void accessorsFluentAndChain() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;
            import lombok.experimental.Accessors;

            class AccessorsFluent {
                @Getter @Setter @Accessors(fluent = true)
                private String fieldName = "";
                @Getter @Setter @Accessors(fluent = true)
                private boolean isActive;
            }

            @Accessors(fluent = true)
            @Getter
            class AccessorsFluentOnClass {
                @Setter private String fieldName = "";
                @Accessors(fluent = false) private String otherFieldWithOverride = "";
            }

            class AccessorsChain {
                @Setter @Accessors(chain = true) private boolean isRunning;
            }

            class AccessorsFluentGenerics<T extends Number> {
                @Setter @Accessors(fluent = true) private String name;
            }

            class AccessorsFluentNoChaining {
                @Setter @Accessors(fluent = true, chain = false) private String name;
            }

            class AccessorsFluentStatic<T extends Number> {
                @Setter @Accessors(fluent = true) private static String name;
            }
            """,
          """
            class Use {
                Object use(AccessorsFluent f, AccessorsFluentOnClass c, AccessorsChain ch, AccessorsFluentGenerics<Integer> g,
                           AccessorsFluentNoChaining n) {
                    f.fieldName(f.fieldName()).isActive(f.isActive());
                    c.fieldName(c.fieldName());
                    c.getOtherFieldWithOverride();
                    ch.setRunning(true).setRunning(false);
                    g.name("x").name("y");
                    n.name("z");
                    AccessorsFluentStatic.name("s");
                    return ch;
                }
            }
            """
        );
    }

    @Test
    void accessorsPrefix() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;
            import lombok.experimental.Accessors;

            @Accessors(prefix = "f")
            class AccessorsPrefix {
                @Setter private String fieldName;
                @Setter @Getter private String fActualField;
                @Getter private boolean fIsDone;
            }

            @Accessors(prefix = {"f", ""})
            class AccessorsPrefix2 {
                @Setter private String fieldName;
                @Setter private String fActualField;
            }

            @Accessors(prefix = {"m_", "_"})
            @Getter
            @Setter
            class AccessorsPrefix3 {
                private int m_count;
                private int _size;
                private int other;
                private int m_;
            }
            """,
          """
            class Use {
                Object use(AccessorsPrefix p, AccessorsPrefix2 p2, AccessorsPrefix3 p3) {
                    p.setActualField(p.getActualField());
                    p.isDone();
                    p2.setFieldName("a");
                    p2.setActualField("b");
                    p3.setCount(p3.getCount());
                    p3.setSize(p3.getSize());
                    return p3;
                }
            }
            """
        );
    }

    @Test
    void accessorsCascade() {
        assertEmulationMatchesLombok(
          """
            @lombok.experimental.Accessors(chain = true)
            class AccessorsOuter {
                @lombok.Setter
                private String fTest;

                @lombok.experimental.Accessors(prefix = "z")
                @lombok.Setter
                private String zTest2;

                class AccessorsInner1 {
                    @lombok.experimental.Accessors(prefix = "z")
                    @lombok.Setter
                    private String zTest3;
                }

                @lombok.experimental.Accessors(chain = false)
                class AccessorsInner2 {
                    @lombok.Setter
                    private String fTest4;
                }

                static class AccessorsInner3<T> {
                    @lombok.Setter @lombok.Getter
                    private T value;
                }
            }
            """,
          """
            class Use {
                Object use(AccessorsOuter o) {
                    o.setFTest("a").setTest2("b");
                    o.new AccessorsInner1().setTest3("c").setTest3("d");
                    o.new AccessorsInner2().setFTest4("e");
                    return new AccessorsOuter.AccessorsInner3<String>().setValue("v").getValue();
                }
            }
            """
        );
    }

    @Test
    void accessorsMakeFinal() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.Accessors;

            @Accessors(makeFinal = true)
            class AccessorsMakeFinal {
                @lombok.Setter @lombok.Getter @lombok.With private String test;
                @lombok.Setter @Accessors(fluent = true) private String fluent;
                @lombok.Setter private static String shared;
                @lombok.experimental.WithBy private String by;

                AccessorsMakeFinal(String test, String fluent, String by) {
                }
            }
            """,
          """
            class Use {
                Object use(AccessorsMakeFinal a) {
                    a.setTest(a.getTest());
                    a.fluent("x").fluent("y");
                    AccessorsMakeFinal.setShared("z");
                    return a.withTest("t").withByBy(s -> s);
                }
            }
            """
        );
    }

    @Test
    void accessorsInAnonymousClass() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;
            import lombok.experimental.Accessors;

            public class AccessorsInAnonymousClass {
                Object anonymous = new Object() {
                    @Getter
                    @Setter
                    @Accessors(fluent = true)
                    class Inner {
                        private String string;
                    }

                    String use() {
                        return new Inner().string("a").string();
                    }
                };
            }
            """
        );
    }

    @Test
    void localClass() {
        assertEmulationMatchesLombok(
          """
            class Outer {
                Object make() {
                    @lombok.Getter
                    @lombok.Setter
                    class Local {
                        private int count;
                    }
                    Local l = new Local();
                    l.setCount(1);
                    return l.getCount();
                }
            }
            """
        );
    }

    @Test
    void deprecated() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;

            class GetterDeprecated {
                @Deprecated
                @Getter @Setter int annotation;


                @java.lang.Deprecated
                @lombok.With @lombok.experimental.WithBy int qualified;

                GetterDeprecated(int annotation, int qualified) {
                }
            }
            """,
          """
            class Use {
                @SuppressWarnings("deprecation")
                Object use(GetterDeprecated d) {
                    d.setAnnotation(d.getAnnotation());
                    return d.withQualified(1).withQualifiedBy(i -> i + 1);
                }
            }
            """
        );
    }

    @Test
    void deprecatedInJavadoc() {
        String types = assertEmulationMatchesLombok(
          """
            class JavadocDeprecated {
                /**
                 * @deprecated
                 */
                @lombok.Getter @lombok.Setter int javadoc;
            }
            """
        );
        assertThat(types)
          .contains("method getJavadoc() : int [public] @@java.lang.Deprecated @@java.lang.SuppressWarnings")
          .contains("method setJavadoc(javadoc: int) : void [public] @@java.lang.Deprecated @@java.lang.SuppressWarnings");
    }

    @Test
    void copyableAnnotations() {
        assertEmulationMatchesLombok(
          """
            package androidx.annotation;

            import java.lang.annotation.*;

            @Retention(RetentionPolicy.CLASS)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
            public @interface NonNull {
            }
            """,
          """
            package androidx.annotation;

            import java.lang.annotation.*;

            @Retention(RetentionPolicy.CLASS)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
            public @interface Nullable {
            }
            """,
          """
            import androidx.annotation.NonNull;
            import androidx.annotation.Nullable;
            import lombok.Getter;
            import lombok.Setter;

            @Getter
            @Setter
            class Annotated {
                @NonNull private String name;
                @Nullable private String nickname;
                @lombok.NonNull private String id;
                @SuppressWarnings("unused") private String other;
                @lombok.With @NonNull private String with;

                Annotated(String name, String nickname, String id, String other, String with) {
                }
            }
            """,
          """
            class Use {
                Object use(Annotated a) {
                    a.setName(a.getName());
                    a.setNickname(a.getNickname());
                    a.setId(a.getId());
                    a.setOther(a.getOther());
                    return a.withWith("w");
                }
            }
            """
        );
    }

    @Test
    void jacksonAnnotationsOnFluentAccessors() {
        assertEmulationMatchesLombok(
          """
            package com.fasterxml.jackson.annotation;

            import java.lang.annotation.*;

            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
            public @interface JsonProperty {
                String value() default "";
            }
            """,
          """
            package com.fasterxml.jackson.annotation;

            import java.lang.annotation.*;

            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
            public @interface JsonSetter {
                String value() default "";
            }
            """,
          """
            import com.fasterxml.jackson.annotation.JsonProperty;
            import com.fasterxml.jackson.annotation.JsonSetter;
            import lombok.Getter;
            import lombok.Setter;
            import lombok.experimental.Accessors;

            class Json {
                @Getter @Setter @Accessors(fluent = true) @JsonProperty("n") private String name;
                @Getter @Setter @Accessors(fluent = true) @JsonSetter("s") private String setterOnly;
                @Getter @Setter @JsonProperty("plain") private String plain;
                @Getter @Setter @Accessors(fluent = false) @JsonProperty("p") private String explicitlyNotFluent;
            }
            """,
          """
            class Use {
                Object use(Json j) {
                    j.name(j.name()).setterOnly(j.setterOnly());
                    j.setPlain(j.getPlain());
                    j.setExplicitlyNotFluent(j.getExplicitlyNotFluent());
                    return j;
                }
            }
            """
        );
    }

    @Test
    void dollarFieldsAndEnumConstants() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.Setter;

            @Getter
            @Setter
            class Dollar {
                private int $skipped;
                @Getter @Setter private int $explicit;
                private int kept;
            }
            """,
          """
            class Use {
                int use(Dollar d) {
                    d.set$explicit(d.get$explicit());
                    d.setKept(1);
                    return d.getKept();
                }
            }
            """
        );
    }

    @Test
    void getterAccessLevels() {
        String types = assertEmulationMatchesLombok(
          """
            import lombok.AccessLevel;
            import lombok.Getter;

            @Getter(AccessLevel.PROTECTED)
            class Levels {
                @Getter(AccessLevel.NONE) private boolean isNone;
                private boolean isProtected;
                @Getter(AccessLevel.PACKAGE) private boolean isPackage;
                @Getter(value = AccessLevel.PRIVATE) private String privateOne;
                @Getter(AccessLevel.MODULE) private String moduleOne;
                @Getter(AccessLevel.PUBLIC) private static int counter;
            }
            """,
          """
            class Use {
                Object use(Levels l) {
                    return l.isProtected() || l.isPackage() ? l.getModuleOne() : Levels.getCounter();
                }
            }
            """
        );
        assertThat(types)
          .doesNotContain("method isNone")
          .doesNotContain("method getNone")
          .contains("method isProtected() : boolean [protected]")
          .contains("method isPackage() : boolean @")
          .contains("method getPrivateOne() : java.lang.String [private]")
          .contains("method getModuleOne() : java.lang.String @")
          .contains("method getCounter() : int [public static]");
    }

    /**
     * Lombok makes the field of a lazy getter an {@code AtomicReference<Object>} that the getter fills, and moves the
     * field's initializer into the getter, where it is attributed against the field's declared type. Rewrite's
     * parser gets the field's own type and initializer back, with the field's symbol typed as Lombok's.
     */
    @Test
    void lazyGetterRetypesTheField() {
        String types = assertEmulationMatchesLombok(
          """
            import java.util.Collections;
            import java.util.List;

            class Lazy {
                @lombok.Getter(lazy = true) private final String lazy = "";
                @lombok.Getter(lazy = true) private final int number = 4 + 2;
                @lombok.Getter(lazy = true) private final double[] cached = expensive();
                @lombok.Getter(lazy = true) private final List<String> names = Collections.singletonList("n");

                private double[] expensive() {
                    return new double[]{1.0};
                }
            }
            """,
          """
            class Use {
                int use(Lazy l) {
                    return l.getLazy().length() + l.getNumber() + l.getCached().length + l.getNames().size();
                }
            }
            """
        );
        assertThat(types)
          .contains("field lazy : java.util.concurrent.atomic.AtomicReference<java.lang.Object> [final hasinit private]")
          .contains("method getLazy() : java.lang.String [public]")
          .contains("method getNumber() : int [public]");
    }

    /**
     * Code of the class that uses the field of a lazy getter sees the {@code AtomicReference}, as with Lombok, and
     * javac's errors follow from that.
     */
    @Test
    void lazyGetterUsedInsideItsClass() {
        assertEmulationMatchesLombok(
          """
            import java.util.concurrent.atomic.AtomicReference;

            class Lazy {
                @lombok.Getter(lazy = true) private final String value = compute();

                private String compute() {
                    return "v";
                }

                Object raw() {
                    AtomicReference<Object> ref = this.value;
                    return ref.get();
                }

                int length() {
                    return value.length() + getValue().length();
                }
            }
            """
        );
    }

    /**
     * A lazy getter's initializer that does not fit the field's declared type is an error where Lombok moved it, in
     * the getter, and code of the class that uses the field as its declared type fails, since it is an
     * {@code AtomicReference}.
     */
    @Test
    void lazyGetterErrors() {
        assertEmulationMatchesLombok(
          """
            class Lazy {
                @lombok.Getter(lazy = true) private final int wrong = "s";
                @lombok.Getter(lazy = true) private final String text = "t";

                int length() {
                    return text.length();
                }
            }
            """
        );
    }

    /**
     * Lombok generates no lazy getter for a field that is not private and final, or has no initializer, and reports
     * an error for each.
     */
    @Test
    void lazyGetterRequirements() {
        assertEmulationMatchesLombok(
          """
            class Lazy {
                @lombok.Getter(lazy = true) final String notPrivate = "";
                @lombok.Getter(lazy = true) private final String noInit;

                Lazy(String s) {
                    noInit = s;
                }
            }
            """
        );
    }

    @Test
    void setterAccessLevels() {
        String types = assertEmulationMatchesLombok(
          """
            import lombok.AccessLevel;
            import lombok.Setter;

            @Setter(AccessLevel.PROTECTED)
            class Levels {
                @Setter(AccessLevel.NONE) private boolean isNone;
                private boolean isProtected;
                @Setter(AccessLevel.PACKAGE) private boolean isPackage;
                @Setter(AccessLevel.PRIVATE) private static String shared;
                private final String fixed = "";
            }
            """
        );
        assertThat(types)
          .doesNotContain("method setNone")
          .doesNotContain("method setFixed")
          .contains("method setProtected(isProtected: boolean) : void [protected]")
          .contains("method setPackage(isPackage: boolean) : void @")
          .contains("method setShared(shared: java.lang.String) : void [private static]");
    }

    @Test
    void accessLevelNoneOnType() {
        String types = assertEmulationMatchesLombok(
          """
            @lombok.Getter(lombok.AccessLevel.NONE)
            @lombok.Setter(lombok.AccessLevel.NONE)
            class Nothing {
                private String name;
                @lombok.Getter private String kept;
            }
            """
        );
        assertThat(types)
          .doesNotContain("method getName")
          .doesNotContain("method setName")
          .contains("method getKept() : java.lang.String [public]");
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
    private static final String ANNOTATION_C = """
      package onx;
      public @interface C {
      }
      """;

    /**
     * Lombok puts what {@code onMethod} and {@code onParam} name on the getter and the setter's parameter, in every
     * form Lombok reads, and takes the argument out of the source, so that javac reports nothing on it.
     */
    @Test
    void onMethodIsCopied() {
        String types = assertEmulationMatchesLombok(
          """
            package onx;

            class OnX {
                @lombok.Getter(onMethod_ = @Deprecated) @lombok.Setter(onParam_ = @Deprecated) private String name;
            }
            """
        );
        assertThat(types)
          .contains("method getName() : java.lang.String [public] @@java.lang.Deprecated @@java.lang.SuppressWarnings");
    }

    @Test
    void getterOnMethodForms() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          ANNOTATION_B,
          """
            package onx;

            import lombok.Getter;

            class Forms {
                @Getter(onMethod_ = @A) private String raw;
                @Getter(onMethod_ = {@A, @B("b")}) private String rawArray;
                @Getter(onMethod = @__(@A)) private String dummy;
                @Getter(onMethod = @__({@A, @B})) private String dummyArray;
                @Getter(onMethod = @__(value = @A)) private String dummyValue;
                @Getter(onMethod = @_x_(@A)) private String otherDummy;
                @Getter(onMethod_ = {}) private String empty;
                @Getter(onMethod = @__({})) private String emptyDummy;
                @Getter(onMethod__ = @A) private String twoUnderscores;
                @Deprecated @Getter(onMethod_ = @A) private String deprecated;
                @Getter(value = lombok.AccessLevel.PROTECTED, onMethod_ = @A) private String level;
                @Getter(onMethod_ = @A) private String first, second;
            }
            """,
          """
            package onx;

            class UseForms {
                String use(Forms f) {
                    return f.getRaw() + f.getRawArray() + f.getDummy() + f.getDummyArray() + f.getDummyValue() +
                           f.getOtherDummy() + f.getEmpty() + f.getEmptyDummy() + f.getTwoUnderscores() +
                           f.getLevel() + f.getFirst() + f.getSecond();
                }
            }
            """
        );
    }

    @Test
    void onXOnTypes() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          ANNOTATION_B,
          """
            package onx;

            import lombok.Getter;
            import lombok.Setter;

            @Getter(onMethod_ = @A)
            @Setter(onMethod_ = @A, onParam = @__(@B("p")))
            class OnType {
                private String name;
                private int count;
                private final long fixed = 1L;
                @Getter private String ownGetter;
            }
            """,
          """
            package onx;

            class UseOnType {
                void use(OnType t) {
                    t.setName(t.getName());
                    t.setCount(t.getCount());
                    t.getFixed();
                    t.setOwnGetter(t.getOwnGetter());
                }
            }
            """
        );
    }

    @Test
    void setterOnXForms() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          ANNOTATION_B,
          """
            package onx;

            import lombok.Setter;

            class Setters {
                @Setter(onMethod_ = @A) private String method;
                @Setter(onParam_ = @B) private String param;
                @Setter(onMethod = @__(@A), onParam = @__({@B("x"), @A})) private String both;
                @Deprecated @Setter(onMethod_ = {@A, @B}) private String deprecated;
                @lombok.experimental.Accessors(chain = true) @Setter(onMethod_ = @A, onParam_ = @B) private String chained;
            }
            """,
          """
            package onx;

            class UseSetters {
                void use(Setters s) {
                    s.setMethod("m");
                    s.setParam("p");
                    s.setBoth("b");
                    s.setDeprecated("d");
                    s.setChained("c").setChained("d");
                }
            }
            """
        );
    }

    @Test
    void withAndWithByOnX() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          ANNOTATION_B,
          """
            package onx;

            import lombok.With;
            import lombok.experimental.WithBy;

            class Wither {
                @With(onMethod_ = @A, onParam_ = @B) private final String name;
                @With(onMethod = @__({@A, @B("m")}), onParam = @__(@B)) private final String other;
                @WithBy(onMethod_ = @A) private final int count;
                @Deprecated @WithBy(onMethod = @__(@A)) private final String old;

                Wither(String name, String other, int count, String old) {
                    this.name = name;
                    this.other = other;
                    this.count = count;
                    this.old = old;
                }
            }
            """,
          """
            package onx;

            class UseWither {
                Wither use(Wither w) {
                    return w.withName("n").withOther("o").withCountBy(c -> c + 1).withOldBy(o -> o);
                }
            }
            """
        );
    }

    @Test
    void onXOnTypesWhereLombokRejectsIt() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          ANNOTATION_B,
          """
            package onx;

            @lombok.With(onMethod_ = @A, onParam_ = @B)
            @lombok.experimental.WithBy(onMethod_ = @A)
            class WitherType {
                private final String name;

                WitherType(String name) {
                    this.name = name;
                }
            }
            """,
          """
            package onx;

            class UseWitherType {
                WitherType use(WitherType w) {
                    return w.withName("n").withNameBy(n -> n);
                }
            }
            """
        );
    }

    @Test
    void malformedOnX() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          """
            package onx;

            import lombok.Getter;
            import lombok.Setter;

            class Malformed {
                @Getter(onMethod = @A) private String raw;
                @Getter(onMethod_ = "x") private String literal;
                @Getter(onMethod = {@A}) private String array;
                @Setter(onParam = @__(other = @A)) private String other;
                @Setter(onParam = @__("x")) private String dummyLiteral;
                @Setter(onMethod = @__({@A, "x"})) private String mixed;
                @Setter(onMethod_ = {@A, "x"}) private String rawMixed;
            }
            """,
          """
            package onx;

            class UseMalformed {
                void use(Malformed m) {
                    m.getRaw();
                    m.getLiteral();
                    m.getArray();
                    m.setOther("o");
                    m.setDummyLiteral("d");
                    m.setMixed("m");
                    m.setRawMixed("r");
                }
            }
            """
        );
    }

    /**
     * Lombok reads {@code onMethod} only once it knows it generates something, so with {@code AccessLevel.NONE} the
     * argument stays in the source and javac rejects it, with Lombok as with the emulation.
     */
    @Test
    void onXWithAccessLevelNone() {
        assertEmulationMatchesLombok(
          ANNOTATION_A,
          """
            package onx;

            import lombok.AccessLevel;
            import lombok.Getter;
            import lombok.Setter;

            @Getter
            class NoneOnX {
                @Getter(value = AccessLevel.NONE, onMethod_ = @A) private String hidden;
                @Setter(value = AccessLevel.NONE, onParam = @__(@A)) private String unset;
            }
            """
        );
    }

    @Test
    void onXWithCopyableAnnotations() {
        assertEmulationMatchesLombokWithConfig("onx", "config.stopBubbling = true\nlombok.copyableAnnotations += onx.C\n",
          ANNOTATION_A,
          ANNOTATION_B,
          ANNOTATION_C,
          """
            package onx;

            import lombok.Getter;
            import lombok.Setter;
            import lombok.With;

            class Copyable {
                @C @Getter(onMethod_ = @A) @Setter(onMethod_ = @A, onParam_ = @B) private String name;
                @C @With(onMethod_ = @A, onParam_ = @B) private final String fixed;
                @Deprecated @C @Getter(onMethod_ = {@B, @A}) private String old;

                Copyable(String name, String fixed, String old) {
                    this.name = name;
                    this.fixed = fixed;
                    this.old = old;
                }
            }
            """,
          """
            package onx;

            class UseCopyable {
                void use(Copyable c) {
                    c.setName(c.getName());
                    c.withFixed("f").getOld();
                }
            }
            """
        );
    }

    @Test
    void unsupportedTargetsGenerateNothing() {
        String types = assertEmulationMatchesLombok(
          """
            @lombok.Getter
            @lombok.Setter
            @lombok.With
            @lombok.experimental.WithBy
            interface Constants {
                String NAME = "n";
            }
            """,
          """
            @lombok.Setter
            @lombok.With
            enum Kind {
                A;
                private int value;
            }
            """,
          """
            @lombok.Getter
            @interface Marker {
                String value();
            }
            """,
          """
            class Outer {
                @lombok.experimental.FieldNameConstants
                class Inner {
                    String name;
                }

                @lombok.experimental.FieldNameConstants
                static class NothingQualifies {
                    static String name;
                }

                @lombok.experimental.FieldNameConstants(innerTypeName = "not valid")
                static class InvalidName {
                    String name;
                }

                @lombok.experimental.FieldNameConstants(asEnum = true)
                static class ExistingNotAnEnum {
                    String name;

                    static class Fields {
                    }
                }

                @lombok.experimental.FieldNameConstants
                static class ExistingNotStatic {
                    String name;

                    class Fields {
                    }
                }
            }
            """
        );
        assertThat(types)
          .doesNotContain("getNAME")
          .doesNotContain("setNAME")
          .doesNotContain("setValue")
          .doesNotContain("withValue")
          .doesNotContain("method getValue")
          .doesNotContain("Inner$Fields")
          .doesNotContain("NothingQualifies$Fields")
          .doesNotContain("field name : java.lang.String [final public static]");
    }

    @Test
    void withOnFields() {
        assertEmulationMatchesLombok(
          """
            import lombok.With;

            class WithPlain {
                @With private final int i;
                @With private final boolean isActive;
                @With private final String name;
                @With private final int[] numbers;
                @With private final String initialized = "x";
                @With private static int shared;
                @With private int $dollar;

                WithPlain(int i, boolean isActive, String name, int[] numbers) {
                    this.i = i;
                    this.isActive = isActive;
                    this.name = name;
                    this.numbers = numbers;
                }
            }
            """,
          """
            class Use {
                Object use(WithPlain w) {
                    return w.withI(1).withActive(true).withName("n").withNumbers(new int[0]);
                }
            }
            """
        );
    }

    @Test
    void withOnType() {
        assertEmulationMatchesLombok(
          """
            @lombok.With
            class WithOnClass1 {
                @lombok.With(lombok.AccessLevel.NONE)
                boolean isNone;
                boolean isPublic;
                static int ignored;
                final int initialized = 1;

                WithOnClass1(boolean isNone, boolean isPublic) {
                }
            }

            @lombok.With(lombok.AccessLevel.PROTECTED)
            class WithOnClass2 {
                @lombok.With(lombok.AccessLevel.NONE)
                boolean isNone;
                boolean isProtected;
                @lombok.With(lombok.AccessLevel.PACKAGE)
                boolean isPackage;

                WithOnClass2(boolean isNone, boolean isProtected, boolean isPackage) {
                }
            }

            @lombok.With @lombok.experimental.Accessors(prefix = "f")
            class WithOnClass4 {
                final int fX = 10;
                final int fY;

                WithOnClass4(int y) {
                    this.fY = y;
                }
            }
            """,
          """
            class Use {
                Object use(WithOnClass1 a, WithOnClass2 b, WithOnClass4 c) {
                    a.withPublic(true);
                    b.withProtected(true).withPackage(false);
                    return c.withY(1);
                }
            }
            """
        );
    }

    @Test
    void withGenericsAbstractAndNested() {
        assertEmulationMatchesLombok(
          """
            class WithWithGenerics<T, J extends T, L extends java.lang.Number> {
                @lombok.With J test;
                @lombok.With java.util.List<L> test2;
                @lombok.With java.util.List<? extends L> test3;
                int $i;

                public WithWithGenerics(J test, java.util.List<L> test2, java.util.List<? extends L> test3) {
                }
            }
            """,
          """
            abstract class WithMethodAbstract {
                @lombok.With String foo;
            }
            """,
          """
            public interface WithNested<Z> {
                class IAmStaticReally {
                    @lombok.With final String x;

                    IAmStaticReally(String x) {
                        this.x = x;
                    }
                }
            }
            """,
          """
            class WithExisting {
                @lombok.With String foo;
                @lombok.With boolean isBar;

                WithExisting(String foo, boolean isBar) {
                }

                WithExisting withFoo(String foo) {
                    return this;
                }

                WithExisting withIsBar(boolean bar) {
                    return this;
                }
            }
            """,
          """
            class Use {
                Object use(WithWithGenerics<Number, Integer, Long> g, WithMethodAbstract a, WithNested.IAmStaticReally n, WithExisting e) {
                    g.withTest(1).withTest2(null).withTest3(null);
                    a.withFoo("x");
                    e.withFoo("y").withIsBar(true);
                    return n.withX("z");
                }
            }
            """
        );
    }

    @Test
    void withByTypes() {
        assertEmulationMatchesLombok(
          """
            @lombok.experimental.WithBy
            public class WithByTypes<T> {
                final int a;
                final long b;
                final short c;
                final char d;
                final byte e;
                final double f;
                final float g;
                final boolean h;
                final T i;
                final java.util.List<String> j;
                final int[] k;

                WithByTypes(int a, long b, short c, char d, byte e, double f, float g, boolean h, T i, java.util.List<String> j, int[] k) {
                    this.a = a; this.b = b; this.c = c; this.d = d; this.e = e;
                    this.f = f; this.g = g; this.h = h; this.i = i; this.j = j; this.k = k;
                }

                public static void example(WithByTypes<String> w) {
                    w.withHBy(x -> !x).withFBy(x -> x + 0.5).withABy(x -> x + 1).withBBy(x -> x + 1L)
                      .withCBy(x -> x).withDBy(x -> x).withEBy(x -> x).withGBy(x -> x).withIBy(String::trim)
                      .withJBy(l -> l).withKBy(k -> k);
                }
            }
            """
        );
    }

    @Test
    void withByOnFieldsAndAbstract() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.WithBy;
            import java.util.List;

            abstract class Base {
                @WithBy final List<String> test;
                @WithBy final boolean isFlag;
                @WithBy static int ignored;

                Base(List<String> test, boolean isFlag) {
                    this.test = test;
                    this.isFlag = isFlag;
                }
            }
            """,
          """
            class Use {
                Object use(Base b) {
                    return b.withTestBy(l -> l).withFlagBy(f -> !f);
                }
            }
            """
        );
    }

    @Test
    void fieldNameConstantsBasic() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.FieldNameConstants;
            import lombok.AccessLevel;

            @FieldNameConstants(level = AccessLevel.PACKAGE)
            public class FieldNameConstantsBasic {
                static Fields fields() {
                    return null;
                }

                String iAmADvdPlayer;
                int $skipMe;
                static double skipMeToo;
                @FieldNameConstants.Exclude int andMe;
                String butPrintMePlease;
            }
            """,
          """
            import lombok.experimental.FieldNameConstants;

            @FieldNameConstants
            class Plain {
                int a, b;
                String camelCaseName;
            }
            """,
          """
            class Use {
                String use() {
                    return FieldNameConstantsBasic.Fields.iAmADvdPlayer + FieldNameConstantsBasic.Fields.butPrintMePlease +
                           Plain.Fields.a + Plain.Fields.b + Plain.Fields.camelCaseName;
                }
            }
            """
        );
    }

    @Test
    void fieldNameConstantsAsEnum() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.FieldNameConstants;

            @FieldNameConstants(onlyExplicitlyIncluded = true, asEnum = true, innerTypeName = "TypeTest")
            public class FieldNameConstantsEnum {
                static TypeTest typeTest() {
                    return null;
                }

                @FieldNameConstants.Include
                String iAmADvdPlayer;
                @FieldNameConstants.Include
                int $dontSkipMe;
                @FieldNameConstants.Include
                static double alsoDontSkipMe;
                int butSkipMe;
            }
            """,
          """
            @lombok.experimental.FieldNameConstants(asEnum = true, level = lombok.AccessLevel.PRIVATE)
            enum Planet {
                EARTH;
                private int order;

                static Fields field() {
                    return Fields.order;
                }
            }
            """,
          """
            class Use {
                Object use() {
                    return FieldNameConstantsEnum.TypeTest.iAmADvdPlayer.name() + FieldNameConstantsEnum.TypeTest.$dontSkipMe +
                           FieldNameConstantsEnum.TypeTest.valueOf("alsoDontSkipMe") + Planet.field();
                }
            }
            """
        );
    }

    @Test
    void fieldNameConstantsHandrolled() {
        // Lombok adds the constants to the user's own type without @lombok.Generated, which rewrite's parser can't
        // tell from the source's. The emulation marks them generated in a class, and adds none to an enum, so this
        // is not compared with Lombok.
        String types = emulatedTypes(
          """
            import lombok.experimental.FieldNameConstants;

            @FieldNameConstants(asEnum = true, innerTypeName = "TypeTest")
            public class FieldNameConstantsHandrolled1 {
                int field1, alsoAField, thirdField;

                public enum TypeTest {
                    field1
                }

                static TypeTest typeTest() {
                    return TypeTest.field1;
                }
            }
            """,
          """
            import lombok.experimental.FieldNameConstants;

            @FieldNameConstants
            public class FieldNameConstantsHandrolled3 {
                int field1, alsoAField, thirdField;

                static class Fields {
                    public static final int alsoAField = 5;
                }

                static Fields fields() {
                    return null;
                }
            }
            """,
          """
            import lombok.experimental.FieldNameConstants;

            @FieldNameConstants
            public class FieldNameConstantsHandrolled4 {
                int field1, field2;

                public static class Fields {
                    private Fields(int x) {
                    }
                }

                static Fields fields() {
                    return null;
                }
            }
            """,
          """
            class Use {
                Object use() {
                    return FieldNameConstantsHandrolled3.Fields.field1 + FieldNameConstantsHandrolled3.Fields.alsoAField +
                           FieldNameConstantsHandrolled4.Fields.field2;
                }
            }
            """
        );
        assertThat(types)
          .contains("field alsoAField : int [final hasinit public static]\n")
          .contains("field field1 : java.lang.String [final hasinit public static] @@java.lang.SuppressWarnings")
          .contains("field thirdField : java.lang.String [final hasinit public static] @@java.lang.SuppressWarnings")
          // javac's default constructor from Java 9 on, as with Lombok, and Lombok's private one on Java 8
          .contains("method <constructor>() : FieldNameConstantsHandrolled3$Fields")
          .contains("field field2 : java.lang.String [final hasinit public static] @@java.lang.SuppressWarnings")
          .contains("method <constructor>(x: int) : FieldNameConstantsHandrolled4$Fields [private]\n")
          .doesNotContain("method <constructor>() : FieldNameConstantsHandrolled4$Fields");
    }

    @Test
    void fieldNameConstantsNested() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.FieldNameConstants;

            class Outer {
                @FieldNameConstants
                static class StaticNested {
                    String name;

                    static Fields fields() {
                        return null;
                    }
                }

                interface Holder {
                    @FieldNameConstants
                    class InInterface {
                        int count;
                    }
                }
            }
            """,
          """
            class Use {
                String use() {
                    return Outer.StaticNested.Fields.name + Outer.Holder.InInterface.Fields.count;
                }
            }
            """
        );
    }

    @Test
    void innerClassOfGenericOuter() {
        assertEmulationMatchesLombok(
          """
            import lombok.Setter;
            import lombok.With;
            import lombok.experimental.Accessors;
            import java.util.Map;

            class Outer<T> {
                @Accessors(chain = true)
                class Inner<U> {
                    @Setter private T t;
                    @Setter @With private final U u;
                    @Setter private Map.Entry<T, U> entry;

                    Inner(T t, U u, Map.Entry<T, U> entry) {
                        this.u = u;
                    }
                }
            }
            """,
          """
            class Use {
                Object use(Outer<String> o) {
                    Outer<String>.Inner<Integer> i = o.new Inner<Integer>("t", 1, null);
                    return i.setT("a").setEntry(null).withU(2);
                }
            }
            """
        );
    }

    @MinimumJava17
    @Test
    void records() {
        assertEmulationMatchesLombok(
          """
            import lombok.With;
            import lombok.experimental.FieldNameConstants;
            import lombok.experimental.WithBy;

            @With
            @FieldNameConstants
            record Point(int x, int y, String label) {
            }
            """,
          """
            import lombok.With;
            import lombok.Getter;

            record Named(@With String name, @Getter int age, @lombok.experimental.WithBy boolean active) {
            }
            """,
          """
            class Use {
                Object use(Point p, Named n) {
                    n.withName("n").withActiveBy(a -> !a).getAge();
                    return p.withX(1).withY(2).withLabel(Point.Fields.label);
                }
            }
            """
        );
    }
}
