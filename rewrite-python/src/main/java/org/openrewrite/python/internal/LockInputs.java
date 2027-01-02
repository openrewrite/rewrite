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
package org.openrewrite.python.internal;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.LockFileRegeneration.Failure;
import org.openrewrite.python.internal.LockFileRegeneration.Kind;
import org.openrewrite.python.internal.LockFileRegeneration.Reason;

/**
 * What a lock engine reads from a manifest: its typed projection, or why the engine cannot read it.
 */
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class LockInputs<P> {
    @Nullable
    P projection;

    @Nullable
    Failure failure;

    public static <P> LockInputs<P> of(P projection) {
        return new LockInputs<>(projection, null);
    }

    public static <P> LockInputs<P> failed(Failure failure) {
        return new LockInputs<>(null, failure);
    }

    public static <P> LockInputs<P> unreadable(String detail) {
        return failed(new Failure(Kind.PM_REJECTS, Reason.MALFORMED_MANIFEST, null, null, detail));
    }
}
