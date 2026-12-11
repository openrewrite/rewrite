/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.toml;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.toml.Assertions.toml;

class ChangeTableRowValueTest implements RewriteTest {

    @DocumentExample
    @Test
    void changeValueInMatchingRow() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "package.contributors",
            "name",
            "Alice Smith",
            null,
            "email",
            "\"alice.new@example.com\"",
            null
          )),
          toml(
            """
              [[package.contributors]]
              name = "Alice Smith"
              email = "alice@example.com"

              [[package.contributors]]
              name = "Bob Johnson"
              email = "bob@example.com"
              """,
            """
              [[package.contributors]]
              name = "Alice Smith"
              email = "alice.new@example.com"

              [[package.contributors]]
              name = "Bob Johnson"
              email = "bob@example.com"
              """
          )
        );
    }

    @Test
    void changeValueWithRegexMatch() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "users",
            "email",
            ".*@example\\.com",
            true,
            "active",
            "false",
            null
          )),
          toml(
            """
              [[users]]
              name = "Alice"
              email = "alice@example.com"
              active = true

              [[users]]
              name = "Bob"
              email = "bob@company.org"
              active = true
              """,
            """
              [[users]]
              name = "Alice"
              email = "alice@example.com"
              active = false

              [[users]]
              name = "Bob"
              email = "bob@company.org"
              active = true
              """
          )
        );
    }

    @Test
    void changeNumericValue() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "dependencies",
            "name",
            "lib-a",
            null,
            "version",
            "\"2.0.0\"",
            null
          )),
          toml(
            """
              [[dependencies]]
              name = "lib-a"
              version = "1.0.0"

              [[dependencies]]
              name = "lib-b"
              version = "1.5.0"
              """,
            """
              [[dependencies]]
              name = "lib-a"
              version = "2.0.0"

              [[dependencies]]
              name = "lib-b"
              version = "1.5.0"
              """
          )
        );
    }

    @Test
    void changeBooleanValue() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "plugins",
            "name",
            "plugin-a",
            null,
            "enabled",
            "false",
            null
          )),
          toml(
            """
              [[plugins]]
              name = "plugin-a"
              enabled = true

              [[plugins]]
              name = "plugin-b"
              enabled = true
              """,
            """
              [[plugins]]
              name = "plugin-a"
              enabled = false

              [[plugins]]
              name = "plugin-b"
              enabled = true
              """
          )
        );
    }

    @Test
    void noChangeWhenNoMatch() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "team",
            "name",
            "NonExistent",
            null,
            "role",
            "\"manager\"",
            null
          )),
          toml(
            """
              [[team]]
              name = "Alice"
              role = "developer"

              [[team]]
              name = "Bob"
              role = "developer"
              """
          )
        );
    }

    @Test
    void changeMultipleMatchingRows() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "servers",
            "type",
            "web",
            null,
            "port",
            "8080",
            null
          )),
          toml(
            """
              [[servers]]
              name = "server-1"
              type = "web"
              port = 80

              [[servers]]
              name = "server-2"
              type = "database"
              port = 5432

              [[servers]]
              name = "server-3"
              type = "web"
              port = 443
              """,
            """
              [[servers]]
              name = "server-1"
              type = "web"
              port = 8080

              [[servers]]
              name = "server-2"
              type = "database"
              port = 5432

              [[servers]]
              name = "server-3"
              type = "web"
              port = 8080
              """
          )
        );
    }

    @Test
    void noChangeWhenValueAlreadyMatches() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "config",
            "name",
            "setting-a",
            null,
            "value",
            "\"enabled\"",
            null
          )),
          toml(
            """
              [[config]]
              name = "setting-a"
              value = "enabled"

              [[config]]
              name = "setting-b"
              value = "disabled"
              """
          )
        );
    }

    @Test
    void removePropertyWhenNewValueIsNull() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "package.contributors",
            "name",
            "Alice Smith",
            null,
            "role",
            null,
            null
          )),
          toml(
            """
              [[package.contributors]]
              name = "Alice Smith"
              email = "alice@example.com"
              role = "maintainer"

              [[package.contributors]]
              name = "Bob Johnson"
              email = "bob@example.com"
              role = "contributor"
              """,
            """
              [[package.contributors]]
              name = "Alice Smith"
              email = "alice@example.com"

              [[package.contributors]]
              name = "Bob Johnson"
              email = "bob@example.com"
              role = "contributor"
              """
          )
        );
    }

    @Test
    void doesNotChangeValueInDifferentTable() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue(
            "package.contributors",
            "name",
            "Alice Smith",
            null,
            "email",
            "\"alice.new@example.com\"",
            null
          )),
          toml(
            """
              [[package.contributors]]
              name = "Alice Smith"
              email = "alice@example.com"

              [[package.maintainers]]
              name = "Alice Smith"
              email = "alice@example.com"

              [[team.members]]
              name = "Alice Smith"
              email = "alice@example.com"
              """,
            """
              [[package.contributors]]
              name = "Alice Smith"
              email = "alice.new@example.com"

              [[package.maintainers]]
              name = "Alice Smith"
              email = "alice@example.com"

              [[team.members]]
              name = "Alice Smith"
              email = "alice@example.com"
              """
          )
        );
    }

    @Test
    void keepTheKeyAsWrittenAndAligned() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("bin", "name", "cli", null, "path", "\"src/main.rs\"", null)),
          toml(
            """
              [[bin]]
              name    = "cli"
              "path"  = "src/cli.rs" # entry point
              """,
            """
              [[bin]]
              name    = "cli"
              "path"  = "src/main.rs" # entry point
              """
          )
        );
    }

    @Test
    void addPropertyTheRowDoesNotHaveWhenAsked() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("package.contributors", "name", "Alice", null, "email", "\"alice@example.com\"", true)),
          toml(
            """
              [[package.contributors]]
              name = "Alice"

              [[package.contributors]]
              name = "Bob"
              """,
            """
              [[package.contributors]]
              name = "Alice"
              email = "alice@example.com"

              [[package.contributors]]
              name = "Bob"
              """
          )
        );
    }

    @Test
    void doNotAddAMissingPropertyByDefault() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("package.contributors", "name", "Alice", null, "email", "\"alice@example.com\"", null)),
          toml(
            """
              [[package.contributors]]
              name = "Alice"
              """
          )
        );
    }

    @Test
    void doNotAddAPropertyTheRowHasAsAnArray() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("package.contributors", "name", "Alice", null, "roles", "[\"dev\"]", true)),
          toml(
            """
              [[package.contributors]]
              name = "Alice"
              roles = ["dev"]
              """
          )
        );
    }

    @Test
    void valueThatIsNotTomlBecomesAString() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", false, "version", "2.0.0", null)),
          toml(
            """
              [[pkg]]
              name = "a"
              version = "1.0.0"
              """,
            """
              [[pkg]]
              name = "a"
              version = "2.0.0"
              """
          )
        );
    }

    @Test
    void addADottedPropertyKeyAsADottedKey() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "meta.url", "\"https://example.com\"", true)),
          toml(
            """
              [[pkg]]
              name = "a"
              """,
            """
              [[pkg]]
              name = "a"
              meta.url = "https://example.com"
              """
          )
        );
    }

    @Test
    void doNotAddAPropertyAnInlineTableHolds() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("package", "name", "a", null, "source.registry", "\"new\"", true)),
          toml(
            """
              [[package]]
              name = "a"
              source = { registry = "x" }
              """
          )
        );
    }

    @Test
    void changeAPropertyQuotedInTheOption() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "\"my key\"", "2", true)),
          toml(
            """
              [[pkg]]
              name = "a"
              "my key" = 1
              """,
            """
              [[pkg]]
              name = "a"
              "my key" = 2
              """
          )
        );
    }

    @Test
    void changeADottedPropertyWrittenWithQuotes() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "meta.url", "\"new\"", true)),
          toml(
            """
              [[pkg]]
              name = "a"
              meta."url" = "u"
              """,
            """
              [[pkg]]
              name = "a"
              meta."url" = "new"
              """
          )
        );
    }

    @Test
    void doNotAddAPropertyASubtableOfTheRowHolds() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "meta.url", "\"new\"", true)),
          toml(
            """
              [[pkg]]
              name = "a"
              [pkg.meta]
              url = "u"

              [[pkg]]
              name = "b"
              """
          )
        );
    }

    @Test
    void addADottedPropertyBesideAnotherInTheSameTable() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "meta.url", "\"new\"", true)),
          toml(
            """
              [[pkg]]
              name = "a"
              meta.home = "h"
              """,
            """
              [[pkg]]
              name = "a"
              meta.home = "h"
              meta.url = "new"
              """
          )
        );
    }

    @Test
    void addAValueThatIsNotTomlAsAString() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "version", "2.0.0", true)),
          toml(
            """
              [[pkg]]
              name = "a"
              """,
            """
              [[pkg]]
              name = "a"
              version = "2.0.0"
              """
          )
        );
    }

    @Test
    void commentOnTheLastLineStaysOnIt() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTableRowValue("pkg", "name", "a", null, "x", "1", true)),
          toml(
            """
              [[pkg]]
              name = "a" # lead
              """,
            """
              [[pkg]]
              name = "a" # lead
              x = 1
              """
          )
        );
    }
}
