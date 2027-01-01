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

import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.TokenStream;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/// Hand-written superclass for the generated [XMLParser] (wired via the `superClass` grammar option).
/// Holds the state needed by the void-element semantic predicate in `XMLParser.g4` so that the grammar
/// itself stays free of target-specific (Java) members and can also be generated for other targets.
public abstract class XMLParserBase extends Parser {

    /// When `true`, HTML [void elements](https://developer.mozilla.org/en-US/docs/Glossary/Void_element)
    /// (e.g. `<br>`, `<img>`) may be written without a self-closing slash. Set by the parser driver for
    /// HTML-like sources (.jsp, .html, ...). Defaults to `false` so that strict XML parsing is unaffected.
    public boolean htmlMode = false;

    private static final Set<String> VOID_ELEMENTS = new HashSet<>(Arrays.asList(
            "area", "base", "basefont", "bgsound", "br", "col", "embed", "frame", "hr", "img", "input", "keygen", "link",
            "meta", "param", "source", "track", "wbr"));

    protected XMLParserBase(TokenStream input) {
        super(input);
    }

    public boolean isVoidElement(@Nullable String name) {
        return htmlMode && isHtmlVoidElement(name);
    }

    /// @return Whether the name is that of an HTML void element, regardless of [#htmlMode].
    public static boolean isHtmlVoidElement(@Nullable String name) {
        return name != null && VOID_ELEMENTS.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * Whether the start tag just read is that of an HTML void element and its own end tag does not follow it
     * directly, as it does in {@code <br></br>}.
     */
    public boolean isUnclosedVoidElement(@Nullable String name) {
        return isVoidElement(name) && !(_input.LA(1) == XMLParser.OPEN && _input.LA(2) == XMLParser.SLASH &&
                                        _input.LT(3).getText().equalsIgnoreCase(name));
    }
}
