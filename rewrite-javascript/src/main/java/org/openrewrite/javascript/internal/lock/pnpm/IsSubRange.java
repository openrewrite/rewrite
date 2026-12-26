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

import lombok.AllArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.semver.NodeSemver;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of @pnpm/hooks.read-package-hook src/isSubRange.ts (pnpm 11.28.13): whether a selector's range admits every
 * version another one does, both read as half-open intervals of releases and, by release, of prereleases.
 */
final class IsSubRange {

    private final List<Interval<long[]>> releaseIntervals = new ArrayList<>();
    private final Map<String, List<Interval<List<Object>>>> prereleaseIntervals = new LinkedHashMap<>();

    private IsSubRange() {
    }

    /**
     * {@code isSubRange}: every range lies in an absent or empty one, and one that is no range only in itself.
     */
    static boolean isSubRange(@Nullable String superRange, @Nullable String subRange, PnpmRelease release) {
        String broad = superRange == null ? "" : Js.trim(superRange);
        String narrow = subRange == null ? "" : Js.trim(subRange);
        if (broad.isEmpty()) {
            return true;
        }
        if (narrow.isEmpty()) {
            return false;
        }
        return release.underSemver(semver -> {
            NodeSemver.Options options = NodeSemver.Options.DEFAULT.release(semver);
            String broadRange = NodeSemver.validRange(broad, options);
            String narrowRange = NodeSemver.validRange(narrow, options);
            if (broadRange == null || narrowRange == null) {
                return broadRange == null && narrowRange == null && broad.equals(narrow);
            }
            return parseValidSemverRange(broadRange).covers(parseValidSemverRange(narrowRange));
        });
    }

    // semverIntervalsCover
    private boolean covers(IsSubRange sub) {
        if (!intervalsCover(releaseIntervals, sub.releaseIntervals, RELEASE_POINTS)) {
            return false;
        }
        for (Map.Entry<String, List<Interval<List<Object>>>> subIntervals : sub.prereleaseIntervals.entrySet()) {
            List<Interval<List<Object>>> domIntervals = prereleaseIntervals.get(subIntervals.getKey());
            if (domIntervals == null ||
                !intervalsCover(domIntervals, subIntervals.getValue(), IsSubRange::comparePrePoint)) {
                return false;
            }
        }
        return true;
    }

    private static IsSubRange parseValidSemverRange(String validRange) {
        List<Interval<long[]>> releaseRaw = new ArrayList<>();
        Map<String, List<Interval<List<Object>>>> prereleaseRaw = new LinkedHashMap<>();
        for (String conjunction : validRange.split("\\|\\|", -1)) {
            List<Comparison> comparators = new ArrayList<>();
            for (String comparator : conjunction.split(" ")) {
                if (!comparator.isEmpty() && !"*".equals(comparator)) {
                    comparators.add(Comparison.parse(comparator));
                }
            }
            Interval<long[]> releaseInterval = conjunctionReleaseInterval(comparators);
            if (releaseInterval != null) {
                releaseRaw.add(releaseInterval);
            }
            conjunctionPrereleaseIntervals(comparators).forEach((tupleKey, interval) ->
                    prereleaseRaw.computeIfAbsent(tupleKey, k -> new ArrayList<>()).add(interval));
        }
        IsSubRange range = new IsSubRange();
        range.releaseIntervals.addAll(coalesceIntervals(releaseRaw, RELEASE_POINTS));
        prereleaseRaw.forEach((tupleKey, intervals) -> range.prereleaseIntervals.put(tupleKey,
                coalesceIntervals(intervals, IsSubRange::comparePrePoint)));
        return range;
    }

    private static @Nullable Interval<long[]> conjunctionReleaseInterval(List<Comparison> comparators) {
        Interval<long[]> current = new Interval<>(new long[]{0, 0, 0}, null);
        for (Comparison comparator : comparators) {
            boolean prerelease = !comparator.prerelease.isEmpty();
            switch (comparator.operator) {
                case "":
                    if (prerelease) {
                        return null;
                    }
                    current.narrow(comparator.tuple, next(comparator.tuple), RELEASE_POINTS);
                    break;
                case ">":
                case ">=":
                    current.narrow(">".equals(comparator.operator) && !prerelease ? next(comparator.tuple) :
                            comparator.tuple, null, RELEASE_POINTS);
                    break;
                default:
                    current.narrow(null, "<=".equals(comparator.operator) && !prerelease ? next(comparator.tuple) :
                            comparator.tuple, RELEASE_POINTS);
            }
        }
        return current.isNonEmpty(RELEASE_POINTS) ? current : null;
    }

