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
package org.openrewrite.javascript.internal.lock.pnpm;

import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateLockfile.ts (pnpm 11.18.0): an update made to a
 * copy of the lock, kept only where the projects are up to date with it and its resolutions verify.
 */
final class TryFastUpdateLockfile {

    private TryFastUpdateLockfile() {
    }

    static boolean tryFastUpdateLockfile(LockfileObject lockfile, Predicate<LockfileObject> update,
                                         Predicate<LockfileObject> isLockfileUpToDate,
                                         Consumer<LockfileObject> verifyLockfile) {
        LockfileObject candidate = lockfile.copy();
        if (!update.test(candidate)) {
            return false;
        }
        if (!isLockfileUpToDate.test(candidate)) {
            return false;
        }
        verifyLockfile.accept(candidate);
        lockfile.setImporters(candidate.getImporters());
        lockfile.setPackages(candidate.getPackages());
        lockfile.setRest(candidate.getRest());
        return true;
    }
}
