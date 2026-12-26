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
package org.openrewrite.benchmarks.java;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static java.util.Collections.emptyList;

/**
 * {@link MethodMatcher#matches(JavaType.Method)} with {@code matchOverrides}, on calls whose name and parameter count
 * match, so each case reaches the declaring-type check. Run with {@code -prof gc} for the bytes allocated per call.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(2)
@State(Scope.Benchmark)
public class MethodMatcherOverrideBenchmark {

    @Param({
            "direct:java.util.ArrayList add(..):add",
            "overrideHit:java.util.Collection add(..):add",
            "overrideMiss:java.util.Collection trimToSize():trimToSize",
            "inherited:java.util.AbstractList size():size",
            "noSupertypeMatch:java.util.Collection *(..):length",
            "objectWildcard:java.lang.Object *(..):add",
            "objectHit:java.lang.Object equals(java.lang.Object):equals"
    })
    String matchCase;

    MethodMatcher matcher;
    JavaType.Method method;

    @Setup
    public void setup(Blackhole blackhole) {
        Map<String, JavaType.Method> calls = calls();
        String[] parts = matchCase.split(":");
        matcher = new MethodMatcher(parts[1], true);
        method = calls.get(parts[2]);
        if (method == null) {
            throw new IllegalStateException("No attributed invocation of " + parts[2]);
        }
        warmUpWithMixedTypes(calls, blackhole);
    }

    @Benchmark
    public boolean matches() {
        return matcher.matches(method);
    }

    private static Map<String, JavaType.Method> calls() {
        J.CompilationUnit cu = JavaParser.fromJavaVersion().build()
                .parse("import java.util.ArrayList; " +
                       "class A { void m(ArrayList<String> l, String s) { " +
                       "l.add(\"x\"); l.trimToSize(); l.size(); l.equals(l); s.length(); } }")
                .findFirst().map(J.CompilationUnit.class::cast).orElseThrow(IllegalStateException::new);
        Map<String, JavaType.Method> calls = new HashMap<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                calls.put(mi.getSimpleName(), mi.getMethodType());
                return mi;
            }
        }.visit(cu, 0);
        return calls;
    }

    /**
     * A recipe run sees declaring types of several classes, parameterized and ShallowClass supertypes among them.
     * Matching all of them first keeps the JIT from compiling the measured call for one class of type only.
     */
    private static void warmUpWithMixedTypes(Map<String, JavaType.Method> calls, Blackhole blackhole) {
        JavaType.Class shallowSub = new JavaType.Class(null, 1L, "a.Sub", JavaType.FullyQualified.Kind.Class,
                null, JavaType.ShallowClass.build("b.Base"), null, null, null, null, null);
        List<JavaType.Method> methods = new ArrayList<>(calls.values());
        methods.add(new JavaType.Method(null, 1L, shallowSub, "add", null, null,
                emptyList(), emptyList(), emptyList(), emptyList(), null));
        List<MethodMatcher> matchers = new ArrayList<>();
        for (String pattern : new String[]{"java.util.Collection *(..)", "java.util.AbstractList *(..)",
                "java.lang.Object *(..)", "b.Base *(..)", "java.lang.CharSequence *(..)"}) {
            matchers.add(new MethodMatcher(pattern, true));
        }
        for (int i = 0; i < 20_000; i++) {
            for (MethodMatcher m : matchers) {
                for (JavaType.Method method : methods) {
                    blackhole.consume(m.matches(method));
                }
            }
        }
    }
}
