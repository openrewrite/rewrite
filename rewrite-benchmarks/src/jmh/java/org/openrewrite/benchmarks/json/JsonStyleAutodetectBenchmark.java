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
package org.openrewrite.benchmarks.json;

import org.openjdk.jmh.annotations.*;
import org.openrewrite.SourceFile;
import org.openrewrite.json.JsonParser;
import org.openrewrite.json.style.Autodetect;
import org.openrewrite.json.tree.Json;

import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
public class JsonStyleAutodetectBenchmark {
    private SourceFile document;

    @Setup
    public void setup() {
        StringBuilder json = new StringBuilder("[\n");
        for (int i = 0; i < 2400; i++) {
            if (i > 0) {
                json.append(",\n");
            }
            json.append("  {\n    \"item\": ").append(i)
                .append(",\n    \"nested\": {\n      \"active\": true,\n      \"count\": 2\n    }\n  }");
        }
        json.append("\n]\n");
        document = JsonParser.builder().build().parse(json.toString()).findFirst().orElseThrow();
        if (!(document instanceof Json.Document)) {
            throw new IllegalStateException("Could not parse the benchmark document");
        }
    }

    @Benchmark
    public Autodetect detectStyle() {
        return Autodetect.detector().sample(document).build();
    }
}
