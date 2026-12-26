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
import {Tree} from "./tree";

/** `path` with every `\` replaced by `/`, and nothing else changed. */
export function posixPath(path: string): string {
    return path.replace(/\\/g, '/');
}

/**
 * `path` in POSIX form with its `.` and `..` segments resolved and empty segments dropped, so
 * `./a//b/../c/` becomes `a/c`. A `..` with nothing left to climb out of is kept.
 */
export function normalizePath(path: string): string {
    const segments: string[] = [];
    for (const segment of posixPath(path).split('/')) {
        if (segment === '' || segment === '.') {
            continue;
        }
        if (segment === '..' && segments.length > 0 && segments[segments.length - 1] !== '..') {
            segments.pop();
        } else {
            segments.push(segment);
        }
    }
    return segments.join('/');
}

/** The directory of a POSIX `path`, without a trailing `/`: `a/b` for `a/b/c.json`, `''` for `c.json`. */
export function directoryOf(path: string): string {
    const slash = path.lastIndexOf('/');
    return slash < 0 ? '' : path.slice(0, slash);
}

/**
 * The directory of a POSIX `path` with its trailing `/`: `a/b/` for `a/b/c.json`, `''` for `c.json`,
 * so that `path.startsWith(prefix)` and `prefix + relative` need no special case for the root.
 */
export function directoryPrefixOf(path: string): string {
    return path.slice(0, path.lastIndexOf('/') + 1);
}

/** The `sourcePath` of `tree` in POSIX form, or `undefined` where it has none. */
export function sourcePathOf(tree: Tree | undefined): string | undefined {
    const sourcePath = (tree as { sourcePath?: unknown } | undefined)?.sourcePath;
    return typeof sourcePath === 'string' ? posixPath(sourcePath) : undefined;
}
