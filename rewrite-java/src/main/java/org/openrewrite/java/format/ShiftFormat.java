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
                    return l.withValueSource(shiftLines(valueSource));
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
                if (!whitespace.contains("\n")) {
                    return whitespace;
                }
                return shiftIndent(whitespace);
            }

            // Blank lines stay blank, but the last line holds the closing delimiter and always moves
            private String shiftLines(String text) {
                String[] lines = text.split("\n", -1);
                StringBuilder shifted = new StringBuilder(lines[0]);
                for (int i = 1; i < lines.length; i++) {
                    shifted.append('\n');
                    String line = lines[i];
                    if (i < lines.length - 1 && StringUtils.isBlank(line)) {
                        shifted.append(line);
                    } else if (shift < 0) {
                        shifted.append(shiftLineLeft(tabsAndIndents, line, -1 * shift));
                    } else {
                        shifted.append(shiftRight(tabsAndIndents, "", shift)).append(line);
                    }
                }
                return shifted.toString();
            }

            private String shiftIndent(String whitespace) {
                return shift < 0 ?
                        shiftLeft(tabsAndIndents, whitespace, -1 * shift) :
                        shiftRight(tabsAndIndents, whitespace, shift);
            }
        }.visit(j, 0));
    }

    static String shiftLeft(TabsAndIndentsStyle tabsAndIndents, String whitespace, int shift) {
        char[] chars = whitespace.toCharArray();

        int erase = 0;
        int shifted = shift * (tabsAndIndents.getUseTabCharacter() ?
                tabsAndIndents.getTabSize() :
                tabsAndIndents.getIndentSize());

        shiftLoop:
        for (int i = chars.length - 1; i >= 0 && shifted > 0; i--) {
            switch (chars[i]) {
                case '\n':
                case '\r':
                    break shiftLoop;
                case '\t':
                    erase += 1;
                    shifted -= tabsAndIndents.getTabSize();
                    break;
                default:
                    if (Character.isWhitespace(chars[i])) {
                        erase += 1;
                        shifted--;
                    }
            }
        }

        String w = whitespace.substring(0, whitespace.length() - erase);
        for (int i = shifted; i < 0; i++) {
            //noinspection StringConcatenationInLoop
            w += ' ';
        }
        return w;
    }

    // Unlike shiftLeft, erases from the start of the line, so alignment like the space before a comment's `*` stays
    private static String shiftLineLeft(TabsAndIndentsStyle tabsAndIndents, String line, int shift) {
        int width = shift * (tabsAndIndents.getUseTabCharacter() ?
                tabsAndIndents.getTabSize() :
                tabsAndIndents.getIndentSize());
        int erase = 0;
        for (; erase < line.length() && width > 0; erase++) {
            char c = line.charAt(erase);
            if (c == '\t') {
                width -= tabsAndIndents.getTabSize();
            } else if (c == ' ') {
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

    static String shiftRight(TabsAndIndentsStyle tabsAndIndents, String whitespace, int shift) {
        StringBuilder w = new StringBuilder(whitespace);
        for (int i = 0; i < shift; i++) {
            if (tabsAndIndents.getUseTabCharacter()) {
                w.append('\t');
            } else {
                for (int j = 0; j < tabsAndIndents.getIndentSize(); j++) {
                    w.append(' ');
                }
            }
        }

        return w.toString();
    }
}
