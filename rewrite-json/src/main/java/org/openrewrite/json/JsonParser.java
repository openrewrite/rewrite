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
package org.openrewrite.json;

import org.antlr.v4.runtime.*;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.json.internal.JsonParserVisitor;
import org.openrewrite.json.internal.grammar.JSON5Lexer;
import org.openrewrite.json.internal.grammar.JSON5Parser;
import org.openrewrite.json.tree.Json;
import org.openrewrite.internal.EncodingDetectingInputStream;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingEventListener;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.stream.Stream;

public class JsonParser implements Parser {
    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sourceFiles, @Nullable Path relativeTo, ExecutionContext ctx) {
        ParsingEventListener parsingListener = ParsingExecutionContextView.view(ctx).getParsingListener();
        return acceptedInputs(sourceFiles).map(input -> {
            parsingListener.startedParsing(input);
            try {
                EncodingDetectingInputStream is = input.getSource(ctx);
                String sourceStr = is.readFully();
                Charset charset = is.getCharset();
                boolean charsetBomMarked = is.isCharsetBomMarked();

                JSON5Lexer lexer = new JSON5Lexer(CharStreams.fromString(sourceStr));
                lexer.removeErrorListeners();
                ForwardingErrorListener errorListener = new ForwardingErrorListener(input.getPath(), ctx);
                lexer.addErrorListener(errorListener);

                JSON5Parser parser = new JSON5Parser(new CommonTokenStream(lexer));
                parser.removeErrorListeners();
                parser.addErrorListener(errorListener);

                boolean jsonLines = isJsonLines(input.getPath());
                ParserRuleContext tree = jsonLines ? parser.jsonl() : parser.json5();
                // ANTLR error recovery yields trees with missing nodes or skipped tokens, which
                // either break the visitor or produce an LST that does not print back to the input.
                errorListener.throwIfSyntaxErrors();

                JsonParserVisitor visitor = new JsonParserVisitor(
                        input.getRelativePath(relativeTo),
                        input.getFileAttributes(),
                        sourceStr,
                        charset,
                        charsetBomMarked
                );
                Json.Document document = jsonLines ?
                        visitor.visitJsonl((JSON5Parser.JsonlContext) tree) :
                        visitor.visitJson5((JSON5Parser.Json5Context) tree);
                parsingListener.parsed(input, document);
                return requirePrintEqualsInput(document, input, relativeTo, ctx);
            } catch (Throwable t) {
                ctx.getOnError().accept(t);
                return ParseError.build(this, input, relativeTo, ctx, t);
            }
        });
    }

    @Override
    public Stream<SourceFile> parse(@Language("json") String... sources) {
        return parse(new InMemoryExecutionContext(), sources);
    }

    @Override
    public boolean accept(Path path) {
        String fileName = path.getFileName().toString();
        return fileName.endsWith(".json") || fileName.endsWith(".json5") || fileName.endsWith(".jsonc") ||
               isJsonLines(path) || "Pipfile.lock".equals(fileName);
    }

    private static boolean isJsonLines(Path path) {
        String fileName = path.getFileName().toString();
        return fileName.endsWith(".jsonl") || fileName.endsWith(".ndjson") ||
               fileName.endsWith(".jsonlines") || fileName.endsWith(".ldjson");
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve("file.json");
    }

    private static class ForwardingErrorListener extends BaseErrorListener {
        private final Path sourcePath;
        private final ExecutionContext ctx;
        private @Nullable JsonParsingException firstError;
        private int errorCount;

        private ForwardingErrorListener(Path sourcePath, ExecutionContext ctx) {
            this.sourcePath = sourcePath;
            this.ctx = ctx;
        }

        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol,
                                int line, int charPositionInLine, String msg, RecognitionException e) {
            JsonParsingException ex = new JsonParsingException(sourcePath,
                    String.format("Syntax error in %s at line %d:%d %s.", sourcePath, line, charPositionInLine, msg), e);
            if (firstError == null) {
                firstError = ex;
            }
            errorCount++;
        }

        /**
         * Fails the parse with the first syntax error encountered. The error is reported once, through the
         * resulting {@link ParseError}, and via {@code ctx.getOnError()} by the caller.
         */
        private void throwIfSyntaxErrors() throws JsonParsingException {
            if (firstError != null) {
                if (errorCount > 1) {
                    throw new JsonParsingException(sourcePath, firstError.getMessage() +
                                                               " (" + (errorCount - 1) + " more syntax error(s))", firstError.getCause());
                }
                throw firstError;
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends org.openrewrite.Parser.Builder {

        public Builder() {
            super(Json.Document.class);
        }

        @Override
        public JsonParser build() {
            return new JsonParser();
        }

        @Override
        public String getDslName() {
            return "json";
        }
    }
}
