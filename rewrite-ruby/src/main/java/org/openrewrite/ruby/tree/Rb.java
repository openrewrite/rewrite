/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.ruby.tree;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.*;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.openrewrite.*;
import org.jspecify.annotations.Nullable;
import org.openrewrite.internal.CommentService;
import org.openrewrite.internal.WhitespaceValidationService;
import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.internal.TypesInUse;
import org.openrewrite.java.service.AutoFormatService;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.ruby.RubyVisitor;
import org.openrewrite.ruby.internal.RubyPrinter;
import org.openrewrite.ruby.service.RubyCommentService;
import org.openrewrite.ruby.service.RubyWhitespaceValidationService;

import java.beans.Transient;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;

@SuppressWarnings("unused")
public interface Rb extends J {

    @Override
    default <R extends Tree, P> R accept(TreeVisitor<R, P> v, P p) {
        //noinspection unchecked
        return (R) acceptRuby(v.adapt(RubyVisitor.class), p);
    }

    @Override
    default <P> boolean isAcceptable(TreeVisitor<?, P> v, P p) {
        return v.isAdaptableTo(RubyVisitor.class);
    }

    @Nullable
    default <P> J acceptRuby(RubyVisitor<P> v, P p) {
        return v.defaultValue(this, p);
    }

    default Space getPrefix() {
        return Space.EMPTY;
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class CompilationUnit implements Rb, JavaSourceFile, SourceFile {
        @Nullable
        @NonFinal
        transient SoftReference<TypesInUse> typesInUse;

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

        @Getter
        @With
        Path sourcePath;

        @Getter
        @With
        @Nullable
        FileAttributes fileAttributes;

        @Nullable // for backwards compatibility
        String charsetName;

        @Getter
        @With
        boolean charsetBomMarked;

        @Getter
        @With
        @Nullable
        Checksum checksum;

        List<JRightPadded<Statement>> statements;

        @Getter
        @With
        Space eof;

        /**
         * The {@code __END__} section, when the file has one. It sits after {@link #eof} because
         * Ruby stops parsing at the {@code __END__} line and hands the rest to the program as
         * {@code DATA}.
         */
        @Getter
        @With
        @Nullable
        DataSection dataSection;

        public List<Statement> getStatements() {
            return JRightPadded.getElements(statements);
        }

        public Rb.CompilationUnit withStatements(List<Statement> statements) {
            return getPadding().withStatements(JRightPadded.withElements(this.statements, statements));
        }

        @Override
        public Charset getCharset() {
            return charsetName == null ? Charset.defaultCharset() : Charset.forName(charsetName);
        }

        /**
         * Ruby accepts a UTF-8 BOM followed by a magic comment selecting a different encoding.
         * The BOM remains three UTF-8 bytes; it must not be encoded with the rest of the source.
         */
        @Override
        public <P> byte[] printAllAsBytes(P p) {
            String printed = printAll(p);
            if (!charsetBomMarked) {
                return printed.getBytes(getCharset());
            }
            byte[] body = (printed.startsWith("\ufeff") ? printed.substring(1) : printed).getBytes(getCharset());
            byte[] bytes = new byte[body.length + 3];
            bytes[0] = (byte) 0xef;
            bytes[1] = (byte) 0xbb;
            bytes[2] = (byte) 0xbf;
            System.arraycopy(body, 0, bytes, 3, body.length);
            return bytes;
        }

        @Override
        public SourceFile withCharset(Charset charset) {
            return withCharsetName(charset.name());
        }

        public Rb.CompilationUnit withCharsetName(String charsetName) {
            return this.charsetName == charsetName ? this : new Rb.CompilationUnit(
                    this.typesInUse, this.padding, id, prefix, markers, sourcePath, fileAttributes,
                    charsetName, charsetBomMarked, checksum, statements, eof, dataSection
            );
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitCompilationUnit(this, p);
        }

        @Override
        public <P> TreeVisitor<?, PrintOutputCapture<P>> printer(Cursor cursor) {
            return new RubyPrinter<>();
        }

        /**
         * @throws UnsupportedOperationException for {@link AutoFormatService}; Ruby has no auto-format
         * implementation yet and the Java one would rewrite Ruby whitespace into Java conventions.
         */
        @SuppressWarnings("unchecked")
        @Override
        public <S1, T extends S1> T service(Class<S1> service) {
            String serviceName = service.getName();
            if (AutoFormatService.class.getName().equals(serviceName)) {
                throw new UnsupportedOperationException("rewrite-ruby does not implement AutoFormatService");
            }
            try {
                if (WhitespaceValidationService.class.getName().equals(serviceName)) {
                    return (T) service.getClassLoader().loadClass(RubyWhitespaceValidationService.class.getName())
                            .getConstructor().newInstance();
                } else if (CommentService.class.getName().equals(serviceName)) {
                    // the Java implementation reads only J TextComments and prints `//` delimiters
                    return (T) service.getClassLoader().loadClass(RubyCommentService.class.getName())
                            .getConstructor().newInstance();
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return JavaSourceFile.super.service(service);
        }

        @Override
        public TypesInUse getTypesInUse() {
            TypesInUse cache;
            if (this.typesInUse == null) {
                cache = TypesInUse.build(this);
                this.typesInUse = new SoftReference<>(cache);
            } else {
                cache = this.typesInUse.get();
                if (cache == null || cache.getCu() != this) {
                    cache = TypesInUse.build(this);
                    this.typesInUse = new SoftReference<>(cache);
                }
            }
            return cache;
        }

        @Override
        public @Nullable Package getPackageDeclaration() {
            return null;
        }

        @Override
        public JavaSourceFile withPackageDeclaration(Package pkg) {
            return this;
        }

        @Override
        public List<Import> getImports() {
            return emptyList();
        }

        @Override
        public JavaSourceFile withImports(List<Import> imports) {
            return this;
        }

        @Override
        public List<ClassDeclaration> getClasses() {
            return emptyList();
        }

        @Override
        public JavaSourceFile withClasses(List<ClassDeclaration> classes) {
            return this;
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
        public static class Padding implements JavaSourceFile.Padding {
            private final Rb.CompilationUnit t;

            public List<JRightPadded<Statement>> getStatements() {
                return t.statements;
            }

            public Rb.CompilationUnit withStatements(List<JRightPadded<Statement>> statements) {
                return t.statements == statements ? t : new Rb.CompilationUnit(t.typesInUse, t.padding, t.id,
                        t.prefix, t.markers, t.sourcePath, t.fileAttributes, t.charsetName, t.charsetBomMarked,
                        t.checksum, statements, t.eof, t.dataSection);
            }

            @Override
            public List<JRightPadded<Import>> getImports() {
                return emptyList();
            }

            @Override
            public JavaSourceFile withImports(List<JRightPadded<Import>> imports) {
                return t;
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Alias implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        Expression newName;
        Expression existingName;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitAlias(this, p);
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class Array implements Rb, Expression, TypedTree {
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

        JContainer<Expression> elements;

        public List<Expression> getElements() {
            return elements.getElements();
        }

        public Array withElements(List<Expression> elements) {
            return getPadding().withElements(JContainer.withElements(this.elements, elements));
        }

        public enum Type {
            ArrayLiteral,

            /**
             * When using a splat along with an argument <code>1, *a</code>
             */
            ArgumentConcatenation
        }

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitArray(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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

            public JContainer<Expression> getElements() {
                return t.elements;
            }

            public Array withElements(JContainer<Expression> elements) {
                return t.elements == elements ? t : new Array(t.id, t.prefix, t.markers, elements, t.type);
            }
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class Block implements Rb, Expression {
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

        /**
         * Inline blocks are delimited by { }.
         * Multiline blocks are delimited by do ... end.
         */
        @Getter
        @With
        boolean inline;

        @Nullable
        JContainer<J> parameters;

        @Nullable
        public List<J> getParameters() {
            return parameters == null ? null : parameters.getElements();
        }

        public Rb.Block withParameters(@Nullable List<J> parameters) {
            return getPadding().withParameters(JContainer.withElementsNullable(this.parameters, parameters));
        }

        @Getter
        @With
        J.Block body;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitBlock(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        @Override
        public @Nullable JavaType getType() {
            return null;
        }

        @SuppressWarnings("unchecked")
        @Override
        public Rb.Block withType(@Nullable JavaType type) {
            return this;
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
            private final Rb.Block t;

            @Nullable
            public JContainer<J> getParameters() {
                return t.parameters;
            }

            public Rb.Block withParameters(@Nullable JContainer<J> parameters) {
                return t.parameters == parameters ? t : new Rb.Block(t.id, t.prefix, t.markers, t.inline, parameters, t.body);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class BlockArgument implements Rb, Expression, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        Expression argument;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitBlockArgument(this, p);
        }

        @Override
        public @Nullable JavaType getType() {
            return argument.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public BlockArgument withType(@Nullable JavaType type) {
            // Identity check first: the argument may be a J.MethodInvocation, whose withType throws
            // rather than accepting the type it already reports.
            return type == getType() ? this : withArgument(argument.withType(type));
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class AssignmentOperation implements Rb, Statement, Expression, TypedTree {
        @Nullable
        @NonFinal
        transient WeakReference<Padding> padding;

        @With
        @EqualsAndHashCode.Include
        @Getter
        UUID id;

        @With
        @Getter
        Space prefix;

        @With
        @Getter
        Markers markers;

        @With
        @Getter
        Expression variable;

        JLeftPadded<Rb.AssignmentOperation.Type> operator;

        public Rb.AssignmentOperation.Type getOperator() {
            return operator.getElement();
        }

        public Rb.AssignmentOperation withOperator(Rb.AssignmentOperation.Type operator) {
            return getPadding().withOperator(this.operator.withElement(operator));
        }

        @With
        @Getter
        Expression assignment;

        @With
        @Nullable
        @Getter
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitAssignmentOperation(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }

        @Override
        @Transient
        public List<J> getSideEffects() {
            return singletonList(this);
        }

        public enum Type {
            And,
            Or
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

        @Override
        public String toString() {
            return withPrefix(Space.EMPTY).printTrimmed(new JavaPrinter<>());
        }

        @RequiredArgsConstructor
        public static class Padding {
            private final Rb.AssignmentOperation t;

            public JLeftPadded<Rb.AssignmentOperation.Type> getOperator() {
                return t.operator;
            }

            public Rb.AssignmentOperation withOperator(JLeftPadded<Rb.AssignmentOperation.Type> operator) {
                return t.operator == operator ? t : new Rb.AssignmentOperation(t.id, t.prefix, t.markers, t.variable, operator, t.assignment, t.type);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Begin implements Rb, Expression {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        J.Block body;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitBegin(this, p);
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        @Override
        public @Nullable JavaType getType() {
            return null;
        }

        @SuppressWarnings("unchecked")
        @Override
        public Begin withType(@Nullable JavaType type) {
            return this;
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class Binary implements Rb, Expression, TypedTree {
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

        @Getter
        @With
        Expression left;

        JLeftPadded<Rb.Binary.Type> operator;

        public Rb.Binary.Type getOperator() {
            return operator.getElement();
        }

        public Rb.Binary withOperator(Rb.Binary.Type operator) {
            return getPadding().withOperator(this.operator.withElement(operator));
        }

        @Getter
        @With
        Expression right;

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitBinary(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        public enum Type {
            Comparison,
            Exponentiation,
            FlipFlopExclusive,
            FlipFlopInclusive,
            ImplicitStringConcatenation,
            Match,
            NotMatch,

            /**
             * The {@code |} between alternative patterns, which is not {@link J.Binary.Type#Or}
             * ({@code ||}).
             */
            PatternOr,
            RangeExclusive,
            RangeInclusive,
            Within,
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
            private final Rb.Binary t;

            public JLeftPadded<Rb.Binary.Type> getOperator() {
                return t.operator;
            }

            public Rb.Binary withOperator(JLeftPadded<Rb.Binary.Type> operator) {
                return t.operator == operator ? t : new Rb.Binary(t.id, t.prefix, t.markers, t.left, operator, t.right, t.type);
            }
        }
    }

    /**
     * This is structurally the same as a {@link RightwardAssignment} but with different semantics.
     */
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class BooleanCheck implements Rb, Expression, TypedTree {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        Expression left;
        J.Case pattern;

        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitBooleanCheck(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @AllArgsConstructor
    @ToString
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Break implements Rb, Statement {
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

        J.Break aBreak;

        public J.Break getBreak() {
            return aBreak;
        }

        public Rb.Break withBreak(J.Break aBreak) {
            return this.aBreak == aBreak ? this : new Rb.Break(id, prefix, markers, aBreak, value);
        }

        @Getter
        @With
        Expression value;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitBreak(this, p);
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    /**
     * A class whose namespace is an expression, for example {@code class owner::Child}.
     * The ordinary class declaration retains the terminal name and body, so class visitors
     * still see it; the namespace is evaluated outside the class's lexical scope.
     */
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class QualifiedClass implements Rb, Statement, TypedTree {
        @EqualsAndHashCode.Include
        UUID id;
        Space prefix;
        Markers markers;
        Expression namespace;
        Space beforeColon2;
        J.ClassDeclaration declaration;

        @Override
        public @Nullable JavaType getType() {
            return declaration.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public QualifiedClass withType(@Nullable JavaType type) {
            return withDeclaration(declaration.withType(type));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitQualifiedClass(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class ClassMethod implements Rb, Statement, TypedTree {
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

        @Getter
        @With
        Expression receiver;

        JLeftPadded<J.MethodDeclaration> method;

        public J.MethodDeclaration getMethod() {
            return method.getElement();
        }

        public ClassMethod withMethod(J.MethodDeclaration method) {
            return getPadding().withMethod(this.method.withElement(method));
        }

        @Override
        public @Nullable JavaType getType() {
            return method.getElement().getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public ClassMethod withType(@Nullable JavaType type) {
            return withMethod(method.getElement().withType(type));
        }

        public JavaType.@Nullable Method getMethodType() {
            return method.getElement().getMethodType();
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitClassMethod(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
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
            private final ClassMethod t;

            public JLeftPadded<J.MethodDeclaration> getMethod() {
                return t.method;
            }

            public ClassMethod withMethod(JLeftPadded<J.MethodDeclaration> method) {
                return t.method == method ? t : new ClassMethod(t.id, t.prefix, t.markers, t.receiver, method);
            }
        }
    }


    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class ComplexString implements Rb, Expression {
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

        @Getter
        @With
        String delimiter;

        JContainer<J> strings;

        public List<J> getStrings() {
            return strings.getElements();
        }

        public ComplexString withStrings(List<J> strings) {
            return getPadding().withStrings(JContainer.withElements(this.strings, strings));
        }

        @Getter
        @With
        List<RegexpOptions> regexpOptions;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitComplexString(this, p);
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        @Override
        public JavaType getType() {
            return JavaType.Primitive.String;
        }

        @SuppressWarnings("unchecked")
        @Override
        public ComplexString withType(@Nullable JavaType type) {
            return this;
        }

        public enum RegexpOptions {
            IgnoreCase,
            Multiline,
            Extended,
            Java,
            Once,
            None,
            EUCJPEncoding,
            SJISEncoding,
            UTF8Encoding,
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
            private final ComplexString t;

            public JContainer<J> getStrings() {
                return t.strings;
            }

            public ComplexString withStrings(JContainer<J> strings) {
                return t.strings == strings ? t : new ComplexString(t.id, t.prefix, t.markers, t.delimiter, strings, t.regexpOptions);
            }
        }

        @lombok.Value
        @With
        @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
        public static class Value implements Rb, Expression {
            @EqualsAndHashCode.Include
            UUID id;

            Markers markers;
            J tree;
            Space after;

            @Override
            public <J2 extends J> J2 withPrefix(Space space) {
                //noinspection unchecked
                return (J2) this;
            }

            @Override
            public <P> J acceptRuby(RubyVisitor<P> v, P p) {
                return v.visitComplexStringValue(this, p);
            }

            @Transient
            @Override
            public CoordinateBuilder.Expression getCoordinates() {
                return new CoordinateBuilder.Expression(this);
            }

            @Override
            public @Nullable JavaType getType() {
                return null;
            }

            @SuppressWarnings("unchecked")
            @Override
            public Value withType(@Nullable JavaType type) {
                return this;
            }
        }
    }

    /**
     * Unlike Java, Ruby allows expressions to appear anywhere Statements do.
     * Rather than re-define versions of the many J types that implement Expression to also implement Statement,
     * just wrap such expressions.
     * <p>
     * Has no state or behavior of its own aside from the Expression it wraps.
     */
    @SuppressWarnings("unchecked")
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class ExpressionStatement implements Rb, Expression, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Expression expression;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            J j = v.visit(getExpression(), p);
            if (j instanceof ExpressionStatement) {
                return j;
            } else if (j instanceof Expression) {
                return withExpression((Expression) j);
            }
            return j;
        }

        @Override
        public <J2 extends J> J2 withPrefix(Space space) {
            return (J2) withExpression(expression.withPrefix(space));
        }

        @Override
        public Space getPrefix() {
            return expression.getPrefix();
        }

        @Override
        public <J2 extends Tree> J2 withMarkers(Markers markers) {
            return (J2) withExpression(expression.withMarkers(markers));
        }

        @Override
        public Markers getMarkers() {
            return expression.getMarkers();
        }

        @Override
        public @Nullable JavaType getType() {
            return expression.getType();
        }

        @Override
        public <T extends J> T withType(@Nullable JavaType type) {
            return type == getType() ? (T) this : (T) withExpression(expression.withType(type));
        }

        @Transient
        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    /**
     * For example, a Ruby class may extend from a `Struct.new(..)` expression.
     */
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class ExpressionTypeTree implements Rb, Expression, TypeTree {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        /**
         * Most commonly will be a call of some sort, frequently a {@link J.NewClass}, for example
         * in the case of <code>class Point < Struct.new(:x, :y)</code>. Must be an {@link Expression}
         * or a {@link TypedTree}.
         */
        J reference;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitExpressionTypeTree(this, p);
        }

        @Override
        public @Nullable JavaType getType() {
            if (reference instanceof Expression) {
                return ((Expression) reference).getType();
            } else if (reference instanceof TypedTree) {
                return ((TypedTree) reference).getType();
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        @Override
        public ExpressionTypeTree withType(@Nullable JavaType type) {
            if (type == getType()) {
                return this;
            }
            if (reference instanceof Expression) {
                return withReference(((Expression) reference).withType(type));
            } else if (reference instanceof TypedTree) {
                return withReference(((TypedTree) reference).withType(type));
            }
            return this;
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class Hash implements Rb, Expression, TypedTree {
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

        JContainer<Expression> pairs;

        public List<Expression> getPairs() {
            return pairs.getElements();
        }

        public Hash withPairs(List<Expression> pairs) {
            return getPadding().withPairs(JContainer.withElements(this.pairs, pairs));
        }

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitHash(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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
            private final Hash t;

            public JContainer<Expression> getPairs() {
                return t.pairs;
            }

            public Hash withPairs(JContainer<Expression> pairs) {
                return t.pairs == pairs ? t : new Hash(t.id, t.prefix, t.markers, pairs, t.type);
            }
        }

        @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
        @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
        @RequiredArgsConstructor
        @AllArgsConstructor(access = AccessLevel.PRIVATE)
        public static final class KeyValue implements Rb, Expression, TypedTree {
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

            @Getter
            @With
            Expression key;

            JLeftPadded<Separator> separator;

            public Separator getSeparator() {
                return separator.getElement();
            }

            public KeyValue withSeparator(Separator separator) {
                return getPadding().withSeparator(JLeftPadded.withElement(this.separator, separator));
            }

            @Getter
            @With
            Expression value;

            @Getter
            @With
            @Nullable
            JavaType type;

            @Override
            public <P> J acceptRuby(RubyVisitor<P> v, P p) {
                return v.visitKeyValue(this, p);
            }

            @Transient
            @Override
            public CoordinateBuilder.Expression getCoordinates() {
                return new CoordinateBuilder.Expression(this);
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
                private final KeyValue t;

                public JLeftPadded<Separator> getSeparator() {
                    return t.separator;
                }

                public KeyValue withSeparator(JLeftPadded<Separator> separator) {
                    return t.separator == separator ? t : new KeyValue(t.id, t.prefix, t.markers, t.key, separator, t.value, t.type);
                }
            }

            public enum Separator {
                Rocket,
                Colon
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    class Heredoc implements Rb, Expression, TypedTree {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        /**
         * The opening token as written, e.g. {@code <<~SQL} or {@code <<-'EOS'}. It is the only
         * part of the heredoc that prints where the node sits; the body follows the next newline.
         */
        String opener;

        /**
         * The terminator that closes the body, e.g. {@code SQL} for any of {@code <<SQL},
         * {@code <<~SQL} or {@code <<-"SQL"}. Printed at the start of a line of its own.
         */
        String delimiter;

        /**
         * The body, whose {@code valueSource} is the source between the opener's line and the
         * terminator and whose value is the text the heredoc evaluates to (dedented for {@code <<~}).
         */
        J.Literal value;

        /**
         * The space after the terminator up to the next newline in the source code.
         */
        Space end;

        /**
         * Traversable literal segments and interpolations, or {@code null} for a literal body or
         * an older serialized tree. When present, these parts are the printed body; {@link #value}
         * remains the original whole-body literal for callers of the existing API.
         */
        @Nullable
        List<J> parts;

        public Heredoc(UUID id, Space prefix, Markers markers, String opener, String delimiter,
                       J.Literal value, Space end) {
            this(id, prefix, markers, opener, delimiter, value, end, null);
        }

        /** Replacing the whole body explicitly replaces any parsed interpolations too. */
        public Heredoc withValue(J.Literal value) {
            return this.value == value ? this : new Heredoc(id, prefix, markers, opener, delimiter, value, end, null);
        }

        @Override
        public @Nullable JavaType getType() {
            return value.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public Heredoc withType(@Nullable JavaType type) {
            return type == getType() ? this :
                    new Heredoc(id, prefix, markers, opener, delimiter, value.withType(type), end, parts);
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitHeredoc(this, p);
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Module implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        /**
         * A {@link J.Identifier} for a plain name and a {@link J.MemberReference} for a compact one
         * (`module Api::V1`), the same shape `::` takes in expression position. Widened from an
         * identifier for the same reason {@link J.Package} holds an expression.
         */
        Expression name;

        J.Block block;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitModule(this, p);
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class MultipleAssignment implements Rb, Statement, TypedTree {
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

        JContainer<Expression> assignments;

        public List<Expression> getAssignments() {
            return assignments.getElements();
        }

        public MultipleAssignment withExpressions(List<Expression> assignments) {
            return getPadding().withAssignments(JContainer.withElements(this.assignments, assignments));
        }

        JContainer<Expression> initializers;

        public List<Expression> getInitializers() {
            return initializers.getElements();
        }

        public MultipleAssignment withInitializers(List<Expression> initializers) {
            return getPadding().withInitializers(JContainer.withElements(this.initializers, initializers));
        }

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitMultipleAssignment(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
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
            private final MultipleAssignment t;

            public JContainer<Expression> getAssignments() {
                return t.assignments;
            }

            public Rb.MultipleAssignment withAssignments(JContainer<Expression> assignments) {
                return t.assignments == assignments ? t : new Rb.MultipleAssignment(t.id, t.prefix, t.markers, assignments, t.initializers, t.type);
            }

            public JContainer<Expression> getInitializers() {
                return t.initializers;
            }

            public Rb.MultipleAssignment withInitializers(JContainer<Expression> initializers) {
                return t.initializers == initializers ? t : new Rb.MultipleAssignment(t.id, t.prefix, t.markers, t.assignments, initializers, t.type);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Next implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        J.Continue next;
        Expression value;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitNext(this, p);
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class NumericDomain implements Rb, Expression, TypedTree {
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

        JRightPadded<Expression> value;

        public Expression getValue() {
            return value.getElement();
        }

        public NumericDomain withValue(Expression value) {
            return getPadding().withValue(JRightPadded.withElement(this.value, value));
        }

        @Getter
        @With
        Domain domain;

        public enum Domain {
            Rational,
            Complex
        }

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitNumericDomain(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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
            private final NumericDomain t;

            public JRightPadded<Expression> getValue() {
                return t.value;
            }

            public NumericDomain withValue(JRightPadded<Expression> value) {
                return t.value == value ? t : new NumericDomain(t.id, t.prefix, t.markers, value, t.domain, t.type);
            }
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class OpenEigenclass implements Rb, Statement, TypedTree {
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

        JLeftPadded<Expression> eigenclass;

        public Expression getEigenclass() {
            return eigenclass.getElement();
        }

        public OpenEigenclass withEigenclass(Expression eigenclass) {
            return getPadding().withEigenclass(this.eigenclass.withElement(eigenclass));
        }

        @Getter
        @With
        J.Block body;

        @Override
        public @Nullable JavaType getType() {
            return eigenclass.getElement().getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public OpenEigenclass withType(@Nullable JavaType type) {
            return withEigenclass(eigenclass.getElement().withType(type));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitOpenEigenclass(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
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
            private final OpenEigenclass t;

            public JLeftPadded<Expression> getEigenclass() {
                return t.eigenclass;
            }

            public OpenEigenclass withEigenclass(JLeftPadded<Expression> eigenclass) {
                return t.eigenclass == eigenclass ? t : new OpenEigenclass(t.id, t.prefix, t.markers, eigenclass, t.body);
            }
        }
    }

    /**
     * A pattern that binds whatever it matched to a name, as in {@code in Integer => n}. Not a
     * {@link RightwardAssignment}: that spells the same token with the operands mirrored, matching a
     * value on the left against a pattern on the right.
     */
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class PatternBinding implements Rb, Expression {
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

        @Getter
        @With
        Expression pattern;

        JLeftPadded<J.Identifier> name;

        public J.Identifier getName() {
            return name.getElement();
        }

        public PatternBinding withName(J.Identifier name) {
            return getPadding().withName(this.name.withElement(name));
        }

        @Override
        public @Nullable JavaType getType() {
            return pattern.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T extends J> T withType(@Nullable JavaType type) {
            // the pattern may refuse an unchanged type, as J.MethodInvocation does
            return type == getType() ? (T) this : (T) withPattern(pattern.withType(type));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitPatternBinding(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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
            private final PatternBinding t;

            public JLeftPadded<J.Identifier> getName() {
                return t.name;
            }

            public PatternBinding withName(JLeftPadded<J.Identifier> name) {
                return t.name == name ? t : new PatternBinding(t.id, t.prefix, t.markers, t.pattern, name);
            }
        }
    }

    /**
     * An {@code in} pattern narrowed by a modifier condition, as in {@code in [x, y] if x > y}.
     * Carries the {@link org.openrewrite.ruby.marker.Unless} marker when written with {@code unless}.
     * {@link J.Case} has no guard slot, so this stands in the case's expression container.
     */
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class PatternGuard implements Rb, Expression {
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

        @Getter
        @With
        Expression pattern;

        JLeftPadded<Expression> condition;

        public Expression getCondition() {
            return condition.getElement();
        }

        public PatternGuard withCondition(Expression condition) {
            return getPadding().withCondition(this.condition.withElement(condition));
        }

        @Override
        public @Nullable JavaType getType() {
            return pattern.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T extends J> T withType(@Nullable JavaType type) {
            // the pattern may refuse an unchanged type, as J.MethodInvocation does
            return type == getType() ? (T) this : (T) withPattern(pattern.withType(type));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitPatternGuard(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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
            private final PatternGuard t;

            public JLeftPadded<Expression> getCondition() {
                return t.condition;
            }

            public PatternGuard withCondition(JLeftPadded<Expression> condition) {
                return t.condition == condition ? t : new PatternGuard(t.id, t.prefix, t.markers, t.pattern, condition);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class PostExecution implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        J.Block block;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitPostExecution(this, p);
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class PreExecution implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        J.Block block;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitPreExecution(this, p);
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Redo implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitRedo(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }

        @Override
        public String toString() {
            return withPrefix(Space.EMPTY).printTrimmed(new JavaPrinter<>());
        }
    }

    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    final class Rescue implements Rb, Statement {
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

        J.Try tryBlock;

        J.@Nullable Block elseClause;

        /**
         * Native clauses are present when Ruby binds an exception to an expression such as
         * {@code object.error} or {@code slots[index]}. The guarded try then has no Java catches.
         * A null value retains the original Java-backed representation of ordinary rescues.
         */
        @Getter
        @Nullable
        List<RescueClause> clauses;

        public Rescue(UUID id, Space prefix, Markers markers, J.Try tryBlock, J.@Nullable Block elseClause) {
            this(id, prefix, markers, tryBlock, elseClause, null);
        }

        @JsonCreator
        public Rescue(UUID id, Space prefix, Markers markers, J.Try tryBlock,
                      J.@Nullable Block elseClause, @Nullable List<RescueClause> clauses) {
            this.id = id;
            this.prefix = prefix;
            this.markers = markers;
            this.tryBlock = clauses == null ? tryBlock : tryBlock.withCatches(emptyList());
            this.elseClause = elseClause;
            this.clauses = clauses;
        }

        /**
         * Compatibility view of the guarded body, handlers and ensure clause. Java's parameter
         * model cannot represent a Ruby assignment target, so a complex target is opaque in this
         * view. Visitors use {@link #getClauses()} to reach its actual expression tree.
         */
        @Transient
        public Try getTry() {
            if (clauses == null) {
                return tryBlock;
            }
            List<J.Try.Catch> catches = new ArrayList<>(clauses.size());
            for (RescueClause clause : clauses) {
                catches.add(clause.asJavaCatch());
            }
            return tryBlock.withCatches(catches);
        }

        /**
         * Update the legacy view without discarding an unchanged complex target. A new complex
         * target must be supplied through {@link RescueClause#withReference(Expression)}.
         */
        public Rescue withTry(Try replacement) {
            if (clauses == null) {
                return tryBlock == replacement ? this : new Rescue(id, prefix, markers, replacement, elseClause);
            }
            List<RescueClause> updated = new ArrayList<>(replacement.getCatches().size());
            for (J.Try.Catch c : replacement.getCatches()) {
                RescueClause prior = null;
                for (RescueClause clause : clauses) {
                    if (clause.getId().equals(c.getId())) {
                        prior = clause;
                        break;
                    }
                }
                updated.add(RescueClause.fromJavaCatch(c, prior));
            }
            boolean unchanged = updated.size() == clauses.size();
            for (int i = 0; unchanged && i < updated.size(); i++) {
                unchanged = updated.get(i) == clauses.get(i);
            }
            J.Try guarded = tryBlock.withId(replacement.getId()).withPrefix(replacement.getPrefix())
                    .withMarkers(replacement.getMarkers()).withBody(replacement.getBody());
            guarded = guarded.getPadding().withResources(replacement.getPadding().getResources());
            guarded = guarded.getPadding().withFinally(replacement.getPadding().getFinally());
            return withGuardedTry(guarded).withClauses(unchanged ? clauses : updated);
        }

        @Transient
        public Try getGuardedTry() {
            return tryBlock;
        }

        public Rescue withGuardedTry(Try guarded) {
            if (clauses == null) {
                return withTry(guarded);
            }
            if (!guarded.getCatches().isEmpty()) {
                throw new IllegalArgumentException("Use Ruby rescue clauses for expression targets");
            }
            return tryBlock == guarded ? this : new Rescue(id, prefix, markers, guarded, elseClause, clauses);
        }

        /** Replaces native handlers without reverting expression targets to opaque names. */
        public Rescue withClauses(@Nullable List<RescueClause> clauses) {
            if (this.clauses == clauses) {
                return this;
            }
            if (clauses == null && this.clauses != null) {
                throw new IllegalArgumentException("Expression rescue clauses cannot be discarded through the legacy view");
            }
            return new Rescue(id, prefix, markers, tryBlock, elseClause, clauses);
        }

        public J.@Nullable Block getElse() {
            return elseClause;
        }

        public Rescue withElse(J.@Nullable Block elseClause) {
            return this.elseClause == elseClause ? this : new Rescue(id, prefix, markers, tryBlock, elseClause, clauses);
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitRescue(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }

        @Override
        public String toString() {
            return withPrefix(Space.EMPTY).printTrimmed(new JavaPrinter<>());
        }
    }

    /** A rescue header with a real assignment target, followed by its handler body. */
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class RescueClause implements Rb {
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
        @Getter
        @With
        Space typesPrefix;
        @Getter
        @With
        TypeTree exceptionTypes;
        @Nullable
        JLeftPadded<Expression> reference;
        @Getter
        @With
        J.Block body;

        public @Nullable Expression getReference() {
            return reference == null ? null : reference.getElement();
        }

        public RescueClause withReference(@Nullable Expression reference) {
            return getPadding().withReference(JLeftPadded.withElement(this.reference, reference));
        }

        private static String legacyName(Expression reference) {
            return reference.withPrefix(Space.EMPTY).printTrimmed(new RubyPrinter<>());
        }

        private J.Try.Catch asJavaCatch() {
            List<JRightPadded<J.VariableDeclarations.NamedVariable>> names = emptyList();
            if (reference != null) {
                Expression expr = reference.getElement();
                J.Identifier name = expr instanceof J.Identifier ? (J.Identifier) expr :
                        new J.Identifier(Tree.randomId(), expr.getPrefix(), expr.getMarkers(), emptyList(),
                                legacyName(expr), expr.getType(), null);
                names = singletonList(JRightPadded.build(new J.VariableDeclarations.NamedVariable(Tree.randomId(),
                        reference.getBefore(), reference.getMarkers(), name, emptyList(), null, null)));
            }
            return new J.Try.Catch(id, prefix, markers, new J.ControlParentheses<>(Tree.randomId(), Space.EMPTY,
                    Markers.EMPTY, JRightPadded.build(new J.VariableDeclarations(Tree.randomId(), typesPrefix,
                    Markers.EMPTY, emptyList(), emptyList(), exceptionTypes, null, names))), body);
        }

        private static RescueClause fromJavaCatch(J.Try.Catch c, @Nullable RescueClause prior) {
            J.VariableDeclarations param = c.getParameter().getTree();
            if (param.getVariables().size() > 1) {
                throw new IllegalArgumentException("Expected at most one variable name in rescue");
            }
            JLeftPadded<Expression> reference = null;
            if (!param.getVariables().isEmpty()) {
                J.VariableDeclarations.NamedVariable variable = param.getVariables().get(0);
                J.Identifier name = variable.getName();
                Expression value = name;
                if (prior != null && prior.reference != null &&
                    legacyName(prior.reference.getElement()).equals(name.getSimpleName())) {
                    value = prior.reference.getElement().withPrefix(name.getPrefix()).withMarkers(name.getMarkers());
                } else if (name.getSimpleName().codePoints().anyMatch(cp ->
                        Character.isWhitespace(cp) || ".:()[]&".indexOf(cp) >= 0)) {
                    throw new IllegalArgumentException("Use withReference for a complex Ruby rescue target");
                }
                reference = prior == null || prior.reference == null ?
                        new JLeftPadded<>(variable.getPrefix(), value, variable.getMarkers()) :
                        prior.reference.withBefore(variable.getPrefix()).withElement(value).withMarkers(variable.getMarkers());
            }
            TypeTree types = param.getTypeExpression() == null ?
                    new J.MultiCatch(Tree.randomId(), Space.EMPTY, Markers.EMPTY, emptyList()) : param.getTypeExpression();
            RescueClause clause = prior == null ? new RescueClause(c.getId(), c.getPrefix(), c.getMarkers(),
                    param.getPrefix(), types, reference, c.getBody()) : prior.withPrefix(c.getPrefix())
                    .withMarkers(c.getMarkers()).withTypesPrefix(param.getPrefix()).withExceptionTypes(types)
                    .withBody(c.getBody()).getPadding().withReference(reference);
            return clause;
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitRescueClause(this, p);
        }

        public Padding getPadding() {
            Padding p = padding == null ? null : padding.get();
            if (p == null || p.t != this) {
                p = new Padding(this);
                padding = new WeakReference<>(p);
            }
            return p;
        }

        @RequiredArgsConstructor
        public static class Padding {
            private final RescueClause t;
            public @Nullable JLeftPadded<Expression> getReference() {
                return t.reference;
            }
            public RescueClause withReference(@Nullable JLeftPadded<Expression> reference) {
                return t.reference == reference ? t : new RescueClause(t.id, t.prefix, t.markers,
                        t.typesPrefix, t.exceptionTypes, reference, t.body);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Retry implements Rb, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitRetry(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    /**
     * This is structurally the same as a {@link BooleanCheck} but with different semantics.
     */
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class RightwardAssignment implements Rb, Expression, TypedTree {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        Expression left;
        J.Case pattern;

        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitRightwardAssignment(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }
    }

    /**
     * A splatted expression: `*args` spreads an array, `**opts` a hash.
     */
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Splat implements Rb, Expression {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        /**
         * Named for what it spreads rather than {@code type}, which {@link Expression} already
         * uses for the {@link JavaType}.
         */
        Operator operator;

        Expression value;

        public enum Operator {
            Array,
            Hash
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitSplat(this, p);
        }

        @Override
        public @Nullable JavaType getType() {
            return value.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T extends J> T withType(@Nullable JavaType type) {
            // the splatted expression may refuse an unchanged type, as J.MethodInvocation does
            return type == getType() ? (T) this : (T) withValue(value.withType(type));
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }
    }

    /**
     * The {@code __END__} line and everything after it, which Ruby does not parse: the program
     * reads it back verbatim through {@code DATA}, so the text is held exactly as written.
     */
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class DataSection implements Rb {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;

        /**
         * Everything from {@code __END__} to the end of the file, including that line's own newline.
         */
        String text;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitDataSection(this, p);
        }
    }

    /**
     * This represents %w[...] and %W[...] array syntax for strings and
     * %i[..] and %I[...] for symbols.
     */
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class DelimitedArray implements Rb, Expression {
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

        @Getter
        @With
        String delimiter;

        JContainer<Expression> elements;

        public List<Expression> getElements() {
            return elements.getElements();
        }

        public DelimitedArray withElements(List<Expression> elements) {
            return getPadding().withElements(JContainer.withElements(this.elements, elements));
        }

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitDelimitedArray(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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
            private final DelimitedArray t;

            public JContainer<Expression> getElements() {
                return t.elements;
            }

            public Rb.DelimitedArray withElements(JContainer<Expression> elements) {
                return t.elements == elements ? t : new Rb.DelimitedArray(t.id, t.prefix, t.markers, t.delimiter, elements, t.type);
            }
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class SubArrayIndex implements Rb, Expression {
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

        @Getter
        @With
        Expression startIndex;

        JLeftPadded<Expression> length;

        public Expression getLength() {
            return length.getElement();
        }

        public SubArrayIndex withLength(Expression length) {
            return getPadding().withLength(JLeftPadded.withElement(this.length, length));
        }


        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitSubArrayIndex(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        @Override
        public @Nullable JavaType getType() {
            return null;
        }

        @SuppressWarnings("unchecked")
        @Override
        public SubArrayIndex withType(@Nullable JavaType type) {
            return this;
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
            private final SubArrayIndex t;

            public JLeftPadded<Expression> getLength() {
                return t.length;
            }

            public Rb.SubArrayIndex withLength(JLeftPadded<Expression> length) {
                return t.length == length ? t : new Rb.SubArrayIndex(t.id, t.prefix, t.markers, t.startIndex, length);
            }
        }
    }

    /**
     * The inverse of {@link ExpressionStatement} for essentially the same reasons.
     */
    @SuppressWarnings("unchecked")
    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class StatementExpression implements Rb, Expression, Statement {
        @EqualsAndHashCode.Include
        UUID id;

        Statement statement;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            J j = v.visit(getStatement(), p);
            if (j instanceof ExpressionStatement) {
                return j;
            } else if (j instanceof Statement) {
                return withStatement((Statement) j);
            }
            return j;
        }

        @Override
        public <J2 extends J> J2 withPrefix(Space space) {
            return (J2) withStatement(statement.withPrefix(space));
        }

        @Override
        public Space getPrefix() {
            return statement.getPrefix();
        }

        @Override
        public <J2 extends Tree> J2 withMarkers(Markers markers) {
            return (J2) withStatement(statement.withMarkers(markers));
        }

        @Override
        public Markers getMarkers() {
            return statement.getMarkers();
        }

        @Override
        public @Nullable JavaType getType() {
            return null;
        }

        @Override
        public <T extends J> T withType(@Nullable JavaType type) {
            return (T) this;
        }

        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class StructPattern implements Rb, Expression {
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

        /**
         * Is non-null when doing array pattern matching on structs. In this case, it will be
         * the struct name. For example:
         * {@code in Point[..5, ..5] then "matched"}
         */
        @Getter
        @With
        @Nullable
        Expression constant;

        /**
         * For struct pattern matching "[]" and "()" are equally acceptable regardless of whether
         * the pattern is an {@link Array} or {@link Hash}.
         */
        @Getter
        @With
        String delimiter;

        /**
         * Contains a single element {@link Array} or {@link Hash}. The container exists
         * to hold the space around the delimiter. The internal array or hash must be devoid
         * of start and end delimiters.
         */
        JContainer<Expression> pattern;

        public Expression getPattern() {
            return pattern.getElements().get(0);
        }

        public StructPattern withPattern(Expression expression) {
            return getPattern() == expression ? this :
                    getPadding().withPattern(JContainer.withElements(this.pattern, singletonList(expression)));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitStructPattern(this, p);
        }

        @Override
        public @Nullable JavaType getType() {
            return pattern.getElements().get(0).getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public StructPattern withType(@Nullable JavaType type) {
            return withPattern(getPattern().withType(type));
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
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
            private final StructPattern t;

            public JContainer<Expression> getPattern() {
                return t.pattern;
            }

            public StructPattern withPattern(JContainer<Expression> pattern) {
                return t.pattern == pattern ? t : new StructPattern(t.id, t.prefix, t.markers, t.constant, t.delimiter, pattern);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Symbol implements Rb, Expression {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        String delimiter;
        Expression name;

        @Getter
        @With
        @Nullable
        JavaType type;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitSymbol(this, p);
        }

        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        @Override
        public String toString() {
            return withPrefix(Space.EMPTY).printTrimmed(new JavaPrinter<>());
        }
    }

    /**
     * {@code undef foo, :bar} removes method definitions. Its names take the same two forms as
     * {@link Alias}: a bare {@link J.Identifier} or, written with a leading colon, an {@link Symbol}.
     */
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class Undef implements Rb, Statement {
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

        JContainer<Expression> names;

        public List<Expression> getNames() {
            return names.getElements();
        }

        public Undef withNames(List<Expression> names) {
            return getPadding().withNames(JContainer.withElements(this.names, names));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitUndef(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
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
            private final Undef t;

            public JContainer<Expression> getNames() {
                return t.names;
            }

            public Undef withNames(JContainer<Expression> names) {
                return t.names == names ? t : new Undef(t.id, t.prefix, t.markers, names);
            }
        }
    }

    @Value
    @With
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Unary implements Rb, Expression, TypedTree {
        @EqualsAndHashCode.Include
        UUID id;

        Space prefix;
        Markers markers;
        Rb.Unary.Type operator;
        Expression expression;

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitUnary(this, p);
        }

        @Transient
        @Override
        public CoordinateBuilder.Expression getCoordinates() {
            return new CoordinateBuilder.Expression(this);
        }

        public enum Type {
            Defined,

            /**
             * The pattern-matching pin {@code ^}, which matches against the operand's value rather
             * than binding it.
             */
            Pin,
        }

        /**
         * {@code defined?} returns a descriptive string or {@code nil}, rather than its operand's
         * type. MultiCatch is the shared type model's union representation. A pin has the
         * type of the expression it pins.
         */
        @Override
        public @Nullable JavaType getType() {
            // MultiCatch is mutable through unsafe type visitors; do not share a global instance.
            return operator == Type.Defined ?
                    new JavaType.MultiCatch(List.of(JavaType.Primitive.String, JavaType.Primitive.Null)) :
                    expression.getType();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T extends J> T withType(@Nullable JavaType type) {
            // the pinned expression may refuse an unchanged type, as J.MethodInvocation does
            return operator == Type.Defined || type == getType() ?
                    (T) this : (T) withExpression(expression.withType(type));
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    final class Yield implements Rb, Statement {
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

        JContainer<Expression> data;

        public List<Expression> getData() {
            return data.getElements();
        }

        public Rb.Yield withData(List<Expression> data) {
            return getPadding().withData(JContainer.withElements(this.data, data));
        }

        @Override
        public <P> J acceptRuby(RubyVisitor<P> v, P p) {
            return v.visitYield(this, p);
        }

        @Override
        @Transient
        public CoordinateBuilder.Statement getCoordinates() {
            return new CoordinateBuilder.Statement(this);
        }

        @Override
        public String toString() {
            return withPrefix(Space.EMPTY).printTrimmed(new JavaPrinter<>());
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
            private final Rb.Yield t;

            public JContainer<Expression> getData() {
                return t.data;
            }

            public Rb.Yield withData(JContainer<Expression> data) {
                return t.data == data ? t : new Rb.Yield(t.id, t.prefix, t.markers, data);
            }
        }
    }
}
