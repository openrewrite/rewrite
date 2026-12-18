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

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombok;

/**
 * {@code @Delegate}, which the emulation does once javac has entered the class, since it needs types.
 */
class LombokEmulationDelegateTest {

    @Test
    void rejectsPrimitiveDelegate() {
        assertEmulationMatchesLombok(
          """
            class Wrapper {
                @lombok.experimental.Delegate int value;
                @lombok.experimental.Delegate(excludes = int.class) Runnable task;
            }
            """
        );
    }

    @Test
    void rejectsRecursiveDelegation() {
        assertEmulationMatchesLombok(
          "class Wrapper { @lombok.experimental.Delegate Inner inner; }",
          "class Inner { @lombok.experimental.Delegate Runnable task; }"
        );
    }

    @Test
    void delegateCopiedToAGetterByOnMethod() {
        assertEmulationMatchesLombok(
          """
            class Task {
                @lombok.Getter(onMethod_ = @lombok.experimental.Delegate)
                private Runnable task;

                void go() { run(); }
            }
            """
        );
    }

    @Test
    void interfaceField() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.Delegate;

            class Task implements Runnable {
                @Delegate private final Runnable runnable = () -> {};
            }
            """,
          """
            class Use {
                void use(Task t) {
                    t.run();
                }
            }
            """
        );
    }

    @Test
    void genericTypeIsSubstituted() {
        assertEmulationMatchesLombok(
          """
            import java.util.ArrayList;
            import java.util.Collection;
            import lombok.experimental.Delegate;

            class Names {
                @Delegate private final Collection<String> names = new ArrayList<>();
            }
            """,
          """
            import java.util.Arrays;

