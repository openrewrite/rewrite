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
package org.openrewrite.javascript.internal.lock;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * What pnpm and Bun read of a patch file, in place of its text: the sha256 pnpm records of it. Bun asks only whether
 * it is empty.
 */
public final class PatchDigest {

    // no patch starts so, as a diff is text
    private static final String PREFIX = "\0sha256:";

    private PatchDigest() {
    }

    public static String of(String patch) {
        return patch.isEmpty() ? patch : PREFIX + hex(patch);
    }

    /**
     * The hex sha256 pnpm records of {@code patch}, its text with CRLF read as LF, or {@link #of} it, below which a
     * patch Yarn Berry reads too goes on.
     */
    public static String hex(String patch) {
        if (patch.startsWith(PREFIX)) {
            int end = patch.indexOf('\n');
            return patch.substring(PREFIX.length(), end < 0 ? patch.length() : end);
        }
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256")
                    .digest(patch.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8))) {
                hex.append(Character.forDigit(b >> 4 & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
