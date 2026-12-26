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
package org.openrewrite.ipc.http;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HttpSenderTest {

    @Test
    void responseHeadersAreFoundWhateverTheirCase() {
        Map<String, List<String>> received = new LinkedHashMap<>();
        // HttpURLConnection has the status line under a null name
        received.put(null, List.of("HTTP/1.1 200 OK"));
        received.put("content-length", List.of("42"));
        received.put("Set-Cookie", List.of("a=1"));
        received.put("set-cookie", List.of("b=2"));

        Map<String, List<String>> headers = new HttpSender.Response(200, null, received, () -> {
        }).getHeaders();

        assertThat(headers.get("Content-Length")).containsExactly("42");
        assertThat(headers.get("SET-COOKIE")).containsExactly("a=1", "b=2");
        assertThat(headers.get(null)).containsExactly("HTTP/1.1 200 OK");
    }
}
