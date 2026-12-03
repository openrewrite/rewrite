/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.json.tree;

import lombok.*;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.CommentService;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.TreeShapeValidationService;
import org.openrewrite.json.JsonVisitor;
import org.openrewrite.json.internal.JsonPrinter;
import org.openrewrite.json.internal.JsonTreeShapeValidationService;
import org.openrewrite.json.service.JsonCommentService;
import org.openrewrite.marker.Markers;

import java.lang.ref.WeakReference;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface Json extends Tree {

    @SuppressWarnings("unchecked")
    @Override
    default <R extends Tree, P> R accept(TreeVisitor<R, P> v, P p) {
        //noinspection DataFlowIssue
        return (R) acceptJson(v.adapt(JsonVisitor.class), p);
    }

    default <P> @Nullable Json acceptJson(JsonVisitor<P> v, P p) {
        return v.defaultValue(this, p);
    }

    @Override
    default <P> boolean isAcceptable(TreeVisitor<?, P> v, P p) {
        return v.isAdaptableTo(JsonVisitor.class);
    }

    Space getPrefix();

    <J extends Json> J withPrefix(Space prefix);

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class Array implements JsonValue {
        @Nullable
        @NonFinal
        transient WeakReference<Padding> padding;

        @Getter
        @With
        @EqualsAndHashCode.Include
        UUID id;

        @Getter
        @With
        Space prefix;

        @Getter
        @With
        Markers markers;

        List<JsonRightPadded<JsonValue>> values;

        public List<JsonValue> getValues() {
            return JsonRightPadded.getElements(values);
        }

        public Array withValues(List<JsonValue> values) {
            return getPadding().withValues(JsonRightPadded.withElements(this.values, values));
        }

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitArray(this, p);
        }

        public Padding getPadding() {
            Padding p;
            if (this.padding == null) {
                p = new Padding(this);
                this.padding = new WeakReference<>(p);
            } else {
                p = this.padding.get();
                if (p == null || p.t != this) {
                    p = new Padding(this);
                    this.padding = new WeakReference<>(p);
                }
            }
            return p;
        }

        @RequiredArgsConstructor
        public static class Padding {
            private final Array t;

            public List<JsonRightPadded<JsonValue>> getValues() {
                return t.values;
            }

            public Array withValues(List<JsonRightPadded<JsonValue>> values) {
                return t.values == values ? t : new Array(t.id, t.prefix, t.markers, values);
            }
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    class Document implements Json, SourceFile {
        @Getter
        @With
        @EqualsAndHashCode.Include
        UUID id;

        @Getter
        @With
        Path sourcePath;

        @Getter
        @With
        Space prefix;

        @Getter
        @With
        Markers markers;

        @Nullable // for backwards compatibility
        @Getter
        @With(AccessLevel.PRIVATE)
        String charsetName;

        @With
        @Getter
        boolean charsetBomMarked;

        @With
        @Getter
        @Nullable
        Checksum checksum;

        @With
        @Getter
        @Nullable
        FileAttributes fileAttributes;

        @Override
        public Charset getCharset() {
            return charsetName == null ? StandardCharsets.UTF_8 : Charset.forName(charsetName);
        }

        @SuppressWarnings("unchecked")
        @Override
        public Json.Document withCharset(Charset charset) {
            return withCharsetName(charset.name());
        }

        @Getter
        @With
        JsonValue value;

        @Getter
        @With
        Space eof;

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitDocument(this, p);
        }

        @Override
        public <P> TreeVisitor<?, PrintOutputCapture<P>> printer(Cursor cursor) {
            return new JsonPrinter<>();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <S, T extends S> T service(Class<S> service) {
            if (CommentService.class.getName().equals(service.getName())) {
                return (T) new JsonCommentService();
            } else if (TreeShapeValidationService.class.getName().equals(service.getName())) {
                return (T) new JsonTreeShapeValidationService();
            }
            return SourceFile.super.service(service);
        }
    }

    /**
     * The records of a JSON Lines (NDJSON) file, held as the value of its {@link Document}.
     * A record's {@code after} runs up to and including the first line break after it that is not inside a
     * block comment, so removing a record removes its line. The last record's {@code after} is empty when the file
     * has no final newline. Blank lines and comments between records are in the next record's prefix.
     */
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class Lines implements JsonValue {
        @Nullable
        @NonFinal
        transient WeakReference<Padding> padding;

        @Getter
        @With
        @EqualsAndHashCode.Include
        UUID id;

        @Getter
        @With
        Space prefix;

        @Getter
        @With
        Markers markers;

        List<JsonRightPadded<JsonValue>> records;

        public List<JsonValue> getRecords() {
            return JsonRightPadded.getElements(records);
        }

        /**
         * Kept records keep their {@code after}. An added record gets a line of its own, so the record before it
         * gains a line break when it had none, as the last record of a file without a final newline does.
         */
        public Lines withRecords(List<JsonValue> records) {
            if (records.size() == this.records.size()) {
                boolean changed = false;
                for (int i = 0; i < records.size(); i++) {
                    changed |= records.get(i) != this.records.get(i).getElement();
                }
                if (!changed) {
                    return this;
                }
            }
            Map<UUID, JsonRightPadded<JsonValue>> byId = new HashMap<>();
            for (JsonRightPadded<JsonValue> record : this.records) {
                byId.put(record.getElement().getId(), record);
            }
            List<JsonRightPadded<JsonValue>> padded = new ArrayList<>(records.size());
            for (JsonValue record : records) {
                JsonRightPadded<JsonValue> kept = byId.get(record.getId());
                if (kept != null) {
                    padded.add(kept.withElement(record));
                    continue;
                }
                if (!padded.isEmpty()) {
                    padded.set(padded.size() - 1, endLine(padded.get(padded.size() - 1)));
                }
                padded.add(new JsonRightPadded<>(record, Space.format("\n"), Markers.EMPTY));
            }
            return getPadding().withRecords(padded);
        }

        private static JsonRightPadded<JsonValue> endLine(JsonRightPadded<JsonValue> record) {
            Space after = record.getAfter();
            List<Comment> comments = after.getComments();
            String last = comments.isEmpty() ? after.getWhitespace() : comments.get(comments.size() - 1).getSuffix();
            if (last.endsWith("\n") || last.endsWith("\r")) {
                return record;
            }
            return record.withAfter(comments.isEmpty() ?
                    after.withWhitespace(last + "\n") :
                    after.withComments(ListUtils.mapLast(comments, c -> c.withSuffix(last + "\n"))));
        }

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitLines(this, p);
        }

        public Padding getPadding() {
            Padding p;
            if (this.padding == null) {
                p = new Padding(this);
                this.padding = new WeakReference<>(p);
            } else {
                p = this.padding.get();
                if (p == null || p.t != this) {
                    p = new Padding(this);
                    this.padding = new WeakReference<>(p);
                }
            }
            return p;
        }

        @RequiredArgsConstructor
        public static class Padding {
            private final Lines t;

            public List<JsonRightPadded<JsonValue>> getRecords() {
                return t.records;
            }

            public Lines withRecords(List<JsonRightPadded<JsonValue>> records) {
                return t.records == records ? t : new Lines(t.id, t.prefix, t.markers, records);
            }
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Empty implements JsonValue {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;

        Markers markers;

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitEmpty(this, p);
        }

        @Override
        public String toString() {
            return "Empty{prefix=" + prefix + "}";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Identifier implements JsonKey {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;

        Markers markers;

        String name;

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitIdentifier(this, p);
        }

        @Override
        public String toString() {
            return "Identifier{prefix=" + prefix + ",name=" + name + "}";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Literal implements JsonValue, JsonKey {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;

        Markers markers;

        String source;

        @Nullable // for `null` values
        Object value;

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitLiteral(this, p);
        }

        @Override
        public String toString() {
            return "Literal{prefix=" + prefix + ",source=" + source + "}";
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class Member implements Json {
        @Nullable
        @NonFinal
        transient WeakReference<Padding> padding;

        @Getter
        @With
        @EqualsAndHashCode.Include
        UUID id;

        @Getter
        @With
        Space prefix;

        @Getter
        @With
        Markers markers;

        JsonRightPadded<JsonKey> key;

        public JsonKey getKey() {
            return key.getElement();
        }

        public Member withKey(JsonKey key) {
            return getPadding().withKey(this.key.withElement(key));
        }

        @Getter
        @With
        JsonValue value;

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitMember(this, p);
        }

        public Padding getPadding() {
            Padding p;
            if (this.padding == null) {
                p = new Padding(this);
                this.padding = new WeakReference<>(p);
            } else {
                p = this.padding.get();
                if (p == null || p.t != this) {
                    p = new Padding(this);
                    this.padding = new WeakReference<>(p);
                }
            }
            return p;
        }

        @RequiredArgsConstructor
        public static class Padding {
            private final Member t;

            public JsonRightPadded<JsonKey> getKey() {
                return t.key;
            }

            public Member withKey(JsonRightPadded<JsonKey> key) {
                return t.key == key ? t : new Member(t.id, t.prefix, t.markers, key, t.value);
            }
        }

        @Override
        public String toString() {
            return "Member{prefix=" + prefix + ",key=" + key.getElement() + "}";
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class JsonObject implements JsonValue {
        @Nullable
        @NonFinal
        transient WeakReference<Padding> padding;

        @With
        @Getter
        @EqualsAndHashCode.Include
        UUID id;

        @With
        @Getter
        Space prefix;

        @With
        @Getter
        Markers markers;

        /**
         * Either {@link Member} or {@link Empty}
         */
        List<JsonRightPadded<Json>> members;

        public List<Json> getMembers() {
            return JsonRightPadded.getElements(members);
        }

        public JsonObject withMembers(List<Json> members) {
            return getPadding().withMembers(JsonRightPadded.withElements(this.members, members));
        }

        @Override
        public <P> Json acceptJson(JsonVisitor<P> v, P p) {
            return v.visitObject(this, p);
        }

        public Padding getPadding() {
            Padding p;
            if (this.padding == null) {
                p = new Padding(this);
                this.padding = new WeakReference<>(p);
            } else {
                p = this.padding.get();
                if (p == null || p.t != this) {
                    p = new Padding(this);
                    this.padding = new WeakReference<>(p);
                }
            }
            return p;
        }

        @RequiredArgsConstructor
        public static class Padding {
            private final JsonObject t;

            public List<JsonRightPadded<Json>> getMembers() {
                return t.members;
            }

            public JsonObject withMembers(List<JsonRightPadded<Json>> members) {
                return t.members == members ? t : new JsonObject(t.id, t.prefix, t.markers, members);
            }
        }
    }
}