            class Use {
                boolean use(Names n) {
                    n.add("a");
                    n.addAll(Arrays.asList("b", "c"));
                    String[] all = n.toArray(new String[0]);
                    return n.contains("a") && n.iterator().next().isEmpty() && all.length == n.size();
                }
            }
            """
        );
    }

    @Test
    void typeParameterOfTheClass() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.experimental.Delegate;

            class Wrapper<T extends Number> {
                @Delegate private List<T> items;
            }
            """,
          """
            class Use {
                Integer use(Wrapper<Integer> w) {
                    w.add(1);
                    return w.get(0);
                }
            }
            """
        );
    }

    @Test
    void typesAndExcludes() {
        assertEmulationMatchesLombok(
          """
            import java.util.ArrayList;
            import java.util.Collection;
            import lombok.experimental.Delegate;

            public class DelegationExample {
                private interface SimpleCollection {
                    boolean add(String item);
                    boolean remove(Object item);
                }

                @Delegate(types = SimpleCollection.class)
                private final Collection<String> collection = new ArrayList<>();
            }
            """,
          """
            import java.util.ArrayList;
            import java.util.Collection;
            import lombok.experimental.Delegate;

            class ExcludesDelegateExample {
                long counter = 0L;

                private interface Add {
                    boolean add(String x);
                    boolean addAll(Collection<? extends String> x);
                }

                @Delegate(excludes = Add.class)
                private final Collection<String> collection = new ArrayList<>();

                public boolean add(String item) {
                    counter++;
                    return collection.add(item);
                }

                public boolean addAll(Collection<? extends String> col) {
                    counter += col.size();
                    return collection.addAll(col);
                }
            }
            """,
          """
            class Use {
                void use(DelegationExample d, ExcludesDelegateExample e) {
                    d.add("s");
                    d.remove("s");
                    e.add("s");
                    e.clear();
                    e.isEmpty();
                }
            }
            """
        );
    }

    @Test
    void severalTypes() {
        assertEmulationMatchesLombok(
          """
            import java.io.Closeable;
            import java.io.IOException;
            import lombok.experimental.Delegate;

            class Resource {
                interface Named {
                    String name();
                }

                interface Both extends Closeable, Named {
                }

                @Delegate(types = {Closeable.class, Named.class})
                private Both both;
            }
            """,
          """
            import java.io.IOException;

            class Use {
                String use(Resource r) throws IOException {
                    r.close();
                    return r.name();
                }
            }
            """
        );
    }

    @Test
    void userMethodSuppressesDelegate() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import lombok.experimental.Delegate;

            class Guarded {
                @Delegate private List<String> list;

                public boolean add(String s) {
                    return s != null && list.add(s);
                }

                public int size() {
                    return 0;
                }
            }
            """,
          """
            class Use {
                int use(Guarded g) {
                    g.add("a");
                    g.add(0, "b");
                    return g.size() + g.indexOf("a");
                }
            }
            """
        );
    }

    @Test
    void generatedGetterSuppressesDelegate() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.experimental.Delegate;

            class Holder {
                interface Inner {
                    String getValue();
                    int count();
                }

                @Getter private String value;

                @Delegate
                private Inner inner;
            }
            """,
          """
            class Use {
                String use(Holder h) {
                    return h.getValue() + h.count();
                }
            }
            """
        );
    }

    /**
     * Lombok's {@code @Getter} moves {@code @Delegate} from the field to the getter it generates, which then
     * delegates.
     */
    @Test
    void getterAndDelegateOnOneField() {
        String dump = assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.experimental.Delegate;

            class Holder {
                interface Inner {
                    String name();
                    int count();
                }

                @Getter
                @Delegate
                private Inner inner;
            }
            """,
          """
            class Use {
                String use(Holder h) {
                    return h.name() + h.count() + h.getInner();
                }
            }
            """
        );
        assertThat(dump)
          .contains("  field inner : Holder$Inner [private] @@lombok.Getter\n")
          .contains("  method getInner() : Holder$Inner [public] @@lombok.experimental.Delegate @")
          .contains("  method name() : java.lang.String [public]")
          .contains("  call name -> Holder{name=name,return=java.lang.String,parameters=[]}");
    }

    /**
     * {@code @Getter} on the type, or {@code @Data}, moves {@code @Delegate} too, but not when the class has a getter
     * of its own, so that no getter is generated and the field keeps it.
     */
    @Test
    void getterAndDelegateWithExplicitGetter() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;
            import lombok.experimental.Delegate;

            @Getter
            class Holder {
                interface Inner {
                    String name();
                }

                interface Other {
                    int count();
                }

                @Delegate
                private Inner inner;

                @Delegate
                private Other other;

                public Other getOther() {
                    return other;
                }
            }
            """,
          """
            class Use {
                String use(Holder h) {
                    return h.name() + h.count() + h.getInner() + h.getOther();
                }
            }
            """
        );
    }

    @Test
    void typeDeclaredInAnotherSource() {
        assertEmulationMatchesLombok(
          """
            package com.example;

            import java.io.IOException;
            import java.util.List;

            public interface Store<K> {
                <V extends Comparable<V>> V get(K key, Class<V> type) throws IOException;
                void put(K key, Object... values);
                @Deprecated
                List<? extends K> keys();
                static Store<String> empty() {
                    return null;
                }
            }
            """,
          """
            package com.example;

            import lombok.experimental.Delegate;

            public class CachedStore {
                @Delegate
                private final Store<String> store = Store.empty();
            }
            """,
          """
            package com.example;

            import java.io.IOException;

            class Use {
                Integer use(CachedStore c) throws IOException {
                    c.put("a", 1, 2);
                    c.keys().size();
                    return c.get("a", Integer.class);
                }
            }
            """
        );
    }

    @Test
    void noArgMethod() {
        assertEmulationMatchesLombok(
          """
            import lombok.experimental.Delegate;

            abstract class OnMethod {
                public interface Bar {
                    void bar(java.util.ArrayList<java.lang.String> list);
                }

                @Delegate
                public abstract Bar getBar();
            }
            """,
          """
            import java.util.ArrayList;

            class Use {
                void use(OnMethod o) {
                    o.bar(new ArrayList<>());
                }
            }
            """
        );
    }

    @Test
    void twoDelegatesShareNoMethod() {
        assertEmulationMatchesLombok(
          """
            import java.util.List;
            import java.util.Set;
            import lombok.experimental.Delegate;

            class Both {
                @Delegate private List<String> list;
                @Delegate private Set<String> set;
            }
            """,
          """
            class Use {
                boolean use(Both b) {
                    return b.add("x") && b.get(0) != null;
                }
            }
            """
        );
    }

    @Test
    void staticFieldIsLeftAlone() {
        String source = """
          import lombok.experimental.Delegate;

          class Static {
              @Delegate private static Runnable runnable;
          }
          """;
        assertEmulationMatchesLombok(source);
    }
}
