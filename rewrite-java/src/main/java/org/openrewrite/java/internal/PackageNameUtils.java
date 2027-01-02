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
package org.openrewrite.java.internal;

import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JLeftPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Markers;

import static java.util.Collections.emptyList;
import static org.openrewrite.Tree.randomId;

public final class PackageNameUtils {

    /** A package segment diverged from the target: the package is definitively not a prefix. */
    private static final int NO_MATCH = -1;
    /** The name tree couldn't be interpreted; callers should fall back to a string comparison. */
    private static final int UNINTERPRETABLE = -2;

    private PackageNameUtils() {
    }

    /**
     * Returns the canonical dotted name of a package declaration (e.g. {@code "org.openrewrite.java"}).
     * <p>
     * The name is reconstructed by walking the declaration's name tree ({@link J.Identifier} /
     * {@link J.FieldAccess}) rather than printing it, which is comparatively expensive and requires a
     * {@link org.openrewrite.Cursor}. Any whitespace a source file may place around the {@code .}
     * separators is dropped, so the result is always a canonical fully qualified package name.
     *
     * @param pkg the package declaration
     * @return the dotted package name
     */
    public static String getPackageName(J.Package pkg) {
        return getName(pkg.getExpression());
    }

    /**
     * Renames a package, or a package that is the leading part of a package declaration's name. The segments both
     * names share stay as written, because in Scala a segment can open a package clause of its own, which makes the
     * members of the package around it visible.
     *
     * @param name    the name tree to rename
     * @param newName the dotted name to give it, which must not be empty
     * @return the name tree that reads as {@code newName}
     */
    public static Expression rename(Expression name, String newName) {
        if (name instanceof J.FieldAccess) {
            J.FieldAccess access = (J.FieldAccess) name;
            StringBuilder parent = new StringBuilder();
            if (appendName(access.getTarget(), parent)) {
                if (newName.startsWith(parent + ".")) {
                    String[] segments = newName.substring(parent.length() + 1).split("\\.");
                    Expression renamed = access.getSimpleName().equals(segments[0]) ? access :
                            access.withName(identifier(segments[0]).withPrefix(access.getName().getPrefix())).withType(null);
                    return appendSegments(renamed, segments);
                }
                String lastSegment = "." + access.getSimpleName();
                if (newName.endsWith(lastSegment)) {
                    String newParent = newName.substring(0, newName.length() - lastSegment.length());
                    return access.withTarget(rename(access.getTarget(), newParent));
                }
            }
        }
        String[] segments = newName.split("\\.");
        return appendSegments(identifier(segments[0]), segments).withPrefix(name.getPrefix());
    }

    /** Appends the segments after the first, which {@code name} ends in already. */
    private static Expression appendSegments(Expression name, String[] segments) {
        for (int i = 1; i < segments.length; i++) {
            name = new J.FieldAccess(randomId(), Space.EMPTY, Markers.EMPTY, name,
                    JLeftPadded.build(identifier(segments[i])), null);
        }
        return name;
    }

    private static J.Identifier identifier(String segment) {
        return new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), segment, null, null);
    }

    /**
     * Whether the package declaration's name is a prefix of {@code fullyQualifiedName} at a package
     * boundary — e.g. package {@code a.b} matches {@code a.b.C} but not {@code a.bc.C}. Useful as a
     * cheap pre-filter for "could a type named {@code fullyQualifiedName} be declared in this file?".
     * <p>
     * The package name tree is matched against {@code fullyQualifiedName} segment by segment without
     * building an intermediate string, short-circuiting as soon as a segment diverges.
     *
     * @param pkg                 the package declaration
     * @param fullyQualifiedName  the dotted name to test the package against
     * @return whether the package name is a package-boundary prefix of {@code fullyQualifiedName}
     */
    public static boolean isPrefixOf(J.Package pkg, String fullyQualifiedName) {
        int matched = matchPrefix(pkg.getExpression(), fullyQualifiedName);
        if (matched == UNINTERPRETABLE) {
            // Fall back to the string form to preserve behavior for exotic expression shapes.
            return fullyQualifiedName.startsWith(getPackageName(pkg) + ".");
        }
        return matched != NO_MATCH;
    }

    private static boolean appendName(Expression expression, StringBuilder name) {
        if (expression instanceof J.Identifier) {
            name.append(((J.Identifier) expression).getSimpleName());
            return true;
        } else if (expression instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) expression;
            if (!appendName(fieldAccess.getTarget(), name)) {
                return false;
            }
            name.append('.').append(fieldAccess.getSimpleName());
            return true;
        }
        return false;
    }

    /**
     * Returns the canonical dotted name of a name expression such as an import's qualifier, built
     * from its {@link J.Identifier} and {@link J.FieldAccess} parts. Whitespace and comments around
     * the {@code .} separators are dropped.
     *
     * @param name an identifier or field access chain
     * @return the dotted name
     */
    public static String getName(Expression name) {
        StringBuilder sb = new StringBuilder();
        if (appendName(name, sb)) {
            return sb.toString();
        }
        // Fallback for an unexpected expression shape (e.g. J.Unknown in unparseable source).
        return nameByPrinting(name);
    }

    /**
     * Matches the package described by {@code expression} against the leading segments of
     * {@code fullyQualifiedName}, returning the offset just past the matched prefix (including its
     * trailing {@code '.'}), or {@link #NO_MATCH} / {@link #UNINTERPRETABLE}. The name tree is
     * structured outermost-first, so recursion descends to the leftmost segment and matches on the way
     * back up, comparing in left-to-right order without building an intermediate string.
     */
    private static int matchPrefix(Expression expression, String fullyQualifiedName) {
        String segment;
        int start;
        if (expression instanceof J.Identifier) {
            segment = ((J.Identifier) expression).getSimpleName();
            start = 0;
        } else if (expression instanceof J.FieldAccess) {
            J.FieldAccess fieldAccess = (J.FieldAccess) expression;
            start = matchPrefix(fieldAccess.getTarget(), fullyQualifiedName);
            if (start < 0) {
                return start; // propagate no-match / uninterpretable
            }
            segment = fieldAccess.getSimpleName();
        } else {
            return UNINTERPRETABLE;
        }
        int end = start + segment.length();
        if (end < fullyQualifiedName.length() &&
                fullyQualifiedName.charAt(end) == '.' &&
                fullyQualifiedName.regionMatches(start, segment, 0, segment.length())) {
            return end + 1;
        }
        return NO_MATCH;
    }

    private static String nameByPrinting(Expression expression) {
        return expression.printTrimmed(new JavaPrinter<>()).replaceAll("\\s", "");
    }
}
