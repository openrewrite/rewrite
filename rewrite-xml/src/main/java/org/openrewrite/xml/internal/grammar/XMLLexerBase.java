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
package org.openrewrite.xml.internal.grammar;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.Lexer;

/// Hand-written superclass for the generated [XMLLexer] (wired via the `superClass` grammar option), answering the
/// predicates of its `HTML` and `RAW_TEXT` modes. Only [org.openrewrite.xml.internal.HtmlXmlLexer] enters those modes
/// and overrides these; the strict XML lexer never does.
///
/// A predicate is asked once the lexer has read the `<` or `&` in question, so `_input.LA(1)` is what follows it.
public abstract class XMLLexerBase extends Lexer {

    protected XMLLexerBase(CharStream input) {
        super(input);
    }

    /// Whether the `<`, in a page's content, begins no tag, comment or the like.
    protected boolean atStrayLessThan() {
        return false;
    }

    /// Whether the `&`, in a page's content, begins no character reference.
    protected boolean atStrayAmpersand() {
        return false;
    }

    /// Whether the `<` begins the end tag of the element whose content is being read as raw text.
    protected boolean atRawTextEndTag() {
        return true;
    }

    /// Whether the `&` begins a character reference that the raw text decodes.
    protected boolean atRawTextReference() {
        return false;
    }

    protected boolean inEscapableRawText() {
        return false;
    }
}