    private static long[] next(long[] tuple) {
        return new long[]{tuple[0], tuple[1], tuple[2] + 1};
    }

    private static Map<String, Interval<List<Object>>> conjunctionPrereleaseIntervals(List<Comparison> comparators) {
        TupleWindow window = new TupleWindow();
        Map<String, List<Comparison>> perTuple = new LinkedHashMap<>();
        for (Comparison comparator : comparators) {
            window.record(comparator);
            if (!comparator.prerelease.isEmpty()) {
                perTuple.computeIfAbsent(comparator.tuple[0] + "." + comparator.tuple[1] + "." + comparator.tuple[2],
                        k -> new ArrayList<>()).add(comparator);
            }
        }
        Map<String, Interval<List<Object>>> results = new LinkedHashMap<>();
        perTuple.forEach((tupleKey, bounds) -> {
            if (window.admits(bounds.get(0).tuple)) {
                Interval<List<Object>> interval = sameTuplePrereleaseInterval(bounds);
                if (interval.isNonEmpty(IsSubRange::comparePrePoint)) {
                    results.put(tupleKey, interval);
                }
            }
        });
        return results;
    }

    private static Interval<List<Object>> sameTuplePrereleaseInterval(List<Comparison> bounds) {
        Interval<List<Object>> current = new Interval<>(Collections.singletonList(0L), null);
        for (Comparison comparator : bounds) {
            List<Object> pre = comparator.prerelease;
            List<Object> nextPre = new ArrayList<>(pre);
            nextPre.add(0L);
            switch (comparator.operator) {
                case "":
                    current.narrow(pre, nextPre, IsSubRange::comparePrePoint);
                    break;
                case ">":
                case ">=":
                    current.narrow(">".equals(comparator.operator) ? nextPre : pre, null, IsSubRange::comparePrePoint);
                    break;
                default:
                    current.narrow(null, "<=".equals(comparator.operator) ? nextPre : pre,
                            IsSubRange::comparePrePoint);
            }
        }
        return current;
    }

    private static <P> List<Interval<P>> coalesceIntervals(List<Interval<P>> intervals, Comparator<P> compare) {
        List<Interval<P>> sorted = new ArrayList<>(intervals);
        sorted.sort((lhs, rhs) -> compare.compare(lhs.low, rhs.low));
        List<Interval<P>> merged = new ArrayList<>();
        for (Interval<P> next : sorted) {
            Interval<P> current = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (current != null && (current.high == null || compare.compare(next.low, current.high) <= 0)) {
                if (compareUpper(next.high, current.high, compare) > 0) {
                    current.high = next.high;
                }
            } else {
                merged.add(new Interval<>(next.low, next.high));
            }
        }
        return merged;
    }

    private static <P> boolean intervalsCover(List<Interval<P>> dom, List<Interval<P>> sub, Comparator<P> compare) {
        int domIndex = 0;
        for (Interval<P> subInterval : sub) {
            while (domIndex < dom.size() && dom.get(domIndex).high != null &&
                   compare.compare(dom.get(domIndex).high, subInterval.low) <= 0) {
                domIndex++;
            }
            if (domIndex == dom.size() || compare.compare(dom.get(domIndex).low, subInterval.low) > 0 ||
                compareUpper(subInterval.high, dom.get(domIndex).high, compare) > 0) {
                return false;
            }
        }
        return true;
    }

    private static <P> int compareUpper(@Nullable P lhs, @Nullable P rhs, Comparator<P> compare) {
        if (lhs == null || rhs == null) {
            return lhs == rhs ? 0 : lhs == null ? 1 : -1;
        }
        return compare.compare(lhs, rhs);
    }

    private static final Comparator<long[]> RELEASE_POINTS = Comparator.<long[]>comparingLong(p -> p[0])
            .thenComparingLong(p -> p[1]).thenComparingLong(p -> p[2]);

