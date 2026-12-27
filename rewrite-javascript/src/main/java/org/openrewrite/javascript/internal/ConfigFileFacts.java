/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript.internal;

import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.ConfigFile;
import org.openrewrite.javascript.internal.lock.IniFile;
import org.openrewrite.javascript.internal.lock.PatchDigest;
import org.openrewrite.javascript.internal.lock.YamlFile;
import org.openrewrite.javascript.internal.lock.berry.PatchFile;
import org.openrewrite.javascript.internal.lock.bun.BunfigFile;
import org.openrewrite.javascript.internal.lock.bun.DotEnvFile;
import org.openrewrite.javascript.internal.lock.pnpm.Json5Manifest;
import org.openrewrite.javascript.internal.lock.yarnclassic.YarnrcFile;

import java.nio.file.Path;
import java.util.Objects;

/**
 * What a package manager reads of a file besides manifests and locks (.npmrc, .yarnrc.yml, pnpm-workspace.yaml), as
 * its parser reads it, kept in place of the file's text.
 */
@EqualsAndHashCode(of = "digest")
final class ConfigFileFacts {
    private final ConfigFile file;

    /**
     * A digest of what is read, so a change of a comment alone is none.
     */
    @Getter(AccessLevel.PACKAGE)
    private final String digest;

    private ConfigFileFacts(ConfigFile file) {
        this.file = file;
        this.digest = NodeDependencyScan.digest(String.valueOf(file.print()));
    }

    static ConfigFileFacts of(Path path, String text) {
        return new ConfigFileFacts(parse(path, text));
    }

    private static ConfigFile parse(Path path, String text) {
        String name = String.valueOf(path.getFileName());
        if (name.endsWith(".patch")) {
            return PatchFile.parse(text);
        }
        if (".yarnrc.yml".equals(name)) {
            return YamlFile.parseYarnrc(text, yaml -> PackageJsonHelper.parseYaml(path, yaml));
        }
        if (name.endsWith(".yml") || name.endsWith(".yaml")) {
            return YamlFile.parse(text, yaml -> PackageJsonHelper.parseYaml(path, yaml));
        }
        switch (name) {
            case ".yarnrc":
                return YarnrcFile.parse(text);
            case "bunfig.toml":
                return BunfigFile.parse(text);
            case "package.json5":
                return Json5Manifest.parse(text);
            default:
                return name.startsWith(".env") ? DotEnvFile.parse(text) : IniFile.parse(text);
        }
    }

    /**
     * What is read, printed for a package manager to read, or null for a file it takes as one the host could not read.
     */
    @Nullable String print() {
        return file.print();
    }

    /**
     * These facts, of a patch, with only what pnpm and Bun read of it; Yarn Berry applies the patch itself.
     */
    ConfigFileFacts withoutPatchEffects() {
        String digest = PatchDigest.of(Objects.requireNonNull(file.print()));
        return new ConfigFileFacts(() -> digest);
    }
}
