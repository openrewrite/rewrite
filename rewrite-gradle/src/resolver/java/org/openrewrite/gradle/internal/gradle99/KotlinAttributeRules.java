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
package org.openrewrite.gradle.internal.gradle99;

import org.gradle.api.attributes.*;

import java.util.*;

import static java.util.Arrays.asList;

/**
 * The attribute rules the Kotlin Gradle plugin adds to a project's schema, which decide what Kotlin's configurations
 * accept. They follow the plugin's {@code KotlinUsages} and {@code KotlinPlatformType} from 1.9, which accept the
 * deprecated {@code -jars} usages too, and the same rules otherwise in 2.x.
 */
final class KotlinAttributeRules {

    static final String PLATFORM_TYPE = "org.jetbrains.kotlin.platform.type";

    private static final String KOTLIN_API = "kotlin-api";
    private static final String KOTLIN_RUNTIME = "kotlin-runtime";
    private static final String KOTLIN_METADATA = "kotlin-metadata";
    private static final String KOTLIN_CINTEROP = "kotlin-cinterop";
    private static final String JAVA_API = "java-api";
    private static final String JAVA_RUNTIME = "java-runtime";
    private static final String JAVA_API_JARS = "java-api-jars";
    private static final String JAVA_RUNTIME_JARS = "java-runtime-jars";
    private static final String JAVA_RUNTIME_CLASSES = "java-runtime-classes";
    private static final String JAVA_RUNTIME_RESOURCES = "java-runtime-resources";

    private static final Set<String> KOTLIN_USAGES = new HashSet<>(asList(KOTLIN_API, KOTLIN_RUNTIME));
    private static final List<String> JAVA_USAGES_FOR_METADATA = asList(JAVA_API_JARS, JAVA_API, JAVA_RUNTIME_JARS, JAVA_RUNTIME);

    private KotlinAttributeRules() {
    }

    static void apply(AttributesSchema schema) {
        schema.attribute(Usage.USAGE_ATTRIBUTE, strategy -> {
            strategy.getCompatibilityRules().add(UsageCompatibility.class);
            strategy.getDisambiguationRules().add(UsageDisambiguation.class);
            strategy.getCompatibilityRules().add(CinteropCompatibility.class);
            strategy.getDisambiguationRules().add(CinteropDisambiguation.class);
            strategy.getCompatibilityRules().add(MetadataCompatibility.class);
            strategy.getDisambiguationRules().add(MetadataDisambiguation.class);
        });
        schema.attribute(Attribute.of(PLATFORM_TYPE, String.class), strategy -> {
            strategy.getCompatibilityRules().add(PlatformTypeCompatibility.class);
            strategy.getDisambiguationRules().add(PlatformTypeDisambiguation.class);
        });
    }

    private static Set<String> names(MultipleCandidatesDetails<Usage> details) {
        Set<String> names = new LinkedHashSet<>();
        for (Usage usage : details.getCandidateValues()) {
            if (usage != null) {
                names.add(usage.getName());
            }
        }
        return names;
    }

    private static void choose(MultipleCandidatesDetails<Usage> details, String name) {
        for (Usage usage : details.getCandidateValues()) {
            if (usage != null && name.equals(usage.getName())) {
                details.closestMatch(usage);
                return;
            }
        }
    }

    private static @org.jspecify.annotations.Nullable String name(@org.jspecify.annotations.Nullable Usage usage) {
        return usage == null ? null : usage.getName();
    }

    /**
     * Kotlin consumers can take plain Java libraries.
     */
    public static class UsageCompatibility implements AttributeCompatibilityRule<Usage> {
        @Override
        public void execute(CompatibilityCheckDetails<Usage> details) {
            String consumer = name(details.getConsumerValue());
            String producer = name(details.getProducerValue());
            if (KOTLIN_API.equals(consumer) && (JAVA_API.equals(producer) || JAVA_API_JARS.equals(producer)) ||
                KOTLIN_USAGES.contains(consumer) && (JAVA_RUNTIME.equals(producer) || JAVA_RUNTIME_JARS.equals(producer))) {
                details.compatible();
            }
        }
    }

