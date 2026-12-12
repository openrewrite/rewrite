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
using Antlr4.Runtime;

namespace OpenRewrite.Xml.Grammar;

/// <summary>
/// Superclass of the generated <see cref="XMLLexer"/>, set by the <c>superClass</c> option of <c>XMLLexer.g4</c>,
/// mirroring Java's <c>org.openrewrite.xml.internal.grammar.XMLLexerBase</c>. Only an HTML lexer enters the
/// <c>HTML</c> and <c>RAW_TEXT</c> modes whose predicates these answer, and there is none in C#, so the strict
/// XML lexer never asks. The grammar calls these members by their Java names, hence the casing.
/// </summary>
public abstract class XMLLexerBase : Lexer
{
    protected XMLLexerBase(ICharStream input, TextWriter output, TextWriter errorOutput)
        : base(input, output, errorOutput)
    {
    }

    protected virtual bool atStrayLessThan() => false;

    protected virtual bool atStrayAmpersand() => false;

    protected virtual bool atRawTextEndTag() => true;

    protected virtual bool atRawTextReference() => false;

    protected virtual bool inEscapableRawText() => false;
}
