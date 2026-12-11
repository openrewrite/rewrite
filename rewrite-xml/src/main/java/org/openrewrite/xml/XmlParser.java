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
package org.openrewrite.xml;

import org.antlr.v4.runtime.*;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.EncodingDetectingInputStream;
import org.openrewrite.marker.Markers;
import org.openrewrite.text.PlainText;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingEventListener;
import org.openrewrite.tree.ParsingExecutionContextView;
import org.openrewrite.xml.internal.XmlParserVisitor;
import org.openrewrite.xml.internal.HtmlXmlLexer;
import org.openrewrite.xml.internal.grammar.XMLLexer;
import org.openrewrite.xml.internal.grammar.XMLParser;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static java.util.Collections.singletonList;

public class XmlParser implements Parser {
    private static final Set<String> ACCEPTED_FILE_EXTENSIONS = new HashSet<>(Arrays.asList(
            "xml",
            "wsdl",
            "xhtml",
            "xsd",
            "xsl",
            "xslt",
            "xmi",
            "tld",
            "jxb",
            "xjb",
            // JSP documents and tag files in XML syntax
            "jspx",
            "tagx",
            // WebSphere/Rational Application Developer object-relational mapping for CMP entity beans
            "mapxmi",
            "tblxmi",
            "dbxmi",
            "schxmi",
            // Datastage file formats that are all xml under the hood
            "det",
            "pjb",
            "qjb",
            "sjb",
            "prt",
            "srt",
            "psc",
            "ssc",
            "tbd",
            "tfm",
            "dqs",
            "stp",
            "dcn",
            "pst",
            // .NET project files
            "csproj",
            "vbproj",
            "fsproj",
            "props",
            "targets",
            "slnx",
            // Other MSBuild project types. Bare `proj` and `dcproj` are deliberately absent:
            // both extensions are also used for files that are not MSBuild XML.
            "projitems",
            "shproj",
            "vcxproj",
            "sqlproj",
            "njsproj",
            "pyproj",
            "wapproj",
            "ruleset",
            "dotsettings",
            // JasperReports files
            "jrxml"
            ));

    private static final Set<String> HTML_FILE_EXTENSIONS = new HashSet<>(Arrays.asList(
            "html",
            "htm",
            "jsp",
            "jspf",
            "tag"
    ));

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sourceFiles, @Nullable Path relativeTo, ExecutionContext ctx) {
        ParsingEventListener parsingListener = ParsingExecutionContextView.view(ctx).getParsingListener();
        return acceptedInputs(sourceFiles).map(input -> {
            parsingListener.startedParsing(input);
            Path path = input.getRelativePath(relativeTo);
            boolean htmlMode = isHtml(path);
            // A page that falls back to text carries the reason in its ParseExceptionResult, so the syntax errors
            // that led there are not reported as well
            ForwardingErrorListener errors = new ForwardingErrorListener(input.getPath(), ctx, htmlMode);
            try (EncodingDetectingInputStream is = input.getSource(ctx)) {
                String sourceStr = is.readFully();

                XMLLexer lexer = htmlMode ?
                        new HtmlXmlLexer(CharStreams.fromString(sourceStr)) :
                        new XMLLexer(CharStreams.fromString(sourceStr));
                lexer.removeErrorListeners();
                lexer.addErrorListener(errors);

                XMLParser parser = new XMLParser(new CommonTokenStream(lexer));
                parser.htmlMode = htmlMode;
                parser.removeErrorListeners();
                parser.addErrorListener(errors);

                Xml.Document document;
                try {
                    XmlParserVisitor visitor = new XmlParserVisitor(
                            path,
                            input.getFileAttributes(),
                            sourceStr,
                            is.getCharset(),
                            is.isCharsetBomMarked(),
                            parser.htmlMode
                    );
                    document = htmlMode ?
                            visitor.visitHtmlDocument(parser.htmlDocument()) :
                            visitor.visitDocument(parser.document());
                } catch (XmlParserVisitor.ContentOutsideRootException e) {
                    if (!htmlMode) {
                        throw e;
                    }
                    // A page with markup after its last top-level element stays editable as text, marked so that it is
                    // still reported as not parsed as markup
                    PlainText text = PlainText.builder()
                            .sourcePath(path)
                            .charsetName(is.getCharset().name())
                            .charsetBomMarked(is.isCharsetBomMarked())
                            .fileAttributes(input.getFileAttributes())
                            .markers(Markers.build(singletonList(ParseExceptionResult.build(this, e))))
                            .text(sourceStr)
                            .build();
                    parsingListener.parsed(input, text);
                    return text;
                }
                errors.forwardDeferred();
                parsingListener.parsed(input, document);
                return requirePrintEqualsInput(document, input, relativeTo, ctx);
            } catch (Throwable t) {
                errors.forwardDeferred();
                ctx.getOnError().accept(t);
                return ParseError.build(this, input, relativeTo, ctx, t);
            }
        });
    }

    @Override
    public Stream<SourceFile> parse(@Language("xml") String... sources) {
        return parse(new InMemoryExecutionContext(), sources);
    }

    /// Whether a source at this path is parsed as HTML, which tolerates what HTML allows and XML does not.
    public static boolean isHtml(Path sourcePath) {
        return HTML_FILE_EXTENSIONS.contains(extension(sourcePath));
    }

    private static String extension(Path path) {
        String p = path.toString();
        int dot = p.lastIndexOf('.');
        return 0 < dot && dot < (p.length() - 1) ? p.substring(dot + 1).toLowerCase() : "";
    }

    @Override
    public boolean accept(Path path) {
        String extension = extension(path);
        if (ACCEPTED_FILE_EXTENSIONS.contains(extension) || HTML_FILE_EXTENSIONS.contains(extension)) {
            return true;
        }
        String fileName = path.getFileName().toString().toLowerCase();
        return "nuget.config".equals(fileName) ||
                "packages.config".equals(fileName) ||
                // .NET Framework app/web config and their XDT transform variants
                // (e.g. Web.Release.config, App.Debug.config)
                ((fileName.startsWith("app.") || fileName.startsWith("web.")) && fileName.endsWith(".config"));
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve("file.xml");
    }

    private static class ForwardingErrorListener extends BaseErrorListener {
        private final Path sourcePath;
        private final ExecutionContext ctx;
        private final @Nullable List<XmlParsingException> deferred;

        private ForwardingErrorListener(Path sourcePath, ExecutionContext ctx, boolean defer) {
            this.sourcePath = sourcePath;
            this.ctx = ctx;
            this.deferred = defer ? new ArrayList<>() : null;
        }

        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol,
                                int line, int charPositionInLine, String msg, RecognitionException e) {
            XmlParsingException error = new XmlParsingException(sourcePath,
                    String.format("Syntax error in %s at line %d:%d %s.", sourcePath, line, charPositionInLine, msg), e);
            if (deferred == null) {
                ctx.getOnError().accept(error);
            } else {
                deferred.add(error);
            }
        }

        void forwardDeferred() {
            if (deferred != null) {
                List<XmlParsingException> errors = new ArrayList<>(deferred);
                deferred.clear();
                errors.forEach(ctx.getOnError());
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends org.openrewrite.Parser.Builder {

        public Builder() {
            super(Xml.Document.class);
        }

        @Override
        public XmlParser build() {
            return new XmlParser();
        }

        @Override
        public String getDslName() {
            return "xml";
        }
    }
}
