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

import org.openrewrite.jgit.diff.Edit;
import org.openrewrite.jgit.diff.EditList;
import org.openrewrite.jgit.diff.HistogramDiff;
import org.openrewrite.jgit.diff.RawText;
import org.openrewrite.jgit.diff.RawTextComparator;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * What a regeneration changes of a lock: the lines it replaces, each with what replaces them. The next cycle writes the
 * lock in hand with it in place of resolving the same edit again.
 */
final class LockDelta {

    private final List<Change> changes = new ArrayList<>();

    private LockDelta() {
    }

    static LockDelta between(String before, String after) {
        RawText from = new RawText(before.getBytes(StandardCharsets.UTF_8));
        RawText to = new RawText(after.getBytes(StandardCharsets.UTF_8));
        EditList edits = new HistogramDiff().diff(RawTextComparator.DEFAULT, from, to);
        LockDelta delta = new LockDelta();
        int[] starts = lineStarts(before);
        int[] startsAfter = lineStarts(after);
        for (Edit edit : edits) {
            // offsets in the text, as its last line may end without a newline
            delta.changes.add(new Change(starts[edit.getBeginA()], starts[edit.getEndA()],
                    after.substring(startsAfter[edit.getBeginB()], startsAfter[edit.getEndB()])));
        }
        return delta;
    }

    /**
     * {@code before}, the text the delta was made from, as the regeneration leaves it.
     */
    String applyTo(String before) {
        StringBuilder after = new StringBuilder(before.length() + 1024);
        int at = 0;
        for (Change change : changes) {
            after.append(before, at, change.from).append(change.text);
            at = change.to;
        }
        return after.append(before, at, before.length()).toString();
    }

    // where each line starts, and the text's end
    private static int[] lineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        for (int at = 0; at < text.length(); ) {
            starts.add(at);
            int newline = text.indexOf('\n', at);
            at = newline < 0 ? text.length() : newline + 1;
        }
        starts.add(text.length());
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private static final class Change {
        final int from;
        final int to;
        final String text;

        Change(int from, int to, String text) {
            this.from = from;
            this.to = to;
            this.text = text;
        }
    }
}