    public static class UsageDisambiguation implements AttributeDisambiguationRule<Usage> {
        @Override
        public void execute(MultipleCandidatesDetails<Usage> details) {
            Set<String> candidates = names(details);
            if (candidates.equals(new HashSet<>(asList(KOTLIN_RUNTIME, KOTLIN_API)))) {
                choose(details, KOTLIN_RUNTIME);
            }
            List<String> javaApi = asList(JAVA_API, JAVA_API_JARS);
            List<String> javaRuntime = asList(JAVA_RUNTIME_JARS, JAVA_RUNTIME);
            if (javaApi.stream().anyMatch(candidates::contains) && javaRuntime.stream().anyMatch(candidates::contains) &&
                KOTLIN_USAGES.stream().noneMatch(candidates::contains)) {
                String consumer = name(details.getConsumerValue());
                if (KOTLIN_API.equals(consumer) || javaApi.contains(consumer)) {
                    javaApi.stream().filter(candidates::contains).findFirst().ifPresent(n -> choose(details, n));
                } else if (consumer == null || KOTLIN_RUNTIME.equals(consumer) || javaRuntime.contains(consumer)) {
                    javaRuntime.stream().filter(candidates::contains).findFirst().ifPresent(n -> choose(details, n));
                }
            }
            if (candidates.contains(JAVA_RUNTIME_CLASSES) && candidates.contains(JAVA_RUNTIME_RESOURCES) &&
                candidates.contains(KOTLIN_RUNTIME)) {
                choose(details, KOTLIN_RUNTIME);
            }
        }
    }

    public static class CinteropCompatibility implements AttributeCompatibilityRule<Usage> {
        @Override
        public void execute(CompatibilityCheckDetails<Usage> details) {
            String producer = name(details.getProducerValue());
            if (KOTLIN_CINTEROP.equals(name(details.getConsumerValue())) &&
                (KOTLIN_API.equals(producer) || JAVA_API.equals(producer) || JAVA_RUNTIME.equals(producer))) {
                details.compatible();
            }
        }
    }

    public static class CinteropDisambiguation implements AttributeDisambiguationRule<Usage> {
        @Override
        public void execute(MultipleCandidatesDetails<Usage> details) {
            if (KOTLIN_CINTEROP.equals(name(details.getConsumerValue()))) {
                Set<String> candidates = names(details);
                for (String preferred : asList(KOTLIN_CINTEROP, KOTLIN_API, JAVA_API)) {
                    if (candidates.contains(preferred)) {
                        choose(details, preferred);
                        return;
                    }
                }
            }
        }
    }

    /**
     * A consumer of Kotlin metadata can take Kotlin API and plain Java libraries.
     */
    public static class MetadataCompatibility implements AttributeCompatibilityRule<Usage> {
        @Override
        public void execute(CompatibilityCheckDetails<Usage> details) {
            String producer = name(details.getProducerValue());
            if (KOTLIN_METADATA.equals(name(details.getConsumerValue())) &&
                (KOTLIN_API.equals(producer) || JAVA_USAGES_FOR_METADATA.contains(producer))) {
                details.compatible();
            }
        }
    }

    public static class MetadataDisambiguation implements AttributeDisambiguationRule<Usage> {
        @Override
        public void execute(MultipleCandidatesDetails<Usage> details) {
            if (KOTLIN_METADATA.equals(name(details.getConsumerValue()))) {
                Set<String> candidates = names(details);
                List<String> preferred = new ArrayList<>(asList(KOTLIN_METADATA, KOTLIN_API));
                preferred.addAll(JAVA_USAGES_FOR_METADATA);
                for (String name : preferred) {
                    if (candidates.contains(name)) {
                        choose(details, name);
                        return;
                    }
                }
            }
        }
    }

    /**
     * Android consumers take JVM libraries, and a common consumer takes any platform when no metadata is published.
     */
    public static class PlatformTypeCompatibility implements AttributeCompatibilityRule<String> {
        @Override
        public void execute(CompatibilityCheckDetails<String> details) {
            if ("jvm".equals(details.getProducerValue()) && "androidJvm".equals(details.getConsumerValue()) ||
                "common".equals(details.getConsumerValue())) {
                details.compatible();
            }
        }
    }

    public static class PlatformTypeDisambiguation implements AttributeDisambiguationRule<String> {
        @Override
        public void execute(MultipleCandidatesDetails<String> details) {
            String consumer = details.getConsumerValue();
            Set<String> candidates = details.getCandidateValues();
            if (consumer != null && candidates.contains(consumer)) {
                details.closestMatch(consumer);
            } else if (consumer == null && candidates.contains("androidJvm") && candidates.contains("jvm")) {
                details.closestMatch("jvm");
            } else if (candidates.contains("common") && !candidates.contains("jvm") && !candidates.contains("androidJvm")) {
                details.closestMatch("common");
            }
        }
    }
}
