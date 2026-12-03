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
package org.openrewrite.ruby;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.Tree;
import org.openrewrite.java.marker.Semicolon;
import org.openrewrite.java.tree.*;
import org.openrewrite.ruby.marker.IfModifier;
import org.openrewrite.ruby.marker.KeywordArgument;
import org.openrewrite.ruby.marker.KeywordRestArgument;
import org.openrewrite.ruby.marker.PatternCase;
import org.openrewrite.ruby.marker.WhileModifier;
import org.openrewrite.ruby.tree.Rb;

import java.util.*;
import java.util.regex.Pattern;

/** Computes Ruby lexical bindings from the tree held by a cursor, without parser metadata or type attribution. */
public final class RubyScopes {
    private static final Pattern LOCAL_NAME = Pattern.compile("[\\p{Ll}\\p{Lo}_][\\p{L}\\p{N}_]*");
    private static final Pattern CONSTANT_PATH = Pattern.compile("(?:::)?[A-Z][\\p{L}\\p{N}_]*(?:::[A-Z][\\p{L}\\p{N}_]*)*");
    private static final Pattern SIMPLE_TARGET = Pattern.compile("[@$]*[\\p{L}\\p{N}_]+");

    private RubyScopes() {
    }

    /**
     * Analyze the enclosing Ruby file, using the current values along the cursor path.
     * Results are snapshots; call again with an updated cursor after changing the tree.
     */
    public static Analysis analyze(Cursor cursor) {
        Map<UUID, J> current = new HashMap<>();
        Rb.CompilationUnit file = null;
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            if (c.getValue() instanceof J) {
                J tree = c.getValue();
                current.putIfAbsent(tree.getId(), tree);
                if (tree instanceof Rb.CompilationUnit) {
                    file = (Rb.CompilationUnit) tree;
                    break;
                }
            }
        }
        if (file == null) {
            throw new IllegalArgumentException("A cursor within a Ruby compilation unit is required");
        }
        Scan scan = new Scan(current);
        scan.visit(file, 0);
        return scan.result;
    }

    public enum ScopeKind { FILE, BLOCK, LAMBDA, METHOD, CLASS, MODULE, SINGLETON_CLASS }

    public enum DeclarationKind { PARAMETER, KEYWORD_PARAMETER, BLOCK_LOCAL, IMPLICIT_PARAMETER, LOCAL }

    public enum Access { READ, WRITE, READ_WRITE }

    /**
     * The lexical scopes and bound occurrences in one current-tree snapshot.
     * Check unsupported regions before treating absent occurrences as proof of non-use.
     */
    public static final class Analysis {
        private final List<Scope> scopes = new ArrayList<>();
        private final List<Declaration> declarations = new ArrayList<>();
        private final List<Reference> references = new ArrayList<>();
        private final List<Unsupported> unsupported = new ArrayList<>();
        private final Map<UUID, Scope> locations = new HashMap<>();

        public List<Scope> getScopes() {
            return Collections.unmodifiableList(scopes);
        }

        public List<Declaration> getDeclarations() {
            return Collections.unmodifiableList(declarations);
        }

        public List<Reference> getReferences() {
            return Collections.unmodifiableList(references);
        }

        public List<Unsupported> getUnsupported() {
            return Collections.unmodifiableList(unsupported);
        }

        /** The scope governing this node, or null for a node outside this analysis. */
        public @Nullable Scope scopeOf(Tree tree) {
            return locations.get(tree.getId());
        }
    }

    /** A scope's parent records lexical nesting; only blocks and lambdas capture the parent's locals. */
    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Scope {
        private final Tree tree;
        private final ScopeKind kind;
        private final @Nullable Scope parent;
        @Getter(AccessLevel.NONE)
        private final Map<String, Declaration> names = new LinkedHashMap<>();
        @Getter(AccessLevel.NONE)
        private boolean implicitParameters;
    }

    /** A binding's identity is its declaring tree and name; implicit parameters use their scope's tree. */
    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Declaration {
        private final String name;
        private final Tree tree;
        private final Scope scope;
        private final DeclarationKind kind;
    }

    /** A local occurrence resolves to the same declaration object returned by this analysis. */
    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Reference {
        private final J.Identifier tree;
        private final Declaration declaration;
        private final Scope scope;
        private final Access access;

        public boolean isCaptured() {
            return scope != declaration.scope;
        }
    }

    /** A region whose hidden or unsupported syntax prevents a complete account of local uses. */
    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Unsupported {
        private final Tree tree;
        private final Scope scope;
        private final String reason;
    }

    private static final class Scan extends RubyVisitor<Integer> {
        private final Analysis result = new Analysis();
        private final Map<UUID, J> current;
        private Scope scope;

        private Scan(Map<UUID, J> current) {
            this.current = current;
        }

        private J current(J tree) {
            return current.getOrDefault(tree.getId(), tree);
        }

        @Override
        public J preVisit(J tree, Integer p) {
            J t = current(tree);
            if (scope != null) {
                result.locations.put(t.getId(), scope);
            }
            return t;
        }

        private void enter(Tree tree, ScopeKind kind, boolean implicit, Runnable body) {
            Scope previous = scope;
            scope = new Scope(tree, kind, previous);
            scope.implicitParameters = implicit;
            result.scopes.add(scope);
            result.locations.put(tree.getId(), scope);
            body.run();
            scope = previous;
        }

        private void read(@Nullable Tree tree) {
            visit(tree, 0);
        }

        private void unsupported(Tree tree, String reason) {
            result.unsupported.add(new Unsupported(tree, scope, reason));
        }

        private @Nullable Declaration resolve(String name) {
            for (Scope s = scope; s != null; s = s.parent) {
                Declaration declaration = s.names.get(name);
                if (declaration != null) {
                    return declaration;
                }
                if (s.kind != ScopeKind.BLOCK && s.kind != ScopeKind.LAMBDA) {
                    break;
                }
            }
            return null;
        }

        private Declaration declare(J.Identifier id, DeclarationKind kind, boolean own) {
            String name = id.getSimpleName();
            Declaration declaration = own ? scope.names.get(name) : resolve(name);
            if (declaration == null) {
                declaration = new Declaration(name, id, scope, kind);
                scope.names.put(name, declaration);
                result.declarations.add(declaration);
            }
            result.locations.put(id.getId(), scope);
            return declaration;
        }

        @Override
        public Rb visitCompilationUnit(Rb.CompilationUnit cu, Integer p) {
            enter(cu, ScopeKind.FILE, false, () -> cu.getStatements().forEach(this::read));
            return cu;
        }

        @Override
        public J visitBlock(Rb.Block block, Integer p) {
            enter(block, ScopeKind.BLOCK, block.getParameters() == null, () -> {
                if (block.getPadding().getParameters() != null) {
                    parameters(block.getPadding().getParameters().getPadding().getElements());
                }
                read(block.getBody());
            });
            return block;
        }

        @Override
        public J visitLambda(J.Lambda lambda, Integer p) {
            enter(lambda, ScopeKind.LAMBDA, lambda.getParameters().getParameters().isEmpty(), () -> {
                parameters(lambda.getParameters().getPadding().getParams());
                read(lambda.getBody());
            });
            return lambda;
        }

        private void parameters(List<? extends JRightPadded<? extends J>> parameters) {
            boolean captures = scope.kind == ScopeKind.BLOCK || scope.kind == ScopeKind.LAMBDA;
            Set<Declaration> outer = new HashSet<>();
            if (captures) {
                for (Scope parent = scope.parent; parent != null; parent = parent.parent) {
                    outer.addAll(parent.names.values());
                    if (parent.kind != ScopeKind.BLOCK && parent.kind != ScopeKind.LAMBDA) {
                        break;
                    }
                }
            }
            int firstReference = result.references.size();
            boolean local = false;
            for (JRightPadded<? extends J> parameter : parameters) {
                target(parameter.getElement(), local ? DeclarationKind.BLOCK_LOCAL : DeclarationKind.PARAMETER,
                        Access.WRITE, true);
                local |= parameter.getMarkers().findFirst(Semicolon.class).isPresent();
            }
            // Later block parameters shadow known outer locals in defaults, but do not turn bare calls into reads.
            if (captures) {
                for (int i = firstReference; i < result.references.size(); i++) {
                    Reference reference = result.references.get(i);
                    Declaration own = scope.names.get(reference.declaration.name);
                    if (own != null && outer.contains(reference.declaration)) {
                        result.references.set(i, new Reference(reference.tree, own, reference.scope, reference.access));
                    }
                }
            }
        }

        @Override
        public J visitMethodDeclaration(J.MethodDeclaration method, Integer p) {
            enter(method, ScopeKind.METHOD, false, () -> {
                parameters(method.getPadding().getParameters().getPadding().getElements());
                read(method.getBody());
            });
            return method;
        }

        @Override
        public J visitClassDeclaration(J.ClassDeclaration clazz, Integer p) {
            if (!CONSTANT_PATH.matcher(clazz.getSimpleName()).matches()) {
                unsupported(clazz.getName(), "The compact class name can contain an opaque namespace expression");
            }
            read(clazz.getExtends());
            enter(clazz, ScopeKind.CLASS, false, () -> read(clazz.getBody()));
            return clazz;
        }

        @Override
        public J visitModule(Rb.Module module, Integer p) {
            read(module.getName());
            enter(module, ScopeKind.MODULE, false, () -> read(module.getBlock()));
            return module;
        }

        @Override
        public J visitOpenEigenclass(Rb.OpenEigenclass singleton, Integer p) {
            read(singleton.getEigenclass());
            enter(singleton, ScopeKind.SINGLETON_CLASS, false, () -> read(singleton.getBody()));
            return singleton;
        }

        @Override
        public J visitIdentifier(J.Identifier identifier, Integer p) {
            String name = identifier.getSimpleName();
            if (!localName(name)) {
                return identifier;
            }
            Declaration declaration = resolve(name);
            if (scope.implicitParameters && (name.matches("_[1-9]") || "it".equals(name)) &&
                (declaration == null || declaration.kind == DeclarationKind.IMPLICIT_PARAMETER)) {
                if (name.startsWith("_")) {
                    for (int i = 1; i <= name.charAt(1) - '0'; i++) {
                        implicit("_" + i);
                    }
                } else {
                    implicit(name);
                }
                declaration = scope.names.get(name);
            }
            if (declaration != null) {
                result.references.add(new Reference(identifier, declaration, scope, Access.READ));
            }
            return identifier;
        }

        private void implicit(String name) {
            if (!scope.names.containsKey(name)) {
                Declaration declaration = new Declaration(name, scope.tree, scope, DeclarationKind.IMPLICIT_PARAMETER);
                scope.names.put(name, declaration);
                result.declarations.add(declaration);
            }
        }

        @Override
        public J visitAssignment(J.Assignment assignment, Integer p) {
            target(assignment.getVariable(), DeclarationKind.LOCAL, Access.WRITE, false);
            read(assignment.getAssignment());
            return assignment;
        }

        @Override
        public J visitAssignmentOperation(J.AssignmentOperation assignment, Integer p) {
            target(assignment.getVariable(), DeclarationKind.LOCAL, Access.READ_WRITE, false);
            read(assignment.getAssignment());
            return assignment;
        }

        @Override
        public J visitAssignmentOperation(Rb.AssignmentOperation assignment, Integer p) {
            target(assignment.getVariable(), DeclarationKind.LOCAL, Access.READ_WRITE, false);
            read(assignment.getAssignment());
            return assignment;
        }

        @Override
        public J visitMultipleAssignment(Rb.MultipleAssignment assignment, Integer p) {
            assignment.getAssignments().forEach(t -> target(t, DeclarationKind.LOCAL, Access.WRITE, false));
            assignment.getInitializers().forEach(this::read);
            return assignment;
        }

        @Override
        public J visitVariableDeclarations(J.VariableDeclarations declarations, Integer p) {
            target(declarations, DeclarationKind.LOCAL, Access.WRITE, false);
            return declarations;
        }

        @Override
        public J visitIf(J.If conditional, Integer p) {
            if (conditional.getMarkers().findFirst(IfModifier.class).isPresent()) {
                read(conditional.getThenPart());
                read(conditional.getIfCondition());
                read(conditional.getElsePart());
                return conditional;
            }
            return super.visitIf(conditional, p);
        }

        @Override
        public J visitWhileLoop(J.WhileLoop loop, Integer p) {
            if (loop.getMarkers().findFirst(WhileModifier.class).isPresent()) {
                read(loop.getBody());
                read(loop.getCondition());
                return loop;
            }
            return super.visitWhileLoop(loop, p);
        }

        @Override
        public J visitForEachLoop(J.ForEachLoop loop, Integer p) {
            target(loop.getControl().getVariable(), DeclarationKind.LOCAL, Access.WRITE, false);
            read(loop.getControl().getIterable());
            read(loop.getBody());
            return loop;
        }

        private void target(J tree, DeclarationKind kind, Access access, boolean own) {
            J t = current(tree);
            result.locations.put(t.getId(), scope);
            if (t instanceof J.Identifier) {
                J.Identifier id = (J.Identifier) t;
                if (localName(id.getSimpleName())) {
                    Declaration declaration = declare(id, kind, own);
                    if (!own) {
                        result.references.add(new Reference(id, declaration, scope, access));
                    }
                } else if (!id.getSimpleName().isEmpty() && !"...".equals(id.getSimpleName()) &&
                           !SIMPLE_TARGET.matcher(id.getSimpleName()).matches()) {
                    unsupported(id, "The target is preserved as opaque identifier text");
                }
            } else if (t instanceof J.VariableDeclarations) {
                J.VariableDeclarations variables = (J.VariableDeclarations) t;
                read(variables.getTypeExpression());
                DeclarationKind parameterKind = own &&
                        (variables.getMarkers().findFirst(KeywordArgument.class).isPresent() ||
                         variables.getMarkers().findFirst(KeywordRestArgument.class).isPresent()) ?
                        DeclarationKind.KEYWORD_PARAMETER : kind;
                for (J.VariableDeclarations.NamedVariable variable : variables.getVariables()) {
                    J.VariableDeclarations.NamedVariable v = (J.VariableDeclarations.NamedVariable) current(variable);
                    result.locations.put(v.getId(), scope);
                    target(v.getName(), parameterKind, access, own);
                    read(v.getInitializer());
                }
            } else if (t instanceof Rb.MultipleAssignment) {
                Rb.MultipleAssignment multiple = (Rb.MultipleAssignment) t;
                multiple.getAssignments().forEach(a -> target(a, kind, access, own));
                multiple.getInitializers().forEach(this::read);
            } else if (t instanceof J.Parentheses) {
                target(((J.Parentheses<?>) t).getTree(), kind, access, own);
            } else if (t instanceof Rb.ExpressionStatement) {
                target(((Rb.ExpressionStatement) t).getExpression(), kind, access, own);
            } else if (t instanceof Rb.StatementExpression) {
                target(((Rb.StatementExpression) t).getStatement(), kind, access, own);
            } else if (t instanceof Rb.Splat) {
                target(((Rb.Splat) t).getValue(), kind, access, own);
            } else if (t instanceof Rb.BlockArgument) {
                target(((Rb.BlockArgument) t).getArgument(), kind, access, own);
            } else if (t instanceof Rb.Array) {
                ((Rb.Array) t).getElements().forEach(a -> target(a, kind, access, own));
            } else if (t instanceof J.Empty) {
                // Anonymous parameters and omitted values bind no name.
            } else if (own) {
                unsupported(t, "Unsupported parameter shape");
            } else {
                read(t);
            }
        }

        @Override
        public J visitCase(J.Case case_, Integer p) {
            if (case_.getMarkers().findFirst(PatternCase.class).isPresent()) {
                case_.getCaseLabels().forEach(this::pattern);
                case_.getStatements().forEach(this::read);
                read(case_.getBody());
                return case_;
            }
            return super.visitCase(case_, p);
        }

        private void pattern(J tree) {
            J t = current(tree);
            result.locations.put(t.getId(), scope);
            if (t instanceof J.Identifier) {
                target(t, DeclarationKind.LOCAL, Access.WRITE, false);
            } else if (t instanceof J.Parentheses) {
                pattern(((J.Parentheses<?>) t).getTree());
            } else if (t instanceof Rb.Array) {
                ((Rb.Array) t).getElements().forEach(this::pattern);
            } else if (t instanceof Rb.Hash) {
                ((Rb.Hash) t).getPairs().forEach(this::pattern);
            } else if (t instanceof Rb.Hash.KeyValue) {
                read(((Rb.Hash.KeyValue) t).getKey());
                pattern(((Rb.Hash.KeyValue) t).getValue());
            } else if (t instanceof Rb.Splat) {
                pattern(((Rb.Splat) t).getValue());
            } else if (t instanceof Rb.StructPattern) {
                read(((Rb.StructPattern) t).getConstant());
                pattern(((Rb.StructPattern) t).getPattern());
            } else if (t instanceof Rb.PatternBinding) {
                pattern(((Rb.PatternBinding) t).getPattern());
                pattern(((Rb.PatternBinding) t).getName());
            } else if (t instanceof Rb.PatternGuard) {
                pattern(((Rb.PatternGuard) t).getPattern());
                read(((Rb.PatternGuard) t).getCondition());
            } else if (t instanceof Rb.Binary && ((Rb.Binary) t).getOperator() == Rb.Binary.Type.PatternOr) {
                pattern(((Rb.Binary) t).getLeft());
                pattern(((Rb.Binary) t).getRight());
            } else {
                read(t);
            }
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, Integer p) {
            read(method.getSelect());
            method.getArguments().forEach(this::read);
            return method;
        }

        @Override
        public J visitFieldAccess(J.FieldAccess field, Integer p) {
            read(field.getTarget());
            return field;
        }

        @Override
        public J visitMemberReference(J.MemberReference member, Integer p) {
            read(member.getContaining());
            return member;
        }

        @Override
        public J visitSymbol(Rb.Symbol symbol, Integer p) {
            if (!(symbol.getName() instanceof J.Identifier)) {
                read(symbol.getName());
            }
            return symbol;
        }

        @Override
        public J visitAlias(Rb.Alias alias, Integer p) {
            if (!(alias.getNewName() instanceof J.Identifier)) {
                read(alias.getNewName());
            }
            if (!(alias.getExistingName() instanceof J.Identifier)) {
                read(alias.getExistingName());
            }
            return alias;
        }

        @Override
        public J visitUndef(Rb.Undef undef, Integer p) {
            undef.getNames().stream().filter(n -> !(n instanceof J.Identifier)).forEach(this::read);
            return undef;
        }

        @Override
        public J visitComplexString(Rb.ComplexString string, Integer p) {
            if ("/".equals(string.getDelimiter()) || string.getDelimiter().startsWith("%r")) {
                for (J part : string.getStrings()) {
                    if (part instanceof J.Literal && ((J.Literal) part).getValue() instanceof String) {
                        String value = (String) ((J.Literal) part).getValue();
                        if (value.contains("(?<") || value.contains("(?'")) {
                            unsupported(string, "Regexp named captures can bind locals hidden in literal text");
                            break;
                        }
                    }
                }
            }
            return super.visitComplexString(string, p);
        }

        @Override
        public J visitUnknown(J.Unknown unknown, Integer p) {
            unsupported(unknown, "Unknown syntax can hide local declarations or references");
            return unknown;
        }
    }

    private static boolean localName(String name) {
        return LOCAL_NAME.matcher(name).matches() &&
               !Arrays.asList("self", "nil", "true", "false", "__FILE__", "__LINE__", "__ENCODING__").contains(name);
    }
}
