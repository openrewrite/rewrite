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

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/resolving.local-resolver src/hostFilesystem.ts (pnpm 11.29.0): which specifiers name a place of the
 * file system pnpm runs on. {@code isDeclaredPrefix} tells a named registry's one-letter name from a drive's.
 */
final class HostFilesystem {

    private static final Pattern NOT_A_PACKAGE_NAMES_START = Pattern.compile("^[._~]");

    private HostFilesystem() {
    }

    /**
     * Whether a specifier of the importer at {@code importerDir}, {@code .} at the workspace root, names a place
     * outside the workspace.
     */
    static boolean isHostFilesystemSpecifier(String specifier, String importerDir,
                                             Predicate<String> isDeclaredPrefix) {
        if (hasLocalFileProtocol(specifier) || stripPackageNameFromLocalSpec(specifier) != null) {
            return true;
        }
        String workspaceSuffix = stripAsciiCasePrefix(specifier, "workspace:");
        if (workspaceSuffix != null) {
            return workspaceSpecEscapesRoot(workspaceSuffix, importerDir);
        }
        String npmAlias = stripAsciiCasePrefix(specifier, "npm:");
        if (npmAlias != null) {
            return npmAliasWrapsLocalProtocol(npmAlias);
        }
        if (PackageRequester.isDriveLetterPrefix(specifier)) {
            return isDrivePath(specifier, isDeclaredPrefix);
        }
        return isUnambiguousBarePath(specifier) || !specifier.contains(":") && isUnprefixedLocalPath(specifier);
    }

    /**
     * Whether a specifier a package that is not local declares names a place of the file system, a {@code workspace:}
     * path too.
     */
    static boolean isNonLocalFilesystemSubdepSpec(String specifier, Predicate<String> isDeclaredPrefix) {
        String peeled = peelNpmAlias(specifier);
        if (hasNonLocalForbiddenProtocol(peeled) || stripPackageNameFromLocalSpec(peeled) != null) {
            return true;
        }
        String workspaceSuffix = stripAsciiCasePrefix(peeled, "workspace:");
        if (workspaceSuffix != null) {
            return isWorkspaceFilesystemSuffix(workspaceSuffix, isDeclaredPrefix);
        }
        if (PackageRequester.isDriveLetterPrefix(peeled)) {
            return isDrivePath(peeled, isDeclaredPrefix);
        }
        return PackageRequester.barePathIsUnambiguous(peeled) || isUnambiguousBarePath(peeled) ||
               !peeled.contains(":") && isUnprefixedLocalPath(peeled);
    }

    private static boolean isDrivePath(String specifier, Predicate<String> isDeclaredPrefix) {
        return specifier.startsWith("/", 2) || specifier.startsWith("\\", 2) ||
               !isDeclaredPrefix.test(specifier.substring(0, 1));
    }

    /**
     * Whether a path relative to {@code importerDir} leaves the workspace root.
     */
    static boolean escapesWorkspaceRoot(String importerDir, String relPath) {
        if (isTildePath(relPath) || isRootedOrWindowsPath(relPath)) {
            return true;
        }
        int initialDepth = importerDepth(importerDir);
        return initialDepth < 0 || climbsAboveDepth(relPath, initialDepth);
    }

    /**
     * The local specifier after the {@code <name>@} of a specifier written as a package key, null where it is none.
     */
    static @Nullable String stripPackageNameFromLocalSpec(String specifier) {
        int atIndex = specifier.indexOf('@', specifier.startsWith("@") ? 1 : 0);
        if (atIndex < 1) {
            return null;
        }
        String name = specifier.substring(0, atIndex);
        int slashCount = name.length() - name.replace("/", "").length();
        boolean isPackageName = slashCount == (name.startsWith("@") ? 1 : 0) && !name.endsWith("/") &&
                                !NOT_A_PACKAGE_NAMES_START.matcher(name).find() && !name.contains(":") &&
                                !name.contains("\\");
        String rest = specifier.substring(atIndex + 1);
        return isPackageName && hasNonLocalForbiddenProtocol(rest) ? rest : null;
    }

    private static String peelNpmAlias(String specifier) {
        String current = specifier;
        for (int depth = 0; depth < 8; depth++) {
            String aliased = stripAsciiCasePrefix(current, "npm:");
            if (aliased == null) {
                break;
            }
            int atIndex = aliased.lastIndexOf('@');
            if (atIndex < 1) {
                break;
            }
            current = aliased.substring(atIndex + 1);
        }
        return current;
    }

