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
import {posixPath} from "../source-path";
import {isRecord} from "../util";
import {allDependencyScopes, DependencyScope} from "./node-resolution-result";

/** Whether any segment of `path` is `node_modules`, which `my_node_modules` is not. */
export function inNodeModules(path: string): boolean {
    return posixPath(path).split('/').includes('node_modules');
}

/** Whether `path` names a project's own `package.json`, rather than one inside `node_modules`. */
export function isPackageJson(path: string): boolean {
    const posix = posixPath(path);
    return posix.slice(posix.lastIndexOf('/') + 1) === 'package.json' && !inNodeModules(posix);
}

/**
 * The version range `manifest` declares for `packageName`, from the first of `scopes` that
 * declares it as a string.
 */
export function declaredRange(
    manifest: unknown,
    packageName: string,
    scopes: readonly DependencyScope[] = allDependencyScopes
): string | undefined {
    if (!isRecord(manifest)) {
        return undefined;
    }
    for (const scope of scopes) {
        const dependencies = manifest[scope];
        const range = isRecord(dependencies) ? dependencies[packageName] : undefined;
        if (typeof range === 'string') {
            return range;
        }
    }
    return undefined;
}
