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
package org.openrewrite.maven.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class UriPasswordsTest {

    @CsvSource(delimiter = '|', textBlock = """
      https://ci:s3cret@nexus.example.org/repo         | https://ci@nexus.example.org/repo
      https://ci:s3cret@nexus.example.org:8443/repo    | https://ci@nexus.example.org:8443/repo
      https://ci:p@ss@nexus.example.org/repo           | https://ci@nexus.example.org/repo
      https://ci:s3/cr?e#t@nexus.example.org/repo      | https://ci@nexus.example.org/repo
      https://ci:s3cret@nexus.example.org              | https://ci@nexus.example.org
      https://ci:@nexus.example.org/repo               | https://ci@nexus.example.org/repo
      https://ci@nexus.example.org/repo                | https://ci@nexus.example.org/repo
      https://nexus.example.org/repo                   | https://nexus.example.org/repo
      https://nexus.example.org:8443/repo              | https://nexus.example.org:8443/repo
      https://nexus.example.org:8443/repo/@scope/x     | https://nexus.example.org:8443/repo/@scope/x
      https://nexus.example.org/repo/a:b@c             | https://nexus.example.org/repo/a:b@c
      ${repo.url}                                      | ${repo.url}
      file:///home/user/.m2/repository                 | file:///home/user/.m2/repository
      """)
    @ParameterizedTest
    void redact(String uri, String expected) {
        assertThat(UriPasswords.redact(uri)).isEqualTo(expected);
    }

    @Test
    void redactAllUrlsInText() {
        assertThat(UriPasswords.redactAll("""
          <url>https://a:one@first.example.org/</url>
          <url>http://b:t/wo@second.example.org</url>
          <host>proxy.example.org</host>
          """))
          .isEqualTo("""
            <url>https://a@first.example.org/</url>
            <url>http://b@second.example.org</url>
            <host>proxy.example.org</host>
            """);
    }
}
