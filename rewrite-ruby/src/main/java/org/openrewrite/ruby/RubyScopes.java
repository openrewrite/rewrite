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
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Computes Ruby lexical bindings from the tree held by a cursor, without parser metadata or type attribution. */
public final class RubyScopes {
    private static final Pattern LOCAL_NAME = Pattern.compile("[a-z_\\P{ASCII}][a-zA-Z0-9_\\P{ASCII}]*");
    private static final Pattern CONSTANT_PATH =
            Pattern.compile("(?:::)?[A-Z][\\p{L}\\p{N}_]*(?:::[A-Z][\\p{L}\\p{N}_]*)*");
    private static final Pattern SIMPLE_TARGET = Pattern.compile("[@$]*[\\p{L}\\p{N}_]+");

    private static final String CACHE = RubyScopes.class.getName() + ".analysis";
    private static final Pattern NUMBERED_PARAMETER = Pattern.compile("_[1-9]");
    private static final Set<String> NON_LOCALS = new HashSet<>(Arrays.asList(
            "alias", "and", "begin", "break", "case", "class", "def", "defined?", "do", "else", "elsif", "end",
            "ensure", "false", "for", "if", "in", "module", "next", "nil", "not", "or", "redo", "rescue", "retry",
            "return", "self", "super", "then", "true", "undef", "unless", "until", "when", "while", "yield",
            "__FILE__", "__LINE__", "__ENCODING__"));
    private static final Set<String> REFLECTIVE_LOCALS =
            new HashSet<>(Arrays.asList("eval", "binding", "local_variables"));

    private RubyScopes() {
    }