    private static int comparePrePoint(List<Object> lhs, List<Object> rhs) {
        int sharedLen = Math.min(lhs.size(), rhs.size());
        for (int i = 0; i < sharedLen; i++) {
            int diff = compareIdentifiers(Js.string(lhs.get(i)), Js.string(rhs.get(i)));
            if (diff != 0) {
                return diff;
            }
        }
        return lhs.size() - rhs.size();
    }

    // node-semver's compareIdentifiers: numeric identifiers as numbers, below any other
    private static int compareIdentifiers(String a, String b) {
        boolean anum = isNumeric(a);
        boolean bnum = isNumeric(b);
        if (anum && bnum) {
            return Double.compare(new BigDecimal(a).doubleValue(), new BigDecimal(b).doubleValue());
        }
        return anum ? -1 : bnum ? 1 : a.compareTo(b);
    }

    private static boolean isNumeric(String identifier) {
        return identifier.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    /**
     * A {@code semver.Comparator} other than the one any version satisfies.
     */
    @AllArgsConstructor
    private static final class Comparison {
        private final String operator;
        private final long[] tuple;
        private final List<Object> prerelease;

        private static Comparison parse(String comparator) {
            int start = 0;
            while ("<>=".indexOf(comparator.charAt(start)) >= 0) {
                start++;
            }
            String operator = comparator.substring(0, start);
            String version = comparator.substring(start);
            int dash = version.indexOf('-');
            String[] tuple = (dash < 0 ? version : version.substring(0, dash)).split("\\.");
            List<Object> prerelease = NodeSemver.prerelease(version, NodeSemver.Options.DEFAULT);
            return new Comparison("=".equals(operator) ? "" : operator,
                    new long[]{Long.parseLong(tuple[0]), Long.parseLong(tuple[1]), Long.parseLong(tuple[2])},
                    prerelease == null ? Collections.emptyList() : prerelease);
        }
    }

    @AllArgsConstructor
    private static final class Interval<P> {
        private P low;
        private @Nullable P high;

        private void narrow(@Nullable P floor, @Nullable P ceiling, Comparator<P> compare) {
            if (floor != null && compare.compare(low, floor) < 0) {
                low = floor;
            }
            if (ceiling != null && compareUpper(high, ceiling, compare) > 0) {
                high = ceiling;
            }
        }

        private boolean isNonEmpty(Comparator<P> compare) {
            return high == null || compare.compare(low, high) < 0;
        }
    }

    /**
     * The releases whose prereleases a conjunction can admit.
     */
    private static final class TupleWindow {
        private long @Nullable [] exclusiveFloor;
        private long @Nullable [] inclusiveFloor;
        private long @Nullable [] inclusiveCeiling;
        private boolean impossible;

        private void record(Comparison comparator) {
            boolean prerelease = !comparator.prerelease.isEmpty();
            switch (comparator.operator) {
                case "":
                    if (!prerelease) {
                        impossible = true;
                        return;
                    }
                    inclusiveFloor = raiseFloor(inclusiveFloor, comparator.tuple);
                    inclusiveCeiling = lowerCeiling(inclusiveCeiling, comparator.tuple);
                    break;
                case ">":
                case ">=":
                    if (prerelease) {
                        inclusiveFloor = raiseFloor(inclusiveFloor, comparator.tuple);
                    } else {
                        exclusiveFloor = raiseFloor(exclusiveFloor, comparator.tuple);
                    }
                    break;
                default:
                    inclusiveCeiling = lowerCeiling(inclusiveCeiling, comparator.tuple);
            }
        }

        private boolean admits(long[] target) {
            return !impossible &&
                   (exclusiveFloor == null || RELEASE_POINTS.compare(target, exclusiveFloor) > 0) &&
                   (inclusiveFloor == null || RELEASE_POINTS.compare(target, inclusiveFloor) >= 0) &&
                   (inclusiveCeiling == null || RELEASE_POINTS.compare(target, inclusiveCeiling) <= 0);
        }

        private static long[] raiseFloor(long @Nullable [] current, long[] candidate) {
            return current != null && RELEASE_POINTS.compare(current, candidate) >= 0 ? current : candidate;
        }

        private static long[] lowerCeiling(long @Nullable [] current, long[] candidate) {
            return current != null && RELEASE_POINTS.compare(current, candidate) <= 0 ? current : candidate;
        }
    }
}
