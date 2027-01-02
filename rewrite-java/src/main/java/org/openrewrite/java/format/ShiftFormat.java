/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.java.format;

import org.openrewrite.Cursor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavadocVisitor;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.style.TabsAndIndentsStyle;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.Javadoc;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TextComment;
import org.openrewrite.style.Style;

import java.util.Objects;

/**
 * Less commonly used than {@link AutoFormat}, but useful in cases when a block of code is being
 * moved definitively a certain number of indentation levels left or right, such as when unwrapping
 * a block or conditional statement.
 */
public class ShiftFormat {
    private ShiftFormat() {
    }

    public static <J2 extends J> J2 indent(J j, Cursor cursor, int shift) {
        JavaSourceFile cu = cursor.firstEnclosingOrThrow(JavaSourceFile.class);
        TabsAndIndentsStyle tabsAndIndents = Style.from(TabsAndIndentsStyle.class, cu, IntelliJ::tabsAndIndents);
        // Only Java strips incidental whitespace from `"""` literals; Groovy and Kotlin keep it in the value
        boolean hasTextBlocks = cu instanceof J.CompilationUnit;

        //noinspection unchecked
        return (J2) Objects.requireNonNull(new JavaIsoVisitor<Integer>() {
            @Override
            public Space visitSpace(Space space, Space.Location loc, Integer p) {
                Space s = super.visitSpace(space, loc, p);
                return s.withWhitespace(shift(s.getWhitespace()))
                        .withComments(ListUtils.map(s.getComments(), comment -> {
                            Comment c = comment.withSuffix(shift(comment.getSuffix()));
                            if (c instanceof TextComment && c.isMultiline()) {
                                TextComment textComment = (TextComment) c;
                                return textComment.withText(shiftLines(textComment.getText()));
                            }
                            return c;
                        }));
            }

            @Override
            public J.Literal visitLiteral(J.Literal literal, Integer p) {
                J.Literal l = super.visitLiteral(literal, p);
                String valueSource = l.getValueSource();
                if (hasTextBlocks && valueSource != null && valueSource.startsWith("\"\"\"")) {
                    return l.withValueSource(shiftTextBlock(valueSource));
                }
                return l;
            }

            @Override
            protected JavadocVisitor<Integer> getJavadocVisitor() {
                return new JavadocVisitor<Integer>(this) {
                    @Override
                    public Javadoc visitLineBreak(Javadoc.LineBreak lineBreak, Integer p) {
                        Javadoc.LineBreak l = (Javadoc.LineBreak) super.visitLineBreak(lineBreak, p);
                        // A margin of only a line ending is a blank line, or a line without `*` whose indent is doc text
                        if (l.getMargin().endsWith("\n")) {
                            return l;
                        }
                        return l.withMargin(shiftLines(l.getMargin()));
                    }
                };
            }

            private String shift(String whitespace) {
                int lineStart = whitespace.lastIndexOf('\n') + 1;
                if (lineStart == 0) {
                    return whitespace;
                }
                return whitespace.substring(0, lineStart) + shiftLine(whitespace.substring(lineStart));
            }

            // Blank lines stay blank, but the last line holds the closing delimiter and always moves
            private String shiftLines(String text) {
                String[] lines = text.split("\n", -1);
                StringBuilder shifted = new StringBuilder(lines[0]);
                for (int i = 1; i < lines.length; i++) {
                    String line = lines[i];
                    shifted.append('\n').append(i < lines.length - 1 && StringUtils.isBlank(line) ? line : shiftLine(line));
                }
                return shifted.toString();
            }

            // Java strips the indent that all lines share, so only a change to that indent keeps the value
            private String shiftTextBlock(String source) {
                String[] lines = source.split("\n", -1);
                String margin = null;
                for (int i = 1; i < lines.length; i++) {
                    if (i == lines.length - 1 || !StringUtils.isBlank(lines[i])) {
                        margin = StringUtils.commonMargin(margin, margin == null ? leadingWhitespace(lines[i]) : lines[i]);
                    }
                }
                if (margin == null) {
                    return source;
                }
                String shiftedMargin = shiftLine(margin);
                StringBuilder shifted = new StringBuilder(lines[0]);
                for (int i = 1; i < lines.length; i++) {
                    String line = lines[i];
                    shifted.append('\n');
                    if (i < lines.length - 1 && StringUtils.isBlank(line)) {
                        shifted.append(line);
                    } else {
                        shifted.append(shiftedMargin).append(line, margin.length(), line.length());
                    }
                }
                return shifted.toString();
            }

            private String leadingWhitespace(String line) {
                int end = 0;
                while (end < line.length() && Character.isWhitespace(line.charAt(end))) {
                    end++;
                }
                return line.substring(0, end);
            }

            private String shiftLine(String line) {
                return shift < 0 ?
                        shiftLeft(tabsAndIndents, line, -1 * shift) :
                        shiftRight(tabsAndIndents, line, shift);
            }
        }.visit(j, 0));
    }

    // Works from the start of the line, so alignment after the indent, like the space before a comment's `*`, stays
    static String shiftLeft(TabsAndIndentsStyle tabsAndIndents, String line, int shift) {
        int width = shift * (tabsAndIndents.getUseTabCharacter() ?
                tabsAndIndents.getTabSize() :
                tabsAndIndents.getIndentSize());
        int erase = 0;
        for (; erase < line.length() && width > 0; erase++) {
            char c = line.charAt(erase);
            if (c == '\t') {
                width -= tabsAndIndents.getTabSize();
            } else if (Character.isWhitespace(c)) {
                width--;
            } else {
                break;
            }
        }
        StringBuilder shifted = new StringBuilder();
        for (int i = width; i < 0; i++) {
            shifted.append(' ');
        }
        return shifted.append(line, erase, line.length()).toString();
    }

    static String shiftRight(TabsAndIndentsStyle tabsAndIndents, String line, int shift) {
        StringBuilder shifted = new StringBuilder();
        for (int i = 0; i < shift; i++) {
            if (tabsAndIndents.getUseTabCharacter()) {
                shifted.append('\t');
            } else {
                for (int j = 0; j < tabsAndIndents.getIndentSize(); j++) {
                    shifted.append(' ');
                }
            }
        }
        return shifted.append(line).toString();
    }
}