    /** Returns the lexical scope governing the current cursor, using the current trees on its path. */
    public static Scope scopeOf(Cursor cursor) {
        Analysis analysis = analyze(cursor);
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            if (c.getValue() instanceof Tree) {
                Scope scope = analysis.locations.get(((Tree) c.getValue()).getId());
                if (scope != null) {
                    return scope;
                }
            }
        }
        throw new IllegalArgumentException("The cursor has no Ruby lexical scope");
    }

    /** Returns the scope owner binding an identifier, or null for a method call or other nonlocal name. */
    public static @Nullable Tree resolve(Cursor cursor, J.Identifier identifier) {
        Analysis analysis = analyze(cursor);
        analysis.checkIdentifier(cursor, identifier);
        Declaration declaration = analysis.bindings.get(identifier.getId());
        return declaration == null ? null : declaration.scope.tree;
    }

    /** Reports whether an identifier is an assignment target, including compound assignments. */
    public static boolean isWrite(Cursor cursor, J.Identifier identifier) {
        Analysis analysis = analyze(cursor);
        analysis.checkIdentifier(cursor, identifier);
        Reference reference = analysis.occurrences.get(identifier.getId());
        return reference != null && reference.isWrite();
    }

    /** Returns the declaration and occurrences of the local binding visible from the cursor's scope. */
    public static List<Reference> referencesOf(Cursor cursor, String name) {
        Analysis analysis = analyze(cursor);
        Declaration declaration = scopeOf(cursor).lookup(name);
        if (declaration == null) {
            return Collections.emptyList();
        }
        return analysis.referencesByDeclaration.get(declaration);
    }

    static Analysis analyze(Cursor cursor) {
        Map<UUID, J> current = new HashMap<>();
        Cursor fileCursor = null;
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            if (c.getValue() instanceof J) {
                J tree = c.getValue();
                current.putIfAbsent(tree.getId(), tree);
                if (tree instanceof Rb.CompilationUnit) {
                    fileCursor = c;
                    break;
                }
            }
        }
        if (fileCursor == null) {
            throw new IllegalArgumentException("A cursor within a Ruby compilation unit is required");
        }
        Cache cached = fileCursor.getMessage(CACHE);
        if (cached != null && cached.matches(current)) {
            return cached.analysis;
        }
        Map<UUID, J> inputs = new HashMap<>();
        Map<UUID, J> overrides = new HashMap<>();
        Set<UUID> reached = new HashSet<>();
        Rb.CompilationUnit file = fileCursor.getValue();
        // Rebuild ancestors so returned reference cursors retain edits outside their own paths.
        Rb.CompilationUnit updated = (Rb.CompilationUnit) new RubyVisitor<Integer>() {
            @Override
            public J preVisit(J tree, Integer p) {
                J t = current.getOrDefault(tree.getId(), tree);
                if (current.containsKey(t.getId())) {
                    reached.add(t.getId());
                }
                if (t != tree) {
                    overrides.put(t.getId(), t);
                }
                return t;
            }

            @Override
            public J postVisit(J tree, Integer p) {
                J original = getCursor().getValue();
                J input = current.getOrDefault(original.getId(), original);
                if (tree != input) {
                    inputs.put(input.getId(), input);
                }
                return tree;
            }
        }.visitNonNull(file, 0);
        if (!reached.containsAll(current.keySet())) {
            throw new IllegalArgumentException(
                    "A tree on the cursor path is not reachable from the current Ruby compilation unit");
        }
        Scan scan = new Scan();
        scan.visit(updated, 0);
        Analysis analysis = scan.result;
        Set<UUID> cursorIds = new HashSet<>();
        analysis.declarations.forEach(d -> cursorIds.add(d.tree.getId()));
        analysis.references.forEach(r -> cursorIds.add(r.tree.getId()));
        Cache cache = new Cache(inputs, overrides, analysis);
        new RubyVisitor<Integer>() {
            @Override
            public J preVisit(J tree, Integer p) {
                analysis.trees.put(tree.getId(), tree);
                if (cursorIds.contains(tree.getId())) {
                    analysis.cursors.put(tree.getId(), getCursor());
                }
                if (tree instanceof Rb.CompilationUnit) {
                    getCursor().putMessage(CACHE, cache);
                }
                return tree;
            }
        }.visit(updated, 0,
                fileCursor.getParent() == null ? new Cursor(null, Cursor.ROOT_VALUE) : fileCursor.getParent());
        for (Declaration declaration : analysis.declarations) {
            if (declaration.tree instanceof J.Identifier) {
                analysis.bindings.put(declaration.tree.getId(), declaration);
            }
        }
        for (Reference reference : analysis.references) {
            reference.cursor = analysis.cursors.get(reference.tree.getId());
            if (reference.tree instanceof J.Identifier) {
                analysis.bindings.put(reference.tree.getId(), reference.declaration);
                analysis.occurrences.put(reference.tree.getId(), reference);
            }
        }
        for (Declaration declaration : analysis.declarations) {
            analysis.referencesByDeclaration.put(declaration, new ArrayList<>());
        }
        for (Reference reference : analysis.references) {
            analysis.referencesByDeclaration.get(reference.declaration).add(reference);
        }
        analysis.referencesByDeclaration.replaceAll((declaration, references) -> {
            if (references.stream().noneMatch(Reference::isDeclaration)) {
                Reference reference = new Reference(declaration.tree, declaration, declaration.scope, Access.DECLARE);
                reference.cursor = analysis.cursors.get(declaration.tree.getId());
                references.add(0, reference);
            }
            return Collections.unmodifiableList(references);
        });
        fileCursor.putMessage(CACHE, cache);
        return analysis;
    }

    @RequiredArgsConstructor
    private static final class Cache {
        private final Map<UUID, J> inputs;
        private final Map<UUID, J> overrides;
        private final Analysis analysis;

        private boolean matches(Map<UUID, J> path) {
            return path.entrySet().stream().allMatch(e -> analysis.trees.get(e.getKey()) == e.getValue()) ||
                   path.entrySet().stream().allMatch(e ->
                           inputs.getOrDefault(e.getKey(), analysis.trees.get(e.getKey())) == e.getValue()) &&
                   overrides.entrySet().stream().allMatch(e -> path.get(e.getKey()) == e.getValue());
        }
    }

    enum ScopeKind { FILE, BLOCK, LAMBDA, METHOD, CLASS, MODULE, SINGLETON_CLASS }

    enum DeclarationKind { PARAMETER, KEYWORD_PARAMETER, BLOCK_LOCAL, IMPLICIT_PARAMETER, LOCAL }

    enum Access { READ, WRITE, READ_WRITE, DECLARE }

    static final class Analysis {
        private final List<Scope> scopes = new ArrayList<>();
        private final List<Declaration> declarations = new ArrayList<>();
        private final List<Reference> references = new ArrayList<>();
        private final List<Unsupported> unsupported = new ArrayList<>();
        private final Map<UUID, Scope> locations = new HashMap<>();
        private final Map<UUID, J> trees = new HashMap<>();
        private final Map<UUID, Cursor> cursors = new HashMap<>();
        private final Map<UUID, Declaration> bindings = new HashMap<>();
        private final Map<UUID, Reference> occurrences = new HashMap<>();
        private final Map<Declaration, List<Reference>> referencesByDeclaration = new IdentityHashMap<>();

        List<Scope> getScopes() {
            return Collections.unmodifiableList(scopes);
        }

        List<Declaration> getDeclarations() {
            return Collections.unmodifiableList(declarations);
        }

        List<Reference> getReferences() {
            return Collections.unmodifiableList(references);
        }

        List<Unsupported> getUnsupported() {
            return Collections.unmodifiableList(unsupported);
        }

        @Nullable Scope scopeOf(Tree tree) {
            return locations.get(tree.getId());
        }

        private void checkIdentifier(Cursor cursor, J.Identifier identifier) {
            if (trees.get(identifier.getId()) == identifier) {
                Cursor at = cursors.get(identifier.getId());
                for (Cursor c = at; c != null; c = c.getParent()) {
                    if (c.getValue() == cursor.getValue() ||
                        c.getValue() instanceof Tree && cursor.getValue() instanceof Tree &&
                        ((Tree) c.getValue()).getId().equals(((Tree) cursor.getValue()).getId())) {
                        return;
                    }
                }
                if (at == null && cursor.getValue() instanceof Tree) {
                    J root = trees.get(((Tree) cursor.getValue()).getId());
                    boolean[] found = {false};
                    new RubyVisitor<Integer>() {
                        @Override
                        public J preVisit(J tree, Integer p) {
                            found[0] |= tree == identifier;
                            if (found[0]) {
                                stopAfterPreVisit();
                            }
                            return tree;
                        }
                    }.visit(root, 0);
                    if (found[0]) {
                        return;
                    }
                }
            }
            throw new IllegalArgumentException("The identifier is not held by the current cursor");
        }
    }

    /** A lexical scope with its own names and the outer locals it can capture. */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Scope {
        @Getter(AccessLevel.PACKAGE)
        private final Tree tree;
        @Getter(AccessLevel.PACKAGE)
        private final ScopeKind kind;
        @Getter(AccessLevel.PACKAGE)
        private final @Nullable Scope parent;
        @Getter(AccessLevel.PACKAGE)
        private final Analysis analysis;
        private final Map<String, Declaration> names = new LinkedHashMap<>();
        private final Map<String, Declaration> captured = new LinkedHashMap<>();
        private final Set<String> bareCalls = new LinkedHashSet<>();
        private boolean implicitParameters;

        /** Returns names bound here or used as bare calls that a new local could capture. */
        public Set<String> names() {
            Set<String> used = new LinkedHashSet<>(names.keySet());
            used.addAll(bareCalls);
            return Collections.unmodifiableSet(used);
        }

        /** Visits this scope and its lexical parents, stopping when the visitor returns false. */
        public void walk(Predicate<Scope> visit) {
            for (Scope s = this; s != null; s = s.parent) {
                if (!visit.test(s)) {
                    return;
                }
            }
        }

        /** Reports whether this scope binds or captures the given local name. */
        public boolean declares(String name) {
            return lookup(name) != null;
        }

        /** Returns the owner of the innermost scope binding the name, or null for an unbound name. */
        public @Nullable Tree declaringScope(String name) {
            Declaration declaration = lookup(name);
            return declaration == null ? null : declaration.scope.tree;
        }

        /** Returns unsupported local-binding regions in this scope and its lexical descendants. */
        public List<Unsupported> unsupported() {
            List<Unsupported> regions = new ArrayList<>();
            for (Unsupported region : analysis.unsupported) {
                for (Scope s = region.scope; s != null; s = s.parent) {
                    if (s == this) {
                        regions.add(region);
                        break;
                    }
                }
            }
            return Collections.unmodifiableList(regions);
        }

        private @Nullable Declaration lookup(String name) {
            Declaration declaration = names.get(name);
            return declaration == null ? captured.get(name) : declaration;
        }
    }

    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    static final class Declaration {
        private final String name;
        private final Tree tree;
        private final Scope scope;
        private final DeclarationKind kind;
    }

    /** A declaration or local occurrence, including writes hidden in a regexp literal. */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Reference {
        @Getter
        private final Tree tree;
        @Getter(AccessLevel.PACKAGE)
        private final Declaration declaration;
        @Getter(AccessLevel.PACKAGE)
        private final Scope scope;
        @Getter(AccessLevel.PACKAGE)
        private final Access access;
        private @Nullable Cursor cursor;

        /** Returns the current tree position of this occurrence. */
        public Cursor getCursor() {
            return Objects.requireNonNull(cursor);
        }

        /** Reports whether this occurrence declares the binding. */
        public boolean isDeclaration() {
            return tree == declaration.tree;
        }

        /** Reports whether this occurrence reads its local binding. */
        public boolean isRead() {
            return access == Access.READ || access == Access.READ_WRITE;
        }

        /** Reports whether this occurrence writes its local binding. */
        public boolean isWrite() {
            return access == Access.WRITE || access == Access.READ_WRITE;
        }

        /** Reports whether this occurrence captures a local declared in an outer scope. */
        public boolean isCaptured() {
            return scope != declaration.scope;
        }
    }

    /** A region whose syntax or reflective behavior prevents a complete account of local uses. */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Unsupported {
        @Getter
        private final Tree tree;
        @Getter(AccessLevel.PACKAGE)
        private final Scope scope;
        @Getter
        private final String reason;
    }

    private static final class Scan extends RubyVisitor<Integer> {
        private final Analysis result = new Analysis();
        private @Nullable Scope scope;

        @Override
        public J preVisit(J tree, Integer p) {
            if (scope != null) {
                result.locations.put(tree.getId(), scope);
            }
            return tree;
        }

        private void enter(Tree tree, ScopeKind kind, boolean implicit, Runnable body) {
            Scope previous = scope;
            scope = new Scope(tree, kind, previous, result);
            if (previous != null && (kind == ScopeKind.BLOCK || kind == ScopeKind.LAMBDA)) {
                scope.captured.putAll(previous.captured);
                scope.captured.putAll(previous.names);
            }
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
            return scope == null ? null : scope.lookup(name);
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
            int firstNestedScope = result.scopes.size();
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
                for (int i = firstNestedScope; i < result.scopes.size(); i++) {
                    result.scopes.get(i).captured.replaceAll((name, declaration) -> {
                        Declaration own = scope.names.get(name);
                        return own != null && outer.contains(declaration) ? own : declaration;
                    });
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
            if (scope.implicitParameters && (NUMBERED_PARAMETER.matcher(name).matches() || "it".equals(name)) &&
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
            } else {
                for (Scope enclosing = scope; enclosing != null; enclosing = enclosing.parent) {
                    enclosing.bareCalls.add(name);
                    if (enclosing.kind != ScopeKind.BLOCK && enclosing.kind != ScopeKind.LAMBDA) {
                        break;
                    }
                }
                if (REFLECTIVE_LOCALS.contains(name)) {
                    unsupported(identifier, "Receiverless " + name + " can access locals reflectively");
                }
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
            result.locations.put(tree.getId(), scope);
            if (tree instanceof J.Identifier) {
                J.Identifier id = (J.Identifier) tree;
                if (localName(id.getSimpleName())) {
                    Declaration declaration = declare(id, kind, own);
                    if (!own) {
                        result.references.add(new Reference(id, declaration, scope, access));
                    }
                } else if (!id.getSimpleName().isEmpty() && !"...".equals(id.getSimpleName()) &&
                           !SIMPLE_TARGET.matcher(id.getSimpleName()).matches()) {
                    unsupported(id, "The target is preserved as opaque identifier text");
                }
            } else if (tree instanceof J.VariableDeclarations) {
                J.VariableDeclarations variables = (J.VariableDeclarations) tree;
                read(variables.getTypeExpression());
                DeclarationKind parameterKind = own &&
                        (variables.getMarkers().findFirst(KeywordArgument.class).isPresent() ||
                         variables.getMarkers().findFirst(KeywordRestArgument.class).isPresent()) ?
                        DeclarationKind.KEYWORD_PARAMETER : kind;
                for (J.VariableDeclarations.NamedVariable variable : variables.getVariables()) {
                    result.locations.put(variable.getId(), scope);
                    target(variable.getName(), parameterKind, access, own);
                    read(variable.getInitializer());
                }
            } else if (tree instanceof Rb.MultipleAssignment) {
                Rb.MultipleAssignment multiple = (Rb.MultipleAssignment) tree;
                multiple.getAssignments().forEach(a -> target(a, kind, access, own));
                multiple.getInitializers().forEach(this::read);
            } else if (tree instanceof J.Parentheses) {
                target(((J.Parentheses<?>) tree).getTree(), kind, access, own);
            } else if (tree instanceof Rb.ExpressionStatement) {
                target(((Rb.ExpressionStatement) tree).getExpression(), kind, access, own);
            } else if (tree instanceof Rb.StatementExpression) {
                target(((Rb.StatementExpression) tree).getStatement(), kind, access, own);
            } else if (tree instanceof Rb.Splat) {
                target(((Rb.Splat) tree).getValue(), kind, access, own);
            } else if (tree instanceof Rb.BlockArgument) {
                target(((Rb.BlockArgument) tree).getArgument(), kind, access, own);
            } else if (tree instanceof Rb.Array) {
                ((Rb.Array) tree).getElements().forEach(a -> target(a, kind, access, own));
            } else if (tree instanceof J.Empty) {
                // Anonymous parameters and omitted values bind no name.
            } else if (own) {
                unsupported(tree, "Unsupported parameter shape");
            } else {
                read(tree);
            }
        }

        @Override
        public J visitCase(J.Case caseStatement, Integer p) {
            if (caseStatement.getMarkers().findFirst(PatternCase.class).isPresent()) {
                caseStatement.getCaseLabels().forEach(this::pattern);
                caseStatement.getStatements().forEach(this::read);
                read(caseStatement.getBody());
                return caseStatement;
            }
            return super.visitCase(caseStatement, p);
        }

        private void pattern(J tree) {
            result.locations.put(tree.getId(), scope);
            if (tree instanceof J.Identifier) {
                target(tree, DeclarationKind.LOCAL, Access.WRITE, false);
            } else if (tree instanceof J.Parentheses) {
                pattern(((J.Parentheses<?>) tree).getTree());
            } else if (tree instanceof Rb.Array) {
                ((Rb.Array) tree).getElements().forEach(this::pattern);
            } else if (tree instanceof Rb.Hash) {
                ((Rb.Hash) tree).getPairs().forEach(this::pattern);
            } else if (tree instanceof Rb.Hash.KeyValue) {
                read(((Rb.Hash.KeyValue) tree).getKey());
                pattern(((Rb.Hash.KeyValue) tree).getValue());
            } else if (tree instanceof Rb.Splat) {
                pattern(((Rb.Splat) tree).getValue());
            } else if (tree instanceof Rb.StructPattern) {
                read(((Rb.StructPattern) tree).getConstant());
                pattern(((Rb.StructPattern) tree).getPattern());
            } else if (tree instanceof Rb.PatternBinding) {
                pattern(((Rb.PatternBinding) tree).getPattern());
                pattern(((Rb.PatternBinding) tree).getName());
            } else if (tree instanceof Rb.PatternGuard) {
                pattern(((Rb.PatternGuard) tree).getPattern());
                read(((Rb.PatternGuard) tree).getCondition());
            } else if (tree instanceof Rb.Binary && ((Rb.Binary) tree).getOperator() == Rb.Binary.Type.PatternOr) {
                pattern(((Rb.Binary) tree).getLeft());
                pattern(((Rb.Binary) tree).getRight());
            } else {
                read(tree);
            }
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, Integer p) {
            String name = method.getSimpleName();
            if (method.getSelect() == null && REFLECTIVE_LOCALS.contains(name)) {
                unsupported(method, "Receiverless " + name + " can access locals reflectively");
            } else if (("instance_eval".equals(name) || "class_eval".equals(name) || "module_eval".equals(name) ||
                        "eval".equals(name) && kernel(method.getSelect())) &&
                       method.getArguments().stream().anyMatch(argument ->
                               !(argument instanceof J.Empty || argument instanceof Rb.Block ||
                                 argument instanceof Rb.BlockArgument))) {
                unsupported(method, "String evaluation with " + name + " can access locals reflectively");
            }
            read(method.getSelect());
            method.getArguments().forEach(this::read);
            return method;
        }

        private boolean kernel(@Nullable Expression receiver) {
            if (receiver instanceof J.Parentheses) {
                return kernel((Expression) ((J.Parentheses<?>) receiver).getTree());
            }
            return receiver instanceof J.Identifier &&
                   "Kernel".equals(((J.Identifier) receiver).getSimpleName()) ||
                   receiver instanceof J.MemberReference &&
                   ((J.MemberReference) receiver).getContaining() instanceof J.Empty &&
                   "Kernel".equals(((J.MemberReference) receiver).getReference().getSimpleName());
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
        public J visitBinary(Rb.Binary binary, Integer p) {
            if (binary.getOperator() != Rb.Binary.Type.Match) {
                return super.visitBinary(binary, p);
            }
            read(binary.getLeft());
            read(binary.getRight());
            J left = binary.getLeft();
            while (left instanceof J.Parentheses || left instanceof Rb.ExpressionStatement ||
                   left instanceof Rb.StatementExpression) {
                left = left instanceof J.Parentheses ? ((J.Parentheses<?>) left).getTree() :
                        left instanceof Rb.ExpressionStatement ? ((Rb.ExpressionStatement) left).getExpression() :
                                ((Rb.StatementExpression) left).getStatement();
            }
            if (left instanceof Rb.ComplexString) {
                Rb.ComplexString regexp = (Rb.ComplexString) left;
                if (("/".equals(regexp.getDelimiter()) || regexp.getDelimiter().startsWith("%r")) &&
                    regexp.getStrings().stream().allMatch(part ->
                            part instanceof J.Literal && ((J.Literal) part).getValue() instanceof String)) {
                    StringBuilder pattern = new StringBuilder();
                    regexp.getStrings().forEach(part -> pattern.append(((J.Literal) part).getValue()));
                    boolean extended = regexp.getRegexpOptions().contains(Rb.ComplexString.RegexpOptions.Extended);
                    for (String name : namedCaptures(pattern.toString(), extended)) {
                        Declaration declaration = resolve(name);
                        if (declaration == null) {
                            declaration = new Declaration(name, regexp, scope, DeclarationKind.LOCAL);
                            scope.names.put(name, declaration);
                            result.declarations.add(declaration);
                        }
                        result.references.add(new Reference(regexp, declaration, scope, Access.WRITE));
                    }
                }
            }
            return binary;
        }

        @Override
        public J visitUnknown(J.Unknown unknown, Integer p) {
            unsupported(unknown, "Unknown syntax can hide local declarations or references");
            return unknown;
        }
    }

    private static Set<String> namedCaptures(String pattern, boolean extended) {
        Set<String> names = new LinkedHashSet<>();
        Deque<Boolean> groups = new ArrayDeque<>();
        Deque<Integer> characterClasses = new ArrayDeque<>();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '[') {
                characterClasses.push(i);
                continue;
            }
            if (!characterClasses.isEmpty()) {
                int start = characterClasses.peek();
                if (c == ']' && i != start + 1 && !(i == start + 2 && pattern.charAt(start + 1) == '^')) {
                    characterClasses.pop();
                }
                continue;
            }
            if (extended && c == '#') {
                while (i + 1 < pattern.length() && pattern.charAt(i + 1) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == ')') {
                if (!groups.isEmpty()) {
                    extended = groups.pop();
                }
                continue;
            }
            if (c != '(') {
                continue;
            }
            if (pattern.startsWith("(?#", i)) {
                i += 3;
                while (i < pattern.length() && pattern.charAt(i) != ')') {
                    if (pattern.charAt(i) == '\\') {
                        i++;
                    }
                    i++;
                }
                continue;
            }
            if (pattern.startsWith("(?", i)) {
                int option = i + 2;
                boolean nextExtended = extended;
                boolean enabled = true;
                while (option < pattern.length() && "imxadu-".indexOf(pattern.charAt(option)) >= 0) {
                    char flag = pattern.charAt(option++);
                    if (flag == '-') {
                        enabled = false;
                    } else if (flag == 'x') {
                        nextExtended = enabled;
                    }
                }
                if (option > i + 2 && option < pattern.length() &&
                    (pattern.charAt(option) == ':' || pattern.charAt(option) == ')')) {
                    if (pattern.charAt(option) == ':') {
                        groups.push(extended);
                    }
                    extended = nextExtended;
                    i = option;
                    continue;
                }
                if (i + 3 < pattern.length() && (pattern.charAt(i + 2) == '<' || pattern.charAt(i + 2) == '\'')) {
                    char end = pattern.charAt(i + 2) == '<' ? '>' : '\'';
                    int to = pattern.indexOf(end, i + 3);
                    if (to >= 0) {
                        String name = pattern.substring(i + 3, to);
                        if (localName(name)) {
                            names.add(name);
                        }
                    }
                }
            }
            groups.push(extended);
        }
        return names;
    }

    private static boolean localName(String name) {
        return LOCAL_NAME.matcher(name).matches() && !Character.isUpperCase(name.codePointAt(0)) &&
               !Character.isTitleCase(name.codePointAt(0)) && !NON_LOCALS.contains(name);
    }
}
