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
package org.openrewrite.java.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Incubating;
import org.openrewrite.java.JavaTypeSignatureBuilder;
import org.openrewrite.java.tree.JavaType;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Factory for constructing {@link JavaType} instances during parsing.
 * <p>
 * Two method families correspond to two construction shapes:
 * <ol>
 *   <li><b>{@code compute*} &mdash; stub-then-initialize.</b> The factory
 *       constructs a stub, registers it in the cache, then runs a
 *       {@link Consumer} that populates the stub via {@code unsafeSet}.
 *       Registering before the initializer runs is what makes recursive
 *       resolution during the initializer safe &mdash; reserved for types
 *       whose construction graph can recurse back to the same key:
 *       <ul>
 *         <li>{@link #computeClass} &mdash; Java's class graph is mutually
 *             recursive ({@code Foo extends Bar; Bar.field is Foo}).</li>
 *         <li>{@link #computeParameterized} &mdash; F-bounded polymorphism
 *             ({@code Comparable<T extends Comparable<T>>}) and Kotlin
 *             parameterized self-refs.</li>
 *         <li>{@link #computeGenericTypeVariable} &mdash; type variable
 *             bounds can reference the variable itself
 *             ({@code <T extends Comparable<T>>}).</li>
 *         <li>{@link #computeMultiCatch} &mdash; a union's alternative can
 *             declare a member of that same union
 *             ({@code class Node { def next: Node | Null }}).</li>
 *       </ul></li>
 *   <li><b>{@code *For} &mdash; atomic build.</b> The caller supplies a
 *       {@link Supplier} that returns a fully-constructed instance; the
 *       factory caches and returns it. No half-built object is ever
 *       observable through the cache. Used for variants without self-recursion
 *       on the same key: {@link #methodFor}, {@link #variableFor},
 *       {@link #arrayFor}, {@link #intersectionFor}.</li>
 * </ol>
 * <p>
 * Parser code that needs a canonical identity-stable {@link JavaType.Class}
 * for an FQN that has no Symbol/AST node (synthesized JVM facades, library
 * placeholders, etc.) should call {@link #computeClass} with an empty
 * initializer. There is no separate "lookup" surface &mdash; the absence of
 * richer attribution is signaled at the call site by an empty initializer.
 *
 * <h2>Key formats</h2>
 *
 * Two distinct keying schemes coexist; mixing them within one factory lifetime
 * is a caller bug.
 * <ul>
 *   <li><b>FQN keys</b> &mdash; {@link #computeClass} is keyed on the
 *       fully-qualified name (e.g. {@code java.util.List},
 *       {@code com.acme.Outer$Inner} for nested types). Universal across
 *       languages: every parser maps a {@link JavaType.Class} to its FQN the
 *       same way. The {@code fqn} value is exactly what
 *       {@link JavaType.FullyQualified#getFullyQualifiedName()} returns.</li>
 *   <li><b>Signature keys</b> &mdash; every other {@code compute*} and
 *       {@code *For} method accepts an opaque {@code signature} string. The
 *       signature must uniquely identify the type within a single factory
 *       lifetime, and callers must obtain it from a
 *       {@link JavaTypeSignatureBuilder} consistent with the rest of the
 *       parser session. Different parsers produce different signature shapes
 *       (e.g. {@link JvmsTypeSignatureBuilder} for javac-driven Java parsing
 *       vs. per-language builders for Groovy/Kotlin/Scala/reflection); the
 *       factory does not inspect the format, but signatures from different
 *       builders are NOT interchangeable across one parser session's cache.
 *       The canonical reference shapes are documented on
 *       {@link JavaTypeSignatureBuilder}: e.g. methods
 *       {@code com.MyThing{name=add,return=void,parameters=[Integer]}},
 *       variables {@code com.MyThing{name=MY_FIELD}}, generics
 *       {@code Generic{U extends java.lang.Comparable}}, parameterizeds
 *       {@code java.util.List<java.util.List<Integer>>}, arrays
 *       {@code Integer[]}.</li>
 * </ul>
 */
@Incubating(since = "8.82.0")
public interface JavaTypeFactory {

    // ---------------------------------------------------------------------
    // Stub-then-initialize ({@code compute*})
    //
    // For types whose construction graph can recurse back to the same key.
    // The factory registers a stub in the cache BEFORE the initializer runs
    // so recursive lookups during initialization see the partial instance
    // instead of looping. The initializer typically ends by calling
    // {@code unsafeSet} to populate the stub's remaining fields.
    // ---------------------------------------------------------------------

    /**
     * Cache-or-build for a fully-attributed {@link JavaType.Class}.
     * <p>
     * If a Class is already cached for {@code fqn}, the cached instance is
     * returned and {@code initializer} does not run. Otherwise a stub is
     * constructed with {@code flags} and {@code kind}, registered in the
     * cache, and the initializer runs to populate the remaining fields
     * (typically via {@link JavaType.Class#unsafeSet}).
     * {@code flags} and {@code kind} are the caller's best knowledge before
     * loading the class, and the initializer may overwrite them.
     *
     * @param fqn the fully-qualified name of the class, in the form
     *            {@link JavaType.FullyQualified#getFullyQualifiedName()} returns.
     */
    JavaType.Class computeClass(String fqn, long flags,
                                JavaType.FullyQualified.Kind kind,
                                Consumer<JavaType.Class> initializer);

    /**
     * {@link #computeClass(String, long, JavaType.FullyQualified.Kind, Consumer)} for a class whose source the parser
     * knows. A factory that also serves classes from elsewhere, as a dependency's, can tell by it a class one of the
     * parsed sources declares from another of the same name. The default ignores it.
     *
     * @param source the path of the {@link org.openrewrite.Parser.Input} that declares the class, or null for a
     *               class the compiler read from a class file or a library.
     */
    @Incubating(since = "8.125.0")
    default JavaType.Class computeClass(String fqn, long flags,
                                        JavaType.FullyQualified.Kind kind,
                                        @Nullable Path source,
                                        Consumer<JavaType.Class> initializer) {
        return computeClass(fqn, flags, kind, initializer);
    }

    /**
     * Cache-or-build for {@link JavaType.Parameterized}. The initializer's
     * recursive {@code type(...)} calls on type arguments can re-encounter the
     * same signature (e.g. F-bounded polymorphism, Kotlin parameterized
     * self-refs). The pre-registered stub lets those recursive lookups
     * observe a usable partially-populated instance rather than re-entering
     * the builder and looping. The initializer typically seeds the stub with
     * its raw class via {@link JavaType.Parameterized#unsafeSet} before
     * resolving type arguments.
     *
     * @param signature an opaque per-factory key from
     *                  {@link JavaTypeSignatureBuilder#parameterizedSignature}
     *                  &mdash; canonical shape
     *                  {@code java.util.List<java.util.List<Integer>>}.
     */
    JavaType.Parameterized computeParameterized(String signature,
                                                Consumer<JavaType.Parameterized> initializer);

    /**
     * Cache-or-build for {@link JavaType.GenericTypeVariable}. Type variable
     * bounds can reference the variable itself &mdash; e.g.
     * {@code <T extends Comparable<T>>} where {@code T}'s upper bound is a
     * {@link JavaType.Parameterized} that references {@code T} itself.
     * Pre-registering the stub before the initializer runs makes the
     * recursive lookup find the stub instead of looping.
     *
     * @param signature an opaque per-factory key from
     *                  {@link JavaTypeSignatureBuilder#genericSignature}
     *                  &mdash; canonical shape
     *                  {@code Generic{U extends java.lang.Comparable}}
     *                  (covariant) or {@code Generic{U super java.lang.Comparable}}
     *                  (contravariant).
     */
    JavaType.GenericTypeVariable computeGenericTypeVariable(
            String signature, String name,
            JavaType.GenericTypeVariable.Variance variance,
            Consumer<JavaType.GenericTypeVariable> initializer);

    /**
     * Cache-or-build for {@link JavaType.MultiCatch}, which also describes a union type.
     * Mapping an alternative can reach the same union again, as a member of the
     * alternative's class, so the stub is registered before the initializer runs.
     *
     * @param signature an opaque per-factory key from a {@link JavaTypeSignatureBuilder}
     *                  built from the union's alternatives.
     */
    JavaType.MultiCatch computeMultiCatch(String signature,
                                          Consumer<JavaType.MultiCatch> initializer);

    /**
     * Cache-or-build for {@link JavaType.Package}, so every class of a package shares one. A package's annotation
     * can be a class of that same package, which refers back to it, so the stub is cached before the initializer runs.
     *
     * @param signature an opaque per-factory key from {@link JavaTypeSignatureBuilder#packageSignature}.
     */
    @Incubating(since = "8.134.0")
    default JavaType.Package computePackage(String signature, String fqn,
                                            Consumer<JavaType.Package> initializer) {
        JavaType.Package stub = new JavaType.Package(fqn, (List<JavaType.FullyQualified>) null);
        initializer.accept(stub);
        return stub;
    }

    /**
     * Build for {@link JavaType.Method} with cycle-breaking on the same key.
     * Unlike {@link #variableFor}/{@link #arrayFor}/{@link #intersectionFor},
     * a method's attribution can recurse back to its own signature: an
     * annotation-element method whose own annotations reference an annotation
     * whose element is that same method (the Spring {@code @AliasFor} shape &mdash;
     * {@code value()} is annotated {@code @AliasFor}, and {@code @AliasFor}'s
     * element is {@code value()}). So this mirrors {@link #computeClass}:
     * {@code stub} constructs the bare instance from non-recursive header fields,
     * which is cached <em>before</em> {@code initializer} runs the (possibly
     * self-referential) attribution onto that same instance. A re-entrant lookup
     * on the same signature then hits the cached stub instead of recursing &mdash;
     * the signature and cache are the cycle-breaker, the same way they are for
     * {@link #computeClass}.
     *
     * @param signature   an opaque per-factory key from a {@link JavaTypeSignatureBuilder}
     *                    &mdash; canonical shape
     *                    {@code com.MyThing{name=add,return=void,parameters=[Integer]}}.
     * @param stub        constructs the bare method from non-recursive header fields
     *                    (name, flags, parameter names, default value, declared
     *                    formal type names); must not resolve any type that could
     *                    recurse to this signature.
     * @param initializer populates the cached stub's recursive attribution
     *                    (declaring type, return type, parameter types, thrown
     *                    exceptions, annotations) via {@code unsafeSet}.
     */
    JavaType.Method methodFor(String signature, Supplier<JavaType.Method> stub,
                              Consumer<JavaType.Method> initializer);

    // ---------------------------------------------------------------------
    // Atomic build ({@code *For})
    //
    // For types without self-recursion on the same key. The supplier
    // constructs the instance fully before the factory caches it; no
    // half-built object is ever observable through the cache.
    // ---------------------------------------------------------------------

    /**
     * Atomic build for {@link JavaType.Variable}.
     *
     * @param signature an opaque per-factory key from a {@link JavaTypeSignatureBuilder}
     *                  &mdash; canonical shape {@code com.MyThing{name=MY_FIELD}}.
     */
    JavaType.Variable variableFor(String signature, Supplier<JavaType.Variable> builder);

    /**
     * Atomic build for {@link JavaType.Array}.
     *
     * @param signature an opaque per-factory key from
     *                  {@link JavaTypeSignatureBuilder#arraySignature}
     *                  &mdash; canonical shape {@code Integer[]}.
     */
    JavaType.Array arrayFor(String signature, Supplier<JavaType.Array> builder);

    /**
     * Atomic build for {@link JavaType.Intersection}.
     *
     * @param signature an opaque per-factory key from a {@link JavaTypeSignatureBuilder}
     *                  built from the intersection's component bounds.
     */
    JavaType.Intersection intersectionFor(String signature,
                                          Supplier<JavaType.Intersection> builder);
}