    private static boolean hasNonLocalForbiddenProtocol(String specifier) {
        return hasLocalFileProtocol(specifier) || stripAsciiCasePrefix(specifier, "path:") != null;
    }

    private static boolean hasLocalFileProtocol(String specifier) {
        return stripAsciiCasePrefix(specifier, "file:") != null || stripAsciiCasePrefix(specifier, "link:") != null ||
               stripAsciiCasePrefix(specifier, "git+file:") != null;
    }

    private static boolean npmAliasWrapsLocalProtocol(String aliased) {
        int atIndex = aliased.lastIndexOf('@');
        return atIndex >= 1 && hasLocalFileProtocol(aliased.substring(atIndex + 1));
    }

    private static boolean isTildeDirPrefix(String value) {
        return value.startsWith("~/") || value.startsWith("~\\");
    }

    private static boolean isTildePath(String value) {
        return "~".equals(value) || isTildeDirPrefix(value);
    }

    private static boolean isWorkspaceFilesystemSuffix(String suffix, Predicate<String> isDeclaredPrefix) {
        if (isTildeDirPrefix(suffix) || suffix.startsWith(".") || isRootedOrWindowsPath(suffix)) {
            return true;
        }
        String aliasVersion = splitWorkspaceAliasVersion(suffix);
        return aliasVersion != null && !"~".equals(aliasVersion) &&
               isNonLocalFilesystemSubdepSpec(aliasVersion, isDeclaredPrefix);
    }

    private static @Nullable String splitWorkspaceAliasVersion(String suffix) {
        if (suffix.isEmpty() || suffix.startsWith(".") || suffix.startsWith("_") || suffix.startsWith("/")) {
            return null;
        }
        int atIndex = suffix.indexOf('@', 1);
        return atIndex == -1 ? null : suffix.substring(atIndex + 1);
    }

    private static boolean workspaceSpecEscapesRoot(String suffix, String importerDir) {
        if (isTildeDirPrefix(suffix) || suffix.contains("\\") || PackageRequester.isDriveLetterPrefix(suffix)) {
            return true;
        }
        return (suffix.startsWith(".") || suffix.startsWith("/")) && escapesWorkspaceRoot(importerDir, suffix);
    }

    private static boolean isRootedOrWindowsPath(String relPath) {
        return relPath.startsWith("/") || relPath.contains("\\") || PackageRequester.isDriveLetterPrefix(relPath);
    }

    private static boolean climbsAboveDepth(String relPath, int initialDepth) {
        int depth = initialDepth;
        for (String segment : relPath.split("/", -1)) {
            depth = applyPathSegment(depth, segment);
            if (depth < 0) {
                return true;
            }
        }
        return false;
    }

    private static int applyPathSegment(int depth, String segment) {
        if (segment.isEmpty() || ".".equals(segment)) {
            return depth;
        }
        return "..".equals(segment) ? depth - 1 : depth + 1;
    }

    private static int importerDepth(String importerDir) {
        if (isTildePath(importerDir) || isRootedOrWindowsPath(importerDir)) {
            return -1;
        }
        int depth = 0;
        for (String segment : importerDir.split("/", -1)) {
            depth = applyPathSegment(depth, segment);
            if (depth < 0) {
                return -1;
            }
        }
        return depth;
    }

    private static boolean isUnambiguousBarePath(String specifier) {
        return specifier.startsWith(".") || specifier.startsWith("/") || specifier.startsWith("\\") ||
               isTildeDirPrefix(specifier);
    }

    private static boolean isUnprefixedLocalPath(String specifier) {
        int hashIndex = specifier.indexOf('#');
        String pathPart = hashIndex == -1 ? specifier : specifier.substring(0, hashIndex);
        if (pathPart.contains("\\")) {
            return true;
        }
        if (!pathPart.contains("/") || pathPart.startsWith("@")) {
            return false;
        }
        String[] segments = pathPart.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return segments.length >= 3;
    }

    private static @Nullable String stripAsciiCasePrefix(String specifier, String prefix) {
        return specifier.length() >= prefix.length() &&
               specifier.substring(0, prefix.length()).toLowerCase(Locale.ROOT).equals(prefix) ?
                specifier.substring(prefix.length()) : null;
    }
}
