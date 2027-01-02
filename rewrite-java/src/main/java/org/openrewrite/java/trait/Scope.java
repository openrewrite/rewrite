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
package org.openrewrite.java.trait;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.Incubating;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.trait.Trait;

import javax.lang.model.SourceVersion;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * One lexical scope of the tree, asked about the names visible from a position inside it, by Java's binding rules.
 * <p>
 * Which question to ask:
 * <ul>
 * <li>A name for a variable the recipe declares: {@link #freeName(String, Predicate)}.</li>
 * <li>The declaration an identifier reads: {@link VariableAccess#getBinding()}, or {@link #lookup(String)} from
 * its position.</li>
 * <li>The binding of a declaration at hand, and from it the scope declaring it: {@link #bindingOf(Cursor, J)}.</li>
 * <li>The declaration of a binding at hand, to read its initializer or modifiers:
 * {@link Binding#getDeclaration()}.</li>
 * <li>Whether a rename keeps every name reading what it reads now: {@link Binding#canRenameTo(String)}.</li>
 * <li>Whether a block's statements can move out of it: {@link #canMoveBefore(Cursor)} and
 * {@link #canMoveAfter(Cursor)}.</li>
 * <li>Whether an expression can be evaluated earlier in its block, as an argument folded into an earlier call
 * is: {@link #canEvaluateBefore(Cursor, Cursor)}.</li>
 * <li>Whether code can move into a lambda: {@link #lambdaCanCapture(Collection)}. That a local
 * {@link Binding#isEffectivelyFinal() is effectively final} does not tell, since a lambda cannot assign a local it
 * captures.</li>
 * <li>Whether a local or parameter is ever written: a {@link VariableAccess#isWriteAccess() write} among its
 * {@link Binding#references()}. A field's references are only those of its own class.</li>
 * <li>Whether code can use a variable or method already in reach: {@link #canReference(Binding)}. A visible name
 * is not always one the code may use, as an instance field is visible in a static method that cannot read it.</li>
 * </ul>
 * <p>
 * Every question takes a cursor that holds each tree up to the source file. For a tree the visitor has not reached,
 * {@link #cursorTo(Cursor, J)} gives one.
 * <p>
 * {@link Binding#references()} walks the binding's whole scope, which for a field is its class, and
 * {@link #referencedWithin(Cursor)} resolves every name in its region. A recipe that can often decide from the tree
 * at hand asks them only where it cannot.
 *
 * @deprecated Scope and binding analysis is moving to {@code rewrite-program-analysis}, which can answer these
 * questions more fully. Do not build new recipes on this class.
 */
@Deprecated
@Incubating(since = "8.113.0")
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class Scope implements Trait<J> {
    private static final String BINDINGS = Scope.class.getName() + ".bindings";
    private static final String MEMBER_TYPES = Scope.class.getName() + ".memberTypes";
    private static final String REFERENCES = Scope.class.getName() + ".references";
    private static final String SPELLED = Scope.class.getName() + ".spelled";

    /**
     * The tree that opens the scope.
     */
    Cursor cursor;

    /**
     * Where the questions are asked from, at or below the scope's tree. {@link #at(Cursor)} takes it from its
     * cursor. Another one asks this scope from a place that opens a scope of its own.
     */
    @With
    Cursor position;

    /**
     * The innermost scope holding the position.
     */
    public static Scope at(Cursor position) {
        Cursor scope = enclosingScope(position);
        if (scope == null) {
            throw new IllegalArgumentException("No scope encloses the cursor");
        }
        return new Scope(scope, position);
    }

    /**
     * The scope around this one, asked from the same position.
     */
    public Optional<Scope> enclosing() {
        Cursor scope = cursor.getParent() == null ? null : enclosingScope(cursor.getParent());
        return scope == null ? Optional.empty() : Optional.of(new Scope(scope, position));
    }

    /**
     * Every name this scope binds itself, in every namespace, wherever in it each one becomes visible.
     */
    public List<Binding> getBindings() {
        // Kept per source file and by tree identity, so a cursor built by hand finds them and an edited copy does not
        Map<Object, List<Binding>> bindings = perSourceFile(cursor).computeMessageIfAbsent(BINDINGS, k -> new IdentityHashMap<>());
        List<Binding> own = bindings.get(cursor.getValue());
        if (own == null) {
            own = bindings(cursor);
            bindings.put(cursor.getValue(), own);
        }
        return own;
    }

    /**
     * Every binding visible at the position, innermost first, leaving out any a nearer binding of its name and
     * namespace shadows.
     */
    public Stream<Binding> visible() {
        Set<String> seen = new HashSet<>();
        List<Binding> visible = new ArrayList<>();
        for (Scope scope = this; scope != null; scope = scope.enclosing().orElse(null)) {
            for (Binding binding : scope.getBindings()) {
                if (isVisibleAt(binding, position) && seen.add(binding.getNamespace() + " " + binding.getName())) {
                    visible.add(binding);
                }
            }
        }
        return visible.stream();
    }

    /**
     * The innermost variable of a simple name that is visible at the position.
     */
    public Optional<Binding> lookup(String name) {
        return lookup(name, Namespace.VARIABLE);
    }

    /**
     * The innermost binding of a simple name in a namespace that is visible at the position. A type of the same
     * package, a type an on-demand import brings in, and an inherited member type of a class in another file that
     * this file never names are not bound, so no type binding does not mean the name is free.
     */
    public Optional<Binding> lookup(String name, Namespace namespace) {
        for (Scope scope = this; scope != null; scope = scope.enclosing().orElse(null)) {
            for (Binding binding : scope.getBindings()) {
                if (binding.getNamespace() == namespace && binding.getName().equals(name) &&
                    isVisibleAt(binding, position)) {
                    return Optional.of(binding);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a binding is in scope at the position.
     */
    public boolean isVisible(Binding binding) {
        return isVisibleAt(binding, position);
    }

    /**
     * Whether an identifier written at the position could refer to the binding by its simple name, in code the
     * language accepts. It could not where another binding shadows this one, where an instance member or a class's
     * type parameter is named from a static context, where the member is used before it is initialized,
     * or where a local that is not effectively final is read from inside a lambda or a class body. Whether a local
     * declared without an initializer has been assigned by then is not checked.
     */
    public boolean canReference(Binding binding) {
        Binding innermost = lookup(binding.name, binding.namespace).orElse(null);
        // A scope binds each overload of a method, and a call by the name reaches any of them
        if (innermost == null || !(innermost.equals(binding) ||
                                   binding.namespace == Namespace.METHOD && isTree(innermost.scope, binding.scope) &&
                                   isVisible(binding))) {
            return false;
        }
        if (binding.isLocal()) {
            return binding.namespace != Namespace.VARIABLE || canCapture(binding);
        }
        Object scopeTree = binding.scope.getValue();
        boolean typeParameter = binding.getTree() instanceof J.Identifier &&
                                binding.cursor.getParentTreeCursor().getValue() instanceof J.TypeParameter;
        boolean needsInstance = (scopeTree instanceof J.ClassDeclaration || scopeTree instanceof J.NewClass) &&
                                (binding.namespace == Namespace.TYPE ? typeParameter : !isStatic(binding));
        return !isUsedBeforeInitialized(binding, position) &&
               (!needsInstance || hasInstanceOf(binding.scope, !typeParameter));
    }

    /**
     * Whether code at the position can read the local from where it stands. From inside a lambda or a class body
     * the local must be effectively final, and a static class declared in a method reads none of the method's
     * locals.
     */
    private boolean canCapture(Binding local) {
        boolean captured = false;
        for (Cursor c = position; c != null && !isTree(c, local.scope); c = c.getParent()) {
            Object tree = c.getValue();
            if (tree instanceof J.ClassDeclaration && isStaticContext(c)) {
                return false;
            }
            captured |= tree instanceof J.Lambda || tree instanceof J.ClassDeclaration ||
                        tree instanceof J.NewClass && ((J.NewClass) tree).getBody() != null;
        }
        return !captured || local.isEffectivelyFinal();
    }

    /**
     * Whether code at the position runs with an instance of the class, which a static context between the two rules
     * out. With {@code constructed}, the arguments of {@code this(..)} or {@code super(..)} rule it out too, since
     * the object under construction is no instance yet.
     */
    private boolean hasInstanceOf(Cursor classScope, boolean constructed) {
        boolean constructorCall = false;
        for (Cursor c = position; c != null && !isTree(c, classScope); c = c.getParent()) {
            Object tree = c.getValue();
            if (isStaticContext(c)) {
                return false;
            } else if (tree instanceof J.ClassDeclaration) {
                constructorCall = false;
            } else if (tree instanceof J.MethodInvocation && ((J.MethodInvocation) tree).getSelect() == null) {
                String name = ((J.MethodInvocation) tree).getSimpleName();
                constructorCall |= "this".equals(name) || "super".equals(name);
            }
        }
        return !(constructed && constructorCall);
    }

    private static boolean isTree(Cursor cursor, Cursor other) {
        return cursor.getValue() instanceof J && cursor.<J>getValue().getId().equals(other.<J>getValue().getId());
    }

    private static int indexOf(List<? extends J> trees, J tree) {
        for (int i = 0; i < trees.size(); i++) {
            if (trees.get(i).getId().equals(tree.getId())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Whether the member needs no instance of the class binding it, going by its attributed flags or by a static
     * context between its declaration and that class.
     */
    private static boolean isStatic(Binding member) {
        if (member.type instanceof JavaType.Variable && ((JavaType.Variable) member.type).hasFlags(Flag.Static) ||
            member.type instanceof JavaType.Method && ((JavaType.Method) member.type).hasFlags(Flag.Static)) {
            return true;
        }
        if (member.getTree() instanceof J.Identifier) {
            for (Cursor c = member.cursor.getParent(); c != null && !isTree(c, member.scope); c = c.getParent()) {
                if (isStaticContext(c)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether a new variable declared at the position can take the name. It cannot take a reserved word, a name
     * visible at the position, a variable this scope binds, or any name this scope spells, whether or not anything
     * declares it, other than a member's name after a dot. Counting what the scope spells keeps clear of later
     * declarations in any language. Counting what it binds covers a name it never spells, as a class's inherited
     * field, when asked from the class itself. A field of an enclosing class counts as taken, though a new field
     * could take its name and hide it.
     */
    public boolean isFree(String name) {
        Map<Object, Set<String>> spelled = perSourceFile(cursor).computeMessageIfAbsent(SPELLED, k -> new IdentityHashMap<>());
        Set<String> inScope = spelled.get(cursor.getValue());
        if (inScope == null) {
            inScope = namesSpelledWithin(cursor);
            spelled.put(cursor.getValue(), inScope);
        }
        if (SourceVersion.isKeyword(name) || inScope.contains(name)) {
            return false;
        }
        for (Binding binding : getBindings()) {
            if (binding.namespace == Namespace.VARIABLE && binding.name.equals(name)) {
                return false;
            }
        }
        return !lookup(name).isPresent();
    }

    /**
     * A free name for a new variable declared at the position, which is {@code preferred} or that name with a
     * number counted up. A preferred name that ends in digits counts on from them, so {@code oauth2} gives
     * {@code oauth3}. Another way of making names can try its own candidates on {@link #isFree(String)}.
     */
    public String freeName(String preferred) {
        return freeName(preferred, name -> false);
    }

    /**
     * A free name as {@link #freeName(String)} gives, passing over any name {@code alsoTaken} accepts, as one handed
     * out earlier in the same visit is.
     */
    public String freeName(String preferred, Predicate<String> alsoTaken) {
        Predicate<String> taken = name -> alsoTaken.test(name) || !isFree(name);
        if (!taken.test(preferred)) {
            return preferred;
        }
        int digits = preferred.length();
        while (digits > 0 && Character.isDigit(preferred.charAt(digits - 1))) {
            digits--;
        }
        String base = preferred;
        long count = 0;
        if (digits < preferred.length() && preferred.length() - digits < 18) {
            base = preferred.substring(0, digits);
            count = Long.parseLong(preferred.substring(digits));
        }
        String candidate;
        do {
            candidate = base + ++count;
        } while (taken.test(candidate));
        return candidate;
    }

    /**
     * Whether this scope's statements could stand just before the statement, with every name meaning what it means
     * now. The rules are those of {@link #canMoveAfter(Cursor)}, and the statement itself counts among those the
     * moved names come into scope for, apart from the part of it that is this scope.
     */
    public boolean canMoveBefore(Cursor statement) {
        return canMove(statement, false);
    }

    /**
     * Whether this scope's statements could stand just after the statement, which is a statement of a block, with
     * every name meaning what it means now. Any of these prevents it:
     * <ul>
     * <li>A name this scope binds meets a local there that the language forbids declaring again. So does a local
     * declared deeper in the moved code, where that code leaves a class body.</li>
     * <li>A statement from there to the end of the block declares one of those names, or reads one from outside
     * itself.</li>
     * <li>The moved code reads a name that is bound differently there, as a member of an anonymous class it leaves
     * is, or names {@code this} or {@code super} of a class it leaves.</li>
     * </ul>
     * Only names are looked at, so a {@code return} or {@code break} among the statements is the caller's to check.
     * <p>
     * To ask about some of a block's statements, ask the scope of a copy of the block that holds only those.
     */
    public boolean canMoveAfter(Cursor statement) {
        return canMove(statement, true);
    }

    private boolean canMove(Cursor statement, boolean after) {
        Cursor holder = statement.getParentTreeCursor();
        if (!(holder.getValue() instanceof J.Block)) {
            return false;
        }
        J.Block block = holder.getValue();
        List<Statement> statements = block.getStatements();
        int index = 0;
        while (index < statements.size() && !statements.get(index).getId().equals(statement.<J>getValue().getId())) {
            index++;
        }
        if (index == statements.size()) {
            return false;
        }
        List<Cursor> inScope = new ArrayList<>();
        if (!after) {
            inScope.add(statement);
        }
        for (Statement later : statements.subList(index + 1, statements.size())) {
            inScope.add(new Cursor(holder, later));
        }
        Cursor position;
        if (inScope.isEmpty()) {
            // Nothing follows the statement, so a statement added to a copy of the block stands for the place after it
            J.Empty end = new J.Empty(Tree.randomId(), Space.EMPTY, Markers.EMPTY);
            position = new Cursor(new Cursor(holder.getParentOrThrow(), block.withStatements(ListUtils.concat(statements, end))), end);
        } else {
            position = inScope.get(0);
        }
        Cursor around = position.getParentTreeCursor();
        Scope destination = at(around).withPosition(position);
        Cursor into = enclosingScope(holder);
        if (into == null) {
            return false;
        }
        J moving = getTree();
        Set<String> own = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (Binding binding : getBindings()) {
            own.add(binding.namespace + " " + binding.name);
            names.add(binding.name);
            Binding met = destination.lookup(binding.name, binding.namespace).orElse(null);
            // The class body is looked for from the block, since the statement at the position may itself be a class
            if (met != null && (met.scope.<J>getValue().getId().equals(into.<J>getValue().getId()) ||
                                met.isLocal() && !crossesClassBody(around, met.scope))) {
                return false;
            }
        }
        if (crossesClassBody(cursor, into)) {
            // Inside the class body a local at any depth could shadow one outside it, which it cannot once moved.
            // One declared in a class body deeper still is refused too, though it could stay.
            for (Binding nested : (Iterable<Binding>) declaredWithin(cursor)::iterator) {
                if (nested.isLocal() && destination.lookup(nested.name, nested.namespace)
                        .filter(met -> met.isLocal() && !crossesClassBody(around, met.scope)).isPresent()) {
                    return false;
                }
            }
        }
        if (!own.isEmpty()) {
            for (Cursor region : inScope) {
                if (declaredWithin(region).anyMatch(binding -> own.contains(binding.namespace + " " + binding.name) &&
                                                               !isUnder(binding.cursor, moving)) ||
                    referenced(region, names).anyMatch(binding -> own.contains(binding.namespace + " " + binding.name))) {
                    return false;
                }
            }
        }
        for (Binding read : (Iterable<Binding>) referencedWithin(cursor)::iterator) {
            // What the statement declares is not in scope before it, though a local class is visible at its own
            // declaration
            if (!after && isUnder(read.cursor, statement.getValue()) ||
                !destination.lookup(read.name, read.namespace).filter(read::equals).isPresent()) {
                return false;
            }
        }
        return !(crossesClassBody(cursor, into) && namesThisOrSuper(cursor));
    }

    /**
     * Whether the regions could be the body of a lambda written where they stand, going by the locals they read and
     * assign from outside themselves. Each such local must be effectively final, and the regions must not assign it.
     * A local declared without an initializer and assigned once is effectively final, yet a lambda cannot assign it.
     * A local declared in one of the regions is inside for all of them. The body of a local or anonymous class is
     * held to the same rule. Java's rule is applied in every language, so the answer may be no where a language's
     * lambdas capture more. Only captures are looked at. Whether the code throws a checked exception that the
     * lambda's functional interface does not declare is the caller's to check.
     */
    public static boolean lambdaCanCapture(Collection<Cursor> regions) {
        List<References> within = new ArrayList<>();
        for (Cursor region : regions) {
            within.add(referencesWithin(region));
        }
        for (Cursor region : regions) {
            for (Binding binding : (Iterable<Binding>) referencedWithin(region)::iterator) {
                if (binding.namespace != Namespace.VARIABLE || !binding.isLocal() ||
                    regions.stream().anyMatch(other -> isUnder(binding.cursor, other.getValue()))) {
                    continue;
                }
                if (within.stream().anyMatch(references -> references.writesOf(binding).findAny().isPresent()) ||
                    !binding.isEffectivelyFinal()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether the expression, evaluated just before the statement instead of where it stands, would read the same
     * variables with nothing having assigned them in between. The statement is one of a block around the
     * expression, the one holding the expression or one before it. Either of these prevents it:
     * <ul>
     * <li>A name the expression reads is bound differently just before the statement, or not yet, as one is that
     * the statement or a later one declares.</li>
     * <li>A statement from that one to the expression's own assigns a variable the expression reads, by its simple
     * name or as a field selected from a class around it, as {@code this.name} is.</li>
     * <li>The expression names {@code this} or {@code super} of a class whose body lies between it and the
     * block.</li>
     * </ul>
     * Only names are looked at. A method called in between may change a field or an object the expression reads,
     * and what evaluating the expression earlier does to the statements it passes is the caller's to check.
     */
    public static boolean canEvaluateBefore(Cursor expression, Cursor statement) {
        Cursor holder = statement.getParentTreeCursor();
        if (!(holder.getValue() instanceof J.Block)) {
            return false;
        }
        List<Statement> statements = holder.<J.Block>getValue().getStatements();
        int from = indexOf(statements, statement.getValue());
        int to = -1;
        for (Cursor c = expression; c != null && to < 0 && !isTree(c, holder); c = c.getParent()) {
            if (c.getValue() instanceof J) {
                to = indexOf(statements, c.getValue());
            }
        }
        if (from < 0 || to < from || crossesClassBody(expression, holder) && namesThisOrSuper(expression)) {
            return false;
        }
        List<References> between = new ArrayList<>();
        for (Statement passed : statements.subList(from, to + 1)) {
            between.add(referencesWithin(new Cursor(holder, passed)));
        }
        Scope destination = at(holder).withPosition(statement);
        for (Binding read : (Iterable<Binding>) referencedWithin(expression)::iterator) {
            if (isUnder(read.cursor, statement.getValue()) ||
                !destination.lookup(read.name, read.namespace).filter(read::equals).isPresent() ||
                read.namespace == Namespace.VARIABLE &&
                between.stream().anyMatch(references -> references.writesOf(read).findAny().isPresent())) {
                return false;
            }
        }
        for (Binding field : selectedWithin(expression)) {
            if (between.stream().anyMatch(references -> references.writesOf(field).findAny().isPresent())) {
                return false;
            }
        }
        return true;
    }

    /**
     * The fields of the classes around the region that its tree selects with a dot, as {@code this.name} does.
     * {@link #referencedWithin(Cursor)} leaves them out, since such a name is not looked up in scope.
     */
    private static Set<Binding> selectedWithin(Cursor region) {
        Set<Binding> selected = new LinkedHashSet<>();
        new JavaIsoVisitor<Set<Binding>>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Set<Binding> found) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                if (parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier) {
                    new VariableAccess(getCursor()).getBinding().ifPresent(found::add);
                }
                return identifier;
            }
        }.visit(region.getValue(), selected, region.getParentOrThrow());
        return selected;
    }

    /**
     * The cursor of a tree under the one the given cursor holds, with every tree between the two. A cursor built by
     * hand that leaves one out, as {@code new Cursor(methodBody, lambdaBody)} leaves out the lambda, hides what that
     * tree binds. The tree is found by its id, so it may be an edited copy, which the cursor returned then holds.
     * The trees above it are those of the given cursor, so a visit method that has edited its tree passes the
     * cursor {@code updateCursor} gives for the edited one.
     *
     * @throws IllegalArgumentException where the tree is not under the cursor's tree
     */
    public static Cursor cursorTo(Cursor from, J tree) {
        Cursor found = find(from, tree);
        if (found == null) {
            throw new IllegalArgumentException("The tree is not under the cursor's tree");
        }
        return found.getValue() == tree ? found : new Cursor(found.getParent(), tree);
    }

    /**
     * The cursor of the tree with the given tree's id, at or under the cursor's tree.
     */
    private static @Nullable Cursor find(Cursor from, J tree) {
        if (!(from.getValue() instanceof Tree)) {
            return null;
        }
        if (from.<Tree>getValue().getId().equals(tree.getId())) {
            return from;
        }
        Cursor[] found = {null};
        new JavaIsoVisitor<Integer>() {
            @Override
            public @Nullable J visit(@Nullable Tree visited, Integer p) {
                return found[0] == null ? super.visit(visited, p) : (J) visited;
            }

            @Override
            public @Nullable J preVisit(J visited, Integer p) {
                if (visited.getId().equals(tree.getId())) {
                    found[0] = getCursor();
                    stopAfterPreVisit();
                }
                return visited;
            }
        }.visit(from.getValue(), 0, from.getParentOrThrow());
        if (found[0] == null) {
            return null;
        }
        // The visitor makes a cursor of its own for the given cursor's tree. The path is rebuilt on the given one,
        // so that its messages are reached from the cursor returned.
        Deque<Object> below = new ArrayDeque<>();
        for (Cursor c = found[0]; c.getValue() != from.getValue(); c = c.getParentOrThrow()) {
            below.push(c.getValue());
        }
        Cursor cursor = from;
        for (Object value : below) {
            cursor = new Cursor(cursor, value);
        }
        return cursor;
    }

    /**
     * The binding a declaration introduces, found from a cursor on the declaration, above it, or anywhere in the
     * scope that binds it. The declaration is a named variable, a method or a class, or the identifier that names one.
     */
    public static Optional<Binding> bindingOf(Cursor cursor, J declaration) {
        J.Identifier name = declaration instanceof J.Identifier ? (J.Identifier) declaration :
                declaration instanceof J.VariableDeclarations.NamedVariable ? ((J.VariableDeclarations.NamedVariable) declaration).getName() :
                declaration instanceof J.MethodDeclaration ? ((J.MethodDeclaration) declaration).getName() :
                declaration instanceof J.ClassDeclaration ? ((J.ClassDeclaration) declaration).getName() : null;
        if (name == null) {
            return Optional.empty();
        }
        Cursor found = find(cursor, name);
        return Optional.ofNullable(found != null ? Binding.declaredBy(found) : Binding.declaredBy(cursor, name));
    }

    /**
     * The bindings declared anywhere under the region's tree, in source order.
     */
    public static Stream<Binding> declaredWithin(Cursor region) {
        // Read from the region's own tree, which may be an edited copy its ancestors do not hold yet.
        J regionTree = region.getValue();
        Map<UUID, Binding> byIdentifier = new HashMap<>();
        List<Binding> onStatements = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public @Nullable J preVisit(J tree, Integer p) {
                boolean scope = isScope(getCursor());
                if (tree == regionTree || scope) {
                    List<Binding> bindings = scope ?
                            new Scope(getCursor(), getCursor()).getBindings() :
                            bindings(getCursor());
                    for (Binding binding : bindings) {
                        J anchor = binding.getTree();
                        if (anchor instanceof J.Identifier) {
                            // A region that opens no scope declares its names in the scope around it, which binds them
                            // unless the region is an edited copy that scope does not hold.
                            Binding bound = scope ? null : Binding.declaredBy(binding.getCursor());
                            byIdentifier.putIfAbsent(anchor.getId(), bound != null ? bound : binding);
                        } else if (anchor != tree && !(anchor instanceof J.Import)) {
                            // A language may anchor a declared name on its statement. An anchor on the scope node itself marks an inherited or implied name.
                            onStatements.add(binding);
                        }
                    }
                }
                return tree;
            }
        }.visit(regionTree, 0, region.getParentOrThrow());
        List<Binding> ordered = new ArrayList<>();
        // A class or method that is the region declares its own name, which the scope around it binds
        J.Identifier ownName = regionTree instanceof J.ClassDeclaration ? ((J.ClassDeclaration) regionTree).getName() :
                regionTree instanceof J.MethodDeclaration ? ((J.MethodDeclaration) regionTree).getName() : null;
        if (ownName != null) {
            Optional.ofNullable(Binding.declaredBy(new Cursor(region, ownName))).ifPresent(ordered::add);
        }
        new JavaIsoVisitor<List<Binding>>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, List<Binding> found) {
                Binding binding = byIdentifier.remove(identifier.getId());
                if (binding != null) {
                    found.add(binding);
                }
                return identifier;
            }
        }.visit(regionTree, ordered, region.getParentOrThrow());
        ordered.addAll(onStatements);
        return ordered.stream();
    }

    /**
     * The bindings that the region's tree reads or assigns but does not declare, in the order first referenced.
     * These are what code moved elsewhere still needs to reach. A name bound nowhere has no binding to report.
     */
    public static Stream<Binding> referencedWithin(Cursor region) {
        return referenced(region, null);
    }

    /**
     * Those of the bindings {@link #referencedWithin(Cursor)} the region that have one of the names, where names
     * are given, so that no other name is resolved.
     */
    private static Stream<Binding> referenced(Cursor region, @Nullable Set<String> names) {
        J regionTree = region.getValue();
        Set<String> seen = new HashSet<>();
        List<Binding> read = new ArrayList<>();
        new JavaIsoVisitor<List<Binding>>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, List<Binding> found) {
                Namespace namespace = names == null || names.contains(identifier.getSimpleName()) ?
                        VariableAccess.namespaceOf(getCursor()) : null;
                if (namespace != null) {
                    at(getCursor()).lookup(identifier.getSimpleName(), namespace)
                            .filter(binding -> !isUnder(binding.getCursor(), regionTree))
                            .filter(binding -> seen.add(binding.getNamespace() + " " + binding.getName() + " " + binding.getTree().getId()))
                            .ifPresent(found::add);
                }
                return identifier;
            }
        }.visit(regionTree, read, region.getParentOrThrow());
        return read.stream();
    }

    /**
     * Whether the tree at the cursor opens a scope. A class body is not a scope. Its class is, since members are
     * visible throughout the body. A primary constructor held by the class itself is not one either, since its
     * parameters are visible throughout the body too.
     */
    private static boolean isScope(Cursor cursor) {
        Object tree = cursor.getValue();
        if (tree instanceof J.Block) {
            Object parent = parentTree(cursor);
            return !(parent instanceof J.ClassDeclaration || parent instanceof J.NewClass);
        }
        if (tree instanceof J.MethodDeclaration) {
            return !(parentTree(cursor) instanceof J.ClassDeclaration);
        }
        return tree instanceof JavaSourceFile ||
               tree instanceof J.ClassDeclaration ||
               tree instanceof J.NewClass && ((J.NewClass) tree).getBody() != null ||
               tree instanceof J.Lambda ||
               tree instanceof J.ForLoop ||
               tree instanceof J.ForEachLoop ||
               tree instanceof J.Try ||
               tree instanceof J.Try.Catch ||
               tree instanceof J.Case;
    }

    /**
     * The names the scope at the cursor binds, wherever in it they become visible. A local declared in a colon-style
     * case belongs to the whole switch block, so the switch block binds it and the case does not. A class, method or
     * local class binds its name in the scope around it. Attribution does not list a supertype's member types, so
     * the inherited ones bound are those the source file uses or declares.
     */
    private static List<Binding> bindings(Cursor scope) {
        J scopeTree = scope.getValue();
        List<Binding> bindings = new ArrayList<>();
        if (scopeTree instanceof JavaSourceFile) {
            imports(scope, (JavaSourceFile) scopeTree, bindings);
        }
        new JavaIsoVisitor<List<Binding>>() {
            @Override
            public @Nullable J preVisit(J tree, List<Binding> found) {
                if (tree != scopeTree && isScope(getCursor())) {
                    if (tree instanceof J.ClassDeclaration) {
                        found.add(declared(new Cursor(getCursor(), ((J.ClassDeclaration) tree).getName()), scope, Namespace.TYPE));
                    } else if (tree instanceof J.MethodDeclaration && !isConstructor((J.MethodDeclaration) tree)) {
                        found.add(declared(new Cursor(getCursor(), ((J.MethodDeclaration) tree).getName()), scope, Namespace.METHOD));
                    } else if (tree instanceof J.Case && isColonCase(tree)) {
                        for (Statement statement : ((J.Case) tree).getStatements()) {
                            if (statement instanceof J.VariableDeclarations) {
                                Cursor declarations = new Cursor(getCursor(), statement);
                                for (J.VariableDeclarations.NamedVariable variable : ((J.VariableDeclarations) statement).getVariables()) {
                                    found.add(declared(new Cursor(new Cursor(declarations, variable), variable.getName()), scope, Namespace.VARIABLE));
                                }
                            }
                        }
                    }
                    stopAfterPreVisit();
                }
                return tree;
            }

            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, List<Binding> found) {
                Cursor parent = getCursor().getParentTreeCursor();
                Object owner = parent.getValue();
                if (owner instanceof J.VariableDeclarations.NamedVariable && ((J.VariableDeclarations.NamedVariable) owner).getName() == identifier) {
                    Object declarations = parentTree(parent);
                    if (!(scopeTree instanceof J.Case && isColonCase(scopeTree) &&
                          ((J.Case) scopeTree).getStatements().contains(declarations))) {
                        found.add(declared(getCursor(), scope, Namespace.VARIABLE));
                    }
                } else if (owner instanceof J.InstanceOf && ((J.InstanceOf) owner).getPattern() == identifier ||
                           owner instanceof J.EnumValue && ((J.EnumValue) owner).getName() == identifier) {
                    found.add(declared(getCursor(), scope, Namespace.VARIABLE));
                } else if (owner instanceof J.TypeParameter && ((J.TypeParameter) owner).getName() == identifier) {
                    found.add(declared(getCursor(), scope, Namespace.TYPE));
                }
                return identifier;
            }
        }.visit(scopeTree, bindings, scope.getParentOrThrow());
        JavaType.FullyQualified inheriting = null;
        if (scopeTree instanceof J.ClassDeclaration) {
            inheriting = ((J.ClassDeclaration) scopeTree).getType();
        } else if (scopeTree instanceof J.NewClass && ((J.NewClass) scopeTree).getClazz() != null) {
            inheriting = TypeUtils.asFullyQualified(((J.NewClass) scopeTree).getClazz().getType());
        }
        if (inheriting != null) {
            // An anonymous class belongs to the file's package, whichever package its supertype is in
            JavaSourceFile sourceFile = scope.firstEnclosing(JavaSourceFile.class);
            String fromPackage = sourceFile == null ? inheriting.getPackageName() :
                    sourceFile.getPackageDeclaration() == null ? "" : sourceFile.getPackageDeclaration().getPackageName();
            inherited(scope, inheriting, fromPackage, scopeTree instanceof J.NewClass, bindings);
            inheritedMemberTypes(scope, inheriting, fromPackage, scopeTree instanceof J.NewClass, bindings);
        }
        return bindings;
    }

    /**
     * Whether the method is a constructor, which binds no name. Attribution tells where it is present, since a
     * language may leave the return type off a method too.
     */
    private static boolean isConstructor(J.MethodDeclaration method) {
        return method.getMethodType() != null ? method.getMethodType().isConstructor() : method.isConstructor();
    }

    /**
     * Whether a binding is in scope at a position under the tree binding it. A local is visible from its declaration
     * to the end of its block, a member throughout its class body, a type parameter throughout its declaration, and
     * a pattern variable where it is definitely matched (JLS 6.3.1).
     */
    private static boolean isVisibleAt(Binding binding, Cursor position) {
        J scopeTree = binding.getScope().getTree();
        List<J> at = pathBelow(scopeTree, position);
        if (at == null) {
            return false;
        }
        if (scopeTree instanceof JavaSourceFile) {
            return true;
        }
        if (!(binding.getTree() instanceof J.Identifier)) {
            return !at.isEmpty() && isBody(scopeTree, at.get(0));
        }
        List<J> declaration = pathBelow(scopeTree, binding.getCursor());
        if (declaration == null || declaration.isEmpty() || at.isEmpty()) {
            return false;
        }
        if (declaration.size() >= 2 && declaration.get(declaration.size() - 2) instanceof J.TypeParameter) {
            return true;
        }
        for (int i = declaration.size() - 1; i >= 0; i--) {
            if (declaration.get(i) instanceof J.InstanceOf) {
                return matchedAt(declaration, i, scopeTree, at);
            }
        }
        if (scopeTree instanceof J.Block) {
            return precedes(statementsOf((J.Block) scopeTree), declaration, at);
        } else if (scopeTree instanceof J.ForLoop) {
            J.ForLoop.Control control = ((J.ForLoop) scopeTree).getControl();
            if (same(at.get(0), control) && at.size() > 1 && control.getInit().contains(at.get(1))) {
                return precedes(new ArrayList<>(control.getInit()), declaration.subList(1, declaration.size()), at.subList(1, at.size()));
            }
            return true;
        } else if (scopeTree instanceof J.Try) {
            J.Try try_ = (J.Try) scopeTree;
            if (same(at.get(0), try_.getBody())) {
                return true;
            }
            List<J.Try.Resource> resources = try_.getResources() == null ? Collections.emptyList() : try_.getResources();
            int declared = resources.indexOf(declaration.get(0));
            int asked = resources.indexOf(at.get(0));
            return declared >= 0 && asked > declared;
        } else if (scopeTree instanceof J.Case) {
            return !((J.Case) scopeTree).getCaseLabels().contains(at.get(0));
        } else if (scopeTree instanceof J.MethodDeclaration && !isBody(scopeTree, at.get(0))) {
            return isReadByLaterParameter(binding, ((J.MethodDeclaration) scopeTree).getParameters(), declaration, at);
        } else if (scopeTree instanceof J.ClassDeclaration && !isBody(scopeTree, at.get(0))) {
            J.ClassDeclaration class_ = (J.ClassDeclaration) scopeTree;
            List<Statement> parameters = primaryConstructorParameters(class_);
            // The arguments to a supertype's constructor can read the class's own constructor parameters
            boolean supertype = same(at.get(0), class_.getExtends()) ||
                                class_.getImplements() != null && class_.getImplements().contains(at.get(0));
            return supertype ? indexIn(parameters, declaration) >= 0 && !isNamedArgumentOfOther(binding, at) :
                    isReadByLaterParameter(binding, parameters, declaration, at);
        }
        return isBody(scopeTree, at.get(0));
    }

    /**
     * Whether the position is in a parameter after the one declared. Where a language gives parameters default values,
     * one can read the parameters before it. Attribution tells where it reads a variable of the same name further out,
     * as a Scala default value does when the parameter is in its own clause.
     */
    private static boolean isReadByLaterParameter(Binding parameter, List<Statement> parameters, List<J> declaration, List<J> at) {
        int declared = indexIn(parameters, declaration);
        J read = at.get(at.size() - 1);
        return declared >= 0 && indexIn(parameters, at) > declared && !isNamedArgumentOfOther(parameter, at) &&
               !(read instanceof J.Identifier && ((J.Identifier) read).getSimpleName().equals(parameter.getName()) &&
                 isOwnedFurtherOut(((J.Identifier) read).getFieldType(), parameter));
    }

    /**
     * Whether the variable read belongs to a class, or to a method around the one the parameter is declared in. Kotlin
     * attributes a primary constructor's parameters to the class, so the parameter's own owner never counts.
     */
    private static boolean isOwnedFurtherOut(JavaType.@Nullable Variable read, Binding parameter) {
        JavaType owner = read == null ? null : read.getOwner();
        JavaType.Variable declared = ((J.Identifier) parameter.getTree()).getFieldType();
        if (owner == null || declared != null && TypeUtils.isOfType(owner, declared.getOwner())) {
            return false;
        }
        for (Cursor c = parameter.scope.getParent(); c != null && owner instanceof JavaType.Method; c = c.getParent()) {
            if (c.getValue() instanceof J.MethodDeclaration &&
                TypeUtils.isOfType(owner, ((J.MethodDeclaration) c.getValue()).getMethodType())) {
                return true;
            }
        }
        return owner instanceof JavaType.FullyQualified;
    }

    /**
     * Whether the position is the name in a named argument, as the first {@code x} in Scala's {@code new B(x = x)},
     * which attribution says is a parameter of some other method or constructor than the one declaring the parameter.
     */
    private static boolean isNamedArgumentOfOther(Binding parameter, List<J> at) {
        J name = at.get(at.size() - 1);
        J parent = at.size() > 1 ? at.get(at.size() - 2) : null;
        if (!(parent instanceof J.Assignment && same(name, ((J.Assignment) parent).getVariable()) && name instanceof J.Identifier)) {
            return false;
        }
        JavaType.Variable named = ((J.Identifier) name).getFieldType();
        JavaType.Variable declared = ((J.Identifier) parameter.getTree()).getFieldType();
        return named != null && named.getOwner() instanceof JavaType.Method && declared != null &&
               !TypeUtils.isOfType(named.getOwner(), declared.getOwner());
    }

    /**
     * The parameters of the constructor the class holds itself, either directly or in a single method declaration.
     */
    private static List<Statement> primaryConstructorParameters(J.ClassDeclaration class_) {
        List<Statement> constructor = class_.getPrimaryConstructor();
        if (constructor == null) {
            return Collections.emptyList();
        }
        return constructor.size() == 1 && constructor.get(0) instanceof J.MethodDeclaration ?
                ((J.MethodDeclaration) constructor.get(0)).getParameters() : constructor;
    }

    /**
     * Whether the tree at the cursor is a static context (JLS 8.1.3), so that code under it runs with no instance
     * of the class around it. An enum constant is one for its arguments and its body. A class or field an
     * interface declares is one without the modifier (JLS 9.3 and 9.5), which its attribution tells.
     */
    private static boolean isStaticContext(Cursor cursor) {
        Object tree = cursor.getValue();
        if (tree instanceof J.ClassDeclaration) {
            J.ClassDeclaration classDeclaration = (J.ClassDeclaration) tree;
            return classDeclaration.hasModifier(J.Modifier.Type.Static) ||
                   classDeclaration.getKind() != J.ClassDeclaration.Kind.Type.Class ||
                   classDeclaration.getType() != null && classDeclaration.getType().hasFlags(Flag.Static);
        }
        return tree instanceof J.MethodDeclaration
                && ((J.MethodDeclaration) tree).hasModifier(J.Modifier.Type.Static) ||
               tree instanceof J.VariableDeclarations && isStaticField((J.VariableDeclarations) tree) ||
               tree instanceof J.Block && ((J.Block) tree).isStatic() ||
               tree instanceof J.EnumValue;
    }

    private static boolean isStaticField(J.VariableDeclarations declarations) {
        if (declarations.hasModifier(J.Modifier.Type.Static)) {
            return true;
        }
        for (J.VariableDeclarations.NamedVariable variable : declarations.getVariables()) {
            if (variable.getVariableType() != null && variable.getVariableType().hasFlags(Flag.Static)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether code at the position uses the member of a class before the language has initialized it. Java's rules
     * are those for a forward reference to a field (JLS 8.3.3) and for an enum's static field read while a constant
     * is constructed (JLS 8.9.2).
     */
    private static boolean isUsedBeforeInitialized(Binding member, Cursor position) {
        return isForwardReference(member, position) || isEnumFieldReadDuringConstruction(member, position);
    }

    /**
     * Whether the use of the field at the position is a forward reference (JLS 8.3.3). It is one in an initializer
     * of the field's own class that stands before the field's declaration or is the field's own, where both are
     * static or neither is, unless the use is the target of an assignment. A class body between the two lifts the
     * restriction.
     */
    private static boolean isForwardReference(Binding field, Cursor position) {
        Cursor variable = field.getTree() instanceof J.Identifier ?
                field.getCursor().getParentTreeCursor() : field.getCursor();
        if (!(variable.getValue() instanceof J.VariableDeclarations.NamedVariable) || isAssignedAt(position)) {
            return false;
        }
        Cursor declaration = variable.getParentTreeCursor();
        Cursor body = declaration.getParentTreeCursor();
        if (!(declaration.getValue() instanceof J.VariableDeclarations && body.getValue() instanceof J.Block)) {
            return false;
        }
        J declarator = null;
        J member = null;
        Cursor memberAt = position;
        for (Cursor c = position; c != null && !isTree(c, body); c = c.getParent()) {
            if (c.getValue() instanceof J) {
                if (c.getValue() instanceof J.ClassDeclaration ||
                    c.getValue() instanceof J.NewClass && member == ((J.NewClass) c.getValue()).getBody()) {
                    return false;
                }
                declarator = member;
                member = c.getValue();
                memberAt = c;
            }
        }
        boolean initializesStatic;
        if (member instanceof J.Block) {
            initializesStatic = isStaticContext(memberAt);
        } else if (member instanceof J.VariableDeclarations) {
            initializesStatic = ((J.VariableDeclarations) member).hasModifier(J.Modifier.Type.Static);
        } else if (member instanceof J.EnumValueSet) {
            initializesStatic = true;
        } else {
            return false;
        }
        J.VariableDeclarations declared = declaration.getValue();
        if (initializesStatic != declared.hasModifier(J.Modifier.Type.Static)) {
            return false;
        }
        if (member.getId().equals(declared.getId())) {
            return declarator instanceof J.VariableDeclarations.NamedVariable &&
                   indexOf(declared.getVariables(), declarator) <=
                   indexOf(declared.getVariables(), variable.getValue());
        }
        List<Statement> members = body.<J.Block>getValue().getStatements();
        int at = indexOf(members, member);
        return at >= 0 && at < indexOf(members, declared);
    }

    private static boolean isAssignedAt(Cursor position) {
        if (!(position.getValue() instanceof J.Identifier)) {
            return false;
        }
        Object parent = position.getParentTreeCursor().getValue();
        return parent instanceof J.Assignment &&
               ((J.Assignment) parent).getVariable().getId().equals(position.<J>getValue().getId());
    }

    /**
     * Whether the position reads an enum's own static field while a constant of the enum is constructed, which is
     * before the field is assigned (JLS 8.9.2). That is in a constructor, an instance initializer or an instance
     * variable initializer of the enum or of the body of one of its constants, unless the field is a constant
     * variable. Any other class body in between lifts the restriction.
     */
    private static boolean isEnumFieldReadDuringConstruction(Binding field, Cursor position) {
        Cursor scope = field.getScope().getCursor();
        if (field.getNamespace() != Namespace.VARIABLE || !(scope.getValue() instanceof J.ClassDeclaration)) {
            return false;
        }
        J.ClassDeclaration enumClass = scope.getValue();
        if (enumClass.getKind() != J.ClassDeclaration.Kind.Type.Enum || !isStatic(field, scope) ||
            isConstantVariable(field)) {
            return false;
        }
        // A field the body does not declare is the enum's own only where attribution says so
        if (!(field.getTree() instanceof J.Identifier) && !(field.getType() instanceof JavaType.Variable &&
              TypeUtils.isOfType(((JavaType.Variable) field.getType()).getOwner(), enumClass.getType()))) {
            return false;
        }
        J member = null;
        Cursor memberAt = position;
        Cursor body = position;
        while (!(body.getValue() instanceof J.Block && isClassBody(body))) {
            if (body.getValue() instanceof J) {
                member = body.getValue();
                memberAt = body;
            }
            body = body.getParent();
            if (body == null) {
                return false;
            }
        }
        Cursor constructed = body.getParentTreeCursor();
        if (constructed.getValue() instanceof J.NewClass &&
            constructed.getParentTreeCursor().getValue() instanceof J.EnumValue) {
            constructed = constructed.dropParentUntil(J.ClassDeclaration.class::isInstance);
        }
        if (!isTree(constructed, scope)) {
            return false;
        }
        return member instanceof J.MethodDeclaration && isConstructor((J.MethodDeclaration) member) ||
               member instanceof J.Block && !isStaticContext(memberAt) ||
               member instanceof J.VariableDeclarations &&
               !((J.VariableDeclarations) member).hasModifier(J.Modifier.Type.Static);
    }

    /**
     * Whether the member needs no instance of the class binding it, going by its attributed flags or by a static
     * context between its declaration and that class.
     */
    private static boolean isStatic(Binding member, Cursor scope) {
        JavaType type = member.getType();
        if (type instanceof JavaType.Variable && ((JavaType.Variable) type).hasFlags(Flag.Static)) {
            return true;
        }
        if (member.getTree() instanceof J.Identifier) {
            for (Cursor c = member.getCursor().getParent(); c != null && !isTree(c, scope); c = c.getParent()) {
                if (isStaticContext(c)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isClassBody(Cursor block) {
        Object owner = block.getParentTreeCursor().getValue();
        return owner instanceof J.ClassDeclaration || owner instanceof J.NewClass;
    }

    /**
     * Whether the field is a constant variable (JLS 4.12.4): final, of a primitive type or {@code String}, and
     * initialized with a constant expression. An initializer that names another constant is not taken for one.
     */
    private static boolean isConstantVariable(Binding field) {
        Cursor variable = field.getDeclaration().orElse(null);
        if (variable == null || !(variable.getValue() instanceof J.VariableDeclarations.NamedVariable)) {
            return false;
        }
        Object declaration = variable.getParentTreeCursor().getValue();
        J.VariableDeclarations.NamedVariable named = variable.getValue();
        return declaration instanceof J.VariableDeclarations &&
               ((J.VariableDeclarations) declaration).hasModifier(J.Modifier.Type.Final) &&
               isConstantType(named.getType()) &&
               named.getInitializer() != null && isConstantExpression(named.getInitializer());
    }

    private static boolean isConstantType(@Nullable JavaType type) {
        return type instanceof JavaType.Primitive || TypeUtils.isString(type);
    }

    /**
     * Whether the expression is a constant expression (JLS 15.29) that names no variable.
     */
    private static boolean isConstantExpression(J expression) {
        if (expression instanceof J.Literal) {
            return ((J.Literal) expression).getValue() != null;
        } else if (expression instanceof J.Parentheses) {
            return isConstantExpression(((J.Parentheses<?>) expression).getTree());
        } else if (expression instanceof J.Unary) {
            return isConstantExpression(((J.Unary) expression).getExpression());
        } else if (expression instanceof J.Binary) {
            J.Binary binary = (J.Binary) expression;
            return isConstantExpression(binary.getLeft()) && isConstantExpression(binary.getRight());
        } else if (expression instanceof J.Ternary) {
            J.Ternary ternary = (J.Ternary) expression;
            return isConstantExpression(ternary.getCondition()) && isConstantExpression(ternary.getTruePart()) &&
                   isConstantExpression(ternary.getFalsePart());
        } else if (expression instanceof J.TypeCast) {
            J.TypeCast cast = (J.TypeCast) expression;
            return isConstantType(cast.getType()) && isConstantExpression(cast.getExpression());
        }
        return false;
    }

    private static Binding declared(Cursor identifier, Cursor scope, Namespace namespace) {
        J.Identifier ident = identifier.getValue();
        return new Binding(identifier, ident.getSimpleName(), namespace, scope,
                namespace == Namespace.VARIABLE ? ident.getFieldType() : ident.getType());
    }

    private static void imports(Cursor scope, JavaSourceFile cu, List<Binding> bindings) {
        List<Binding> onDemand = new ArrayList<>();
        for (J.Import anImport : cu.getImports()) {
            Cursor importCursor = new Cursor(scope, anImport);
            String name = anImport.getQualid().getSimpleName();
            if (!anImport.isStatic()) {
                if (!"*".equals(name)) {
                    J.Identifier alias = anImport.getAlias();
                    bindings.add(new Binding(importCursor, alias != null ? alias.getSimpleName() : name,
                            Namespace.TYPE, scope, anImport.getQualid().getType()));
                }
                continue;
            }
            JavaType.FullyQualified owner = TypeUtils.asFullyQualified(anImport.getQualid().getTarget().getType());
            if (owner == null) {
                if (!"*".equals(name)) {
                    for (Namespace namespace : Namespace.values()) {
                        bindings.add(new Binding(importCursor, name, namespace, scope, null));
                    }
                }
                continue;
            }
            List<Binding> imported = "*".equals(name) ? onDemand : bindings;
            boolean found = false;
            for (JavaType.Variable field : membersOf(owner, true, null, true, JavaType.FullyQualified::getMembers,
                    JavaType.Variable::getFlagsBitMap, JavaType.Variable::getName)) {
                if ("*".equals(name) || field.getName().equals(name)) {
                    imported.add(new Binding(importCursor, field.getName(), Namespace.VARIABLE, scope,
                            field));
                    found = true;
                }
            }
            for (JavaType.Method method : membersOf(owner, true, null, true, JavaType.FullyQualified::getMethods,
                    JavaType.Method::getFlagsBitMap, JavaType.Method::getName)) {
                if (!method.isConstructor() && ("*".equals(name) || method.getName().equals(name))) {
                    imported.add(new Binding(importCursor, method.getName(), Namespace.METHOD, scope,
                            method));
                    found = true;
                }
            }
            if (!found && !"*".equals(name)) {
                // A static import of a name that is neither a field nor a method imports a member type.
                bindings.add(new Binding(importCursor, name, Namespace.TYPE, scope, null));
            }
        }
        // An import of one name shadows an on-demand import of it (JLS 6.4.1), so it is found first
        bindings.addAll(onDemand);
    }

    /**
     * Binds the fields and methods the class has without its body declaring them. Those of its supertypes come
     * after the ones the class declares, so a lookup by name finds the declared one and {@code super} still reaches
     * the inherited one it hides. A named class also has members only its attribution lists, as an enum's
     * {@code values()}. An anonymous class is given by the type it extends, whose members it all inherits.
     */
    private static void inherited(Cursor scope, JavaType.FullyQualified type, String fromPackage, boolean anonymous,
                                  List<Binding> bindings) {
        if (!anonymous) {
            Set<String> fields = new HashSet<>();
            Set<String> methods = new HashSet<>();
            for (Binding binding : bindings) {
                (binding.getNamespace() == Namespace.METHOD ? methods : fields).add(binding.getName());
            }
            // A class reaches its own members whatever their access, as it does a private field an annotation
            // processor generates
            for (JavaType.Variable field : type.getMembers()) {
                if (fields.add(field.getName())) {
                    bindings.add(new Binding(scope, field.getName(), Namespace.VARIABLE, scope, field));
                }
            }
            for (JavaType.Method method : type.getMethods()) {
                if (!method.isConstructor() && methods.add(method.getName())) {
                    bindings.add(new Binding(scope, method.getName(), Namespace.METHOD, scope, method));
                }
            }
        }
        for (JavaType.Variable field : membersOf(type, anonymous, fromPackage, false,
                JavaType.FullyQualified::getMembers, JavaType.Variable::getFlagsBitMap, JavaType.Variable::getName)) {
            bindings.add(new Binding(scope, field.getName(), Namespace.VARIABLE, scope, field));
        }
        for (JavaType.Method method : membersOf(type, anonymous, fromPackage, false,
                JavaType.FullyQualified::getMethods, JavaType.Method::getFlagsBitMap, JavaType.Method::getName)) {
            if (!method.isConstructor()) {
                bindings.add(new Binding(scope, method.getName(), Namespace.METHOD, scope, method));
            }
        }
    }

    private static boolean isVisibleFrom(long flags, JavaType.FullyQualified owner, @Nullable String fromPackage) {
        return Flag.hasFlags(flags, Flag.Public) || Flag.hasFlags(flags, Flag.Protected) ||
               !Flag.hasFlags(flags, Flag.Private) && (fromPackage == null || fromPackage.equals(owner.getPackageName()));
    }

    private static void inheritedMemberTypes(Cursor scope, JavaType.FullyQualified type, String fromPackage,
            boolean includeSelf,
                                             List<Binding> bindings) {
        JavaSourceFile sourceFile = scope.firstEnclosing(JavaSourceFile.class);
        if (sourceFile == null) {
            return;
        }
        Set<String> supertypes = new HashSet<>();
        Deque<JavaType.FullyQualified> pending = new ArrayDeque<>();
        if (includeSelf) {
            pending.add(type);
        } else {
            if (type.getSupertype() != null) {
                pending.add(type.getSupertype());
            }
            pending.addAll(type.getInterfaces());
        }
        while (!pending.isEmpty()) {
            JavaType.FullyQualified next = pending.poll();
            if (!(next instanceof JavaType.Unknown) && supertypes.add(next.getFullyQualifiedName())) {
                if (next.getSupertype() != null) {
                    pending.add(next.getSupertype());
                }
                pending.addAll(next.getInterfaces());
            }
        }
        Set<String> declared = new HashSet<>();
        for (Binding binding : bindings) {
            if (binding.getNamespace() == Namespace.TYPE) {
                declared.add(binding.getName());
            }
        }
        for (JavaType used : sourceFile.getTypesInUse().getTypesInUse()) {
            JavaType.FullyQualified member = TypeUtils.asFullyQualified(used);
            JavaType.FullyQualified owner = member == null ? null : member.getOwningClass();
            if (owner != null && supertypes.contains(owner.getFullyQualifiedName()) && !member.hasFlags(Flag.Private) &&
                (member.hasFlags(Flag.Public) || member.hasFlags(Flag.Protected) || owner.getPackageName().equals(fromPackage))) {
                String raw = member.getRawClassName();
                String name = raw.substring(raw.lastIndexOf('$') + 1);
                if (declared.add(name)) {
                    bindings.add(new Binding(scope, name, Namespace.TYPE, scope, member));
                }
            }
        }
        if (supertypes.size() == 1 && supertypes.contains("java.lang.Object")) {
            return;
        }
        for (JavaType.FullyQualified member : declaredMemberTypes(scope, sourceFile)) {
            //noinspection DataFlowIssue
            if (supertypes.contains(member.getOwningClass().getFullyQualifiedName())) {
                String raw = member.getRawClassName();
                String name = raw.substring(raw.lastIndexOf('$') + 1);
                if (declared.add(name)) {
                    bindings.add(new Binding(scope, name, Namespace.TYPE, scope, member));
                }
            }
        }
    }

    /**
     * The member types that the source file declares and that a subclass in it inherits.
     */
    private static List<JavaType.FullyQualified> declaredMemberTypes(Cursor scope, JavaSourceFile sourceFile) {
        return perSourceFile(scope).computeMessageIfAbsent(MEMBER_TYPES, k -> {
            List<JavaType.FullyQualified> members = new ArrayList<>();
            new JavaIsoVisitor<List<JavaType.FullyQualified>>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, List<JavaType.FullyQualified> found) {
                    JavaType.FullyQualified type = classDecl.getType();
                    if (type != null && type.getOwningClass() != null && !type.hasFlags(Flag.Private)) {
                        found.add(type);
                    }
                    return super.visitClassDeclaration(classDecl, found);
                }
            }.visit(sourceFile, members);
            return members;
        });
    }

    /**
     * The fields or methods of a type's supertypes, and of the type itself where {@code includeSelf} asks, that are
     * visible from a package, or only the static ones where {@code onlyStatic} asks for those, one per name and
     * nearest declaration first.
     */
    private static <M> List<M> membersOf(JavaType.FullyQualified type, boolean includeSelf, @Nullable String fromPackage,
                                         boolean onlyStatic,
                                         Function<JavaType.FullyQualified, List<M>> members,
                                         ToLongFunction<M> flags, Function<M, String> name) {
        List<M> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Deque<JavaType.FullyQualified> pending = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        pending.add(type);
        while (!pending.isEmpty()) {
            JavaType.FullyQualified next = pending.poll();
            if (next instanceof JavaType.Unknown || !visited.add(next.getFullyQualifiedName())) {
                continue;
            }
            for (M member : includeSelf || next != type ? members.apply(next) : Collections.<M>emptyList()) {
                long bits = flags.applyAsLong(member);
                if (isVisibleFrom(bits, next, fromPackage) && (!onlyStatic || Flag.hasFlags(bits, Flag.Static)) &&
                    seen.add(name.apply(member))) {
                    found.add(member);
                }
            }
            if (next.getSupertype() != null) {
                pending.add(next.getSupertype());
            }
            pending.addAll(next.getInterfaces());
        }
        return found;
    }

    /**
     * Whether the {@code instanceof} at the cursor is known to have been true wherever the position is reached,
     * which is where a pattern variable it declared would be in scope (JLS 6.3.1 and 6.3.2). The value tested may
     * have been assigned since.
     */
    static boolean isMatchedAt(Cursor instanceOf, Cursor position) {
        for (Cursor c = instanceOf.getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof J && isScope(c)) {
                J scopeTree = c.getValue();
                List<J> tested = pathBelow(scopeTree, instanceOf);
                List<J> at = pathBelow(scopeTree, position);
                return tested != null && at != null && !tested.isEmpty() &&
                       matchedAt(tested, tested.size() - 1, scopeTree, at);
            }
        }
        return false;
    }

    /**
     * Whether a pattern variable declared by the {@code instanceof} at {@code declaration.get(instanceOf)} is
     * definitely matched at the position {@code at}, following JLS 6.3.1 and 6.3.2.
     */
    private static boolean matchedAt(List<J> declaration, int instanceOf, J scopeTree, List<J> at) {
        boolean whenTrue = true;
        J child = declaration.get(instanceOf);
        for (int i = instanceOf - 1; i >= -1; i--) {
            J parent = i >= 0 ? declaration.get(i) : scopeTree;
            if (parent instanceof J.Parentheses || parent instanceof J.ControlParentheses) {
                child = parent;
                continue;
            }
            if (parent instanceof J.Unary && ((J.Unary) parent).getOperator() == J.Unary.Type.Not) {
                whenTrue = !whenTrue;
            } else if (parent instanceof J.Binary && ((J.Binary) parent).getOperator() == J.Binary.Type.And) {
                J.Binary and = (J.Binary) parent;
                if (whenTrue && and.getLeft() == child && contains(at, and.getRight())) {
                    return true;
                }
                if (!whenTrue) {
                    return false;
                }
            } else if (parent instanceof J.Binary && ((J.Binary) parent).getOperator() == J.Binary.Type.Or) {
                J.Binary or = (J.Binary) parent;
                if (!whenTrue && or.getLeft() == child && contains(at, or.getRight())) {
                    return true;
                }
                if (whenTrue) {
                    return false;
                }
            } else if (parent instanceof J.Ternary) {
                J.Ternary ternary = (J.Ternary) parent;
                return ternary.getCondition() == child &&
                       contains(at, whenTrue ? ternary.getTruePart() : ternary.getFalsePart());
            } else if (parent instanceof J.If) {
                J.If if_ = (J.If) parent;
                if (if_.getIfCondition() != child) {
                    return false;
                }
                if (contains(at, whenTrue ? if_.getThenPart() : if_.getElsePart() == null ? null : if_.getElsePart().getBody())) {
                    return true;
                }
                boolean introduced;
                if (if_.getElsePart() == null) {
                    introduced = !whenTrue && !completesNormally(if_.getThenPart());
                } else {
                    boolean thenCompletes = completesNormally(if_.getThenPart());
                    boolean elseCompletes = completesNormally(if_.getElsePart().getBody());
                    introduced = whenTrue ? thenCompletes && !elseCompletes : !thenCompletes && elseCompletes;
                }
                return introduced && followedBy(declaration, i, scopeTree, at);
            } else if (parent instanceof J.WhileLoop) {
                J.WhileLoop loop = (J.WhileLoop) parent;
                if (loop.getCondition() != child) {
                    return false;
                }
                if (whenTrue) {
                    return contains(at, loop.getBody());
                }
                return !breaksTo(declaration, i, loop.getBody()) && followedBy(declaration, i, scopeTree, at);
            } else if (parent instanceof J.DoWhileLoop) {
                J.DoWhileLoop loop = (J.DoWhileLoop) parent;
                return loop.getWhileCondition() == child && !whenTrue && !breaksTo(declaration, i, loop.getBody()) &&
                       followedBy(declaration, i, scopeTree, at);
            } else if (parent instanceof J.ForLoop.Control) {
                // The loop is its own scope, so a binding of it is never visible after the loop.
                J.ForLoop.Control control = (J.ForLoop.Control) parent;
                J.ForLoop loop = i - 1 >= 0 ? (J.ForLoop) declaration.get(i - 1) : (J.ForLoop) scopeTree;
                return control.getCondition() == child && whenTrue &&
                       (contains(at, loop.getBody()) || control.getUpdate().stream().anyMatch(u -> contains(at, u)));
            } else if (parent instanceof J.Case) {
                J.Case case_ = (J.Case) parent;
                return case_.getGuard() == child && whenTrue &&
                       (contains(at, case_.getBody()) || case_.getStatements().stream().anyMatch(s -> contains(at, s)));
            } else {
                return false;
            }
            child = parent;
        }
        return false;
    }

    /**
     * Whether a {@code break} in the body of the loop at {@code declaration.get(loop)} targets that loop, unlabeled or
     * by a label on it. JLS 6.3.2 counts one that a {@code finally} discards.
     */
    private static boolean breaksTo(List<J> declaration, int loop, Statement body) {
        if (jumpsTo(body, null, J.Break.class, true)) {
            return true;
        }
        for (int i = loop - 1; i >= 0 && declaration.get(i) instanceof J.Label; i--) {
            if (jumpsTo(body, ((J.Label) declaration.get(i)).getLabel().getSimpleName(), J.Break.class, true)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the position is in a statement after the one at {@code declaration.get(statement)}, in the block or
     * case holding it.
     */
    private static boolean followedBy(List<J> declaration, int statement, J scopeTree, List<J> at) {
        J stated = declaration.get(statement);
        int i = statement - 1;
        while (i >= 0 && declaration.get(i) instanceof J.Label) {
            stated = declaration.get(i--);
        }
        J holder = i >= 0 ? declaration.get(i) : scopeTree;
        List<Statement> statements = holder instanceof J.Block ? ((J.Block) holder).getStatements() :
                holder instanceof J.Case ? ((J.Case) holder).getStatements() : null;
        if (statements == null) {
            return false;
        }
        int index = statements.indexOf(stated);
        for (int later = index + 1; later < statements.size() && index >= 0; later++) {
            if (contains(at, statements.get(later))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a statement can complete normally (JLS 14.22), read from its shape alone. Only the literal
     * {@code true}, parenthesized or not, counts as a constant loop condition, so a loop on {@code 1 == 1} is taken
     * to complete.
     */
    static boolean completesNormally(@Nullable Statement statement) {
        if (statement == null) {
            return true;
        } else if (statement instanceof J.Return || statement instanceof J.Throw || statement instanceof J.Break ||
                   statement instanceof J.Continue || statement instanceof J.Yield) {
            return false;
        } else if (statement instanceof J.Block) {
            for (Statement s : ((J.Block) statement).getStatements()) {
                if (!completesNormally(s)) {
                    return false;
                }
            }
            return true;
        } else if (statement instanceof J.If) {
            J.If if_ = (J.If) statement;
            return if_.getElsePart() == null || completesNormally(if_.getThenPart()) ||
                   completesNormally(if_.getElsePart().getBody());
        } else if (statement instanceof J.WhileLoop) {
            J.WhileLoop loop = (J.WhileLoop) statement;
            return !isTrue(loop.getCondition().getTree()) || jumpsTo(loop.getBody(), null, J.Break.class, false);
        } else if (statement instanceof J.DoWhileLoop) {
            J.DoWhileLoop loop = (J.DoWhileLoop) statement;
            return jumpsTo(loop.getBody(), null, J.Break.class, false) || !isTrue(loop.getWhileCondition().getTree()) &&
                   (completesNormally(loop.getBody()) || jumpsTo(loop.getBody(), null, J.Continue.class, false));
        } else if (statement instanceof J.ForLoop) {
            J.ForLoop loop = (J.ForLoop) statement;
            Expression condition = loop.getControl().getCondition();
            return !(condition instanceof J.Empty || isTrue(condition)) ||
                   jumpsTo(loop.getBody(), null, J.Break.class, false);
        } else if (statement instanceof J.Label) {
            J.Label label = (J.Label) statement;
            Statement labeled = label.getStatement();
            String name = label.getLabel().getSimpleName();
            if (completesNormally(labeled) || jumpsTo(labeled, name, J.Break.class, false)) {
                return true;
            }
            if (labeled instanceof J.DoWhileLoop) {
                J.DoWhileLoop loop = (J.DoWhileLoop) labeled;
                return !isTrue(loop.getWhileCondition().getTree()) &&
                       jumpsTo(loop.getBody(), name, J.Continue.class, false);
            }
            return false;
        } else if (statement instanceof J.Try) {
            J.Try try_ = (J.Try) statement;
            boolean completes = completesNormally(try_.getBody());
            for (J.Try.Catch catch_ : try_.getCatches()) {
                completes |= completesNormally(catch_.getBody());
            }
            return completes && (try_.getFinally() == null || completesNormally(try_.getFinally()));
        } else if (statement instanceof J.Synchronized) {
            return completesNormally(((J.Synchronized) statement).getBody());
        } else if (statement instanceof J.Switch) {
            return switchCompletesNormally((J.Switch) statement);
        }
        return true;
    }

    private static boolean switchCompletesNormally(J.Switch switch_) {
        List<Statement> cases = switch_.getCases().getStatements();
        boolean hasDefault = false;
        for (Statement statement : cases) {
            if (!(statement instanceof J.Case)) {
                return true;
            }
            J.Case case_ = (J.Case) statement;
            for (J label : case_.getCaseLabels()) {
                hasDefault |= label instanceof J.Identifier && "default".equals(((J.Identifier) label).getSimpleName());
            }
            if (case_.getType() == J.Case.Type.Rule) {
                J body = case_.getBody();
                if (!(body instanceof Statement) || completesNormally((Statement) body) ||
                    jumpsTo((Statement) body, null, J.Break.class, false)) {
                    return true;
                }
            } else {
                for (Statement s : case_.getStatements()) {
                    if (jumpsTo(s, null, J.Break.class, false)) {
                        return true;
                    }
                }
            }
        }
        if (!hasDefault || cases.isEmpty()) {
            return true;
        }
        J.Case last = (J.Case) cases.get(cases.size() - 1);
        if (last.getType() == J.Case.Type.Rule) {
            return false;
        }
        List<Statement> statements = last.getStatements();
        return statements.isEmpty() || completesNormally(statements.get(statements.size() - 1));
    }

    /**
     * Whether a {@code break} or {@code continue}, as {@code jump} says, in the body of a statement targets that
     * statement (JLS 14.15 and 14.16). With no label given, that is an unlabeled one that targets no loop nested in
     * the body, nor any switch when it is a {@code break}. With the statement's label, it is one naming that label.
     * A {@code finally} that cannot complete normally discards a jump from its {@code try} block or catches, and such
     * a jump counts only with {@code countDiscarded}.
     */
    private static boolean jumpsTo(Statement body, @Nullable String label, Class<? extends Statement> jump,
                            boolean countDiscarded) {
        boolean[] found = {false};
        new JavaIsoVisitor<Integer>() {
            @Override
            public @Nullable J preVisit(J tree, Integer p) {
                boolean takesUnlabeled = tree instanceof Loop || jump == J.Break.class &&
                                         (tree instanceof J.Switch || tree instanceof J.SwitchExpression);
                if (label == null && takesUnlabeled ||
                    tree instanceof J.Lambda || tree instanceof J.ClassDeclaration ||
                    tree instanceof J.NewClass && ((J.NewClass) tree).getBody() != null) {
                    stopAfterPreVisit();
                }
                return tree;
            }

            @Override
            public J.Try visitTry(J.Try try_, Integer p) {
                if (!countDiscarded && try_.getFinally() != null && !completesNormally(try_.getFinally())) {
                    visit(try_.getFinally(), p);
                    return try_;
                }
                return super.visitTry(try_, p);
            }

            @Override
            public J.Break visitBreak(J.Break breakStatement, Integer p) {
                found[0] |= jump == J.Break.class && targets(breakStatement.getLabel());
                return breakStatement;
            }

            @Override
            public J.Continue visitContinue(J.Continue continueStatement, Integer p) {
                found[0] |= jump == J.Continue.class && targets(continueStatement.getLabel());
                return continueStatement;
            }

            private boolean targets(J.@Nullable Identifier target) {
                return target == null ? label == null : target.getSimpleName().equals(label);
            }
        }.visit(body, 0);
        return found[0];
    }

    private static boolean isTrue(@Nullable Expression condition) {
        Expression unwrapped = Expression.unwrap(condition);
        return unwrapped instanceof J.Literal && Boolean.TRUE.equals(((J.Literal) unwrapped).getValue());
    }

    private static boolean isColonCase(J tree) {
        return tree instanceof J.Case && ((J.Case) tree).getType() == J.Case.Type.Statement;
    }

    private static boolean isBody(J scopeTree, J child) {
        if (scopeTree instanceof J.ClassDeclaration) {
            return same(((J.ClassDeclaration) scopeTree).getBody(), child);
        } else if (scopeTree instanceof J.NewClass) {
            return same(((J.NewClass) scopeTree).getBody(), child);
        } else if (scopeTree instanceof J.MethodDeclaration) {
            return same(((J.MethodDeclaration) scopeTree).getBody(), child);
        } else if (scopeTree instanceof J.Lambda) {
            return same(((J.Lambda) scopeTree).getBody(), child);
        } else if (scopeTree instanceof J.ForEachLoop) {
            return same(((J.ForEachLoop) scopeTree).getBody(), child);
        } else if (scopeTree instanceof J.Try.Catch) {
            return same(((J.Try.Catch) scopeTree).getBody(), child);
        }
        return false;
    }

    /**
     * The statements of a block in source order, a switch block's cases each followed by its own statements.
     */
    private static List<J> statementsOf(J.Block block) {
        List<J> statements = new ArrayList<>();
        for (Statement statement : block.getStatements()) {
            statements.add(statement);
            if (isColonCase(statement)) {
                statements.addAll(((J.Case) statement).getStatements());
            }
        }
        return statements;
    }

    /**
     * Whether the declaration comes before the position in a statement list, or is the declarator the position sits
     * in or one to its left, since a local is in scope in its own initializer and those after it.
     */
    private static boolean precedes(List<J> statements, List<J> declaration, List<J> at) {
        int declared = indexIn(statements, declaration);
        int asked = indexIn(statements, at);
        if (declared < 0 || asked < 0) {
            return false;
        }
        if (asked != declared) {
            return asked > declared;
        }
        J statement = statements.get(declared);
        if (statement instanceof J.ClassDeclaration || statement instanceof J.MethodDeclaration) {
            return true;
        }
        if (!(statement instanceof J.VariableDeclarations)) {
            return false;
        }
        List<J.VariableDeclarations.NamedVariable> variables = ((J.VariableDeclarations) statement).getVariables();
        int variable = -1;
        int position = -1;
        for (J j : declaration) {
            variable = Math.max(variable, variables.indexOf(j));
        }
        for (J j : at) {
            position = Math.max(position, variables.indexOf(j));
        }
        return variable >= 0 && position >= variable;
    }

    private static int indexIn(List<? extends J> statements, List<J> path) {
        int index = -1;
        for (J j : path) {
            int i = statements.indexOf(j);
            if (i >= 0) {
                index = i;
            }
        }
        return index;
    }

    /**
     * The trees on the path from just below {@code scopeTree} down to the cursor's own tree, or null where the cursor
     * is not under it. Trees are matched by id, so a cursor holding an edited copy of a tree still finds it.
     */
    private static @Nullable List<J> pathBelow(J scopeTree, Cursor cursor) {
        List<J> path = new ArrayList<>();
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            Object value = c.getValue();
            if (value instanceof J) {
                if (((J) value).getId().equals(scopeTree.getId())) {
                    Collections.reverse(path);
                    return path;
                }
                path.add((J) value);
            }
        }
        return null;
    }

    /**
     * Whether the two are one tree, by id, since a cursor may hold an edited copy of a tree its scope has.
     */
    private static boolean same(@Nullable J a, @Nullable J b) {
        return a != null && b != null && a.getId().equals(b.getId());
    }

    private static boolean contains(List<J> path, @Nullable J tree) {
        if (tree == null) {
            return false;
        }
        for (J j : path) {
            if (j.getId().equals(tree.getId())) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable Object parentTree(Cursor cursor) {
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof Tree) {
                return c.getValue();
            }
        }
        return null;
    }

    /**
     * Every identifier under the region's tree, except the names of members selected with a dot or {@code ::}.
     */
    private static Set<String> namesSpelledWithin(Cursor region) {
        Set<String> names = new HashSet<>();
        new JavaIsoVisitor<Set<String>>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Set<String> found) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                if (!(parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getName() == identifier ||
                      parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier ||
                      parent instanceof J.MemberReference && ((J.MemberReference) parent).getReference() == identifier)) {
                    found.add(identifier.getSimpleName());
                }
                return identifier;
            }
        }.visit(region.getValue(), names, region.getParentOrThrow());
        return names;
    }

    /**
     * Where facts about the trees of one source file are kept for a traversal: its cursor, or the given one where
     * no source file is above it.
     */
    private static Cursor perSourceFile(Cursor cursor) {
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            if (c.getValue() instanceof JavaSourceFile) {
                return c;
            }
        }
        return cursor;
    }

    private static @Nullable Cursor enclosingScope(Cursor from) {
        for (Cursor c = from; c != null; c = c.getParent()) {
            if (c.getValue() instanceof J && isScope(c)) {
                return c;
            }
        }
        return null;
    }

    private static boolean crossesClassBody(Cursor inner, Cursor outer) {
        for (Cursor c = inner; c != null && c.getValue() != outer.getValue(); c = c.getParent()) {
            if (c.getValue() instanceof J.ClassDeclaration ||
                c.getValue() instanceof J.Block && c.getParentTreeCursor().getValue() instanceof J.NewClass) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the region's code names {@code this} or {@code super} of the class around it, which a class body
     * inside the region does not.
     */
    private static boolean namesThisOrSuper(Cursor region) {
        boolean[] named = {false};
        new JavaIsoVisitor<Integer>() {
            @Override
            public @Nullable J preVisit(J tree, Integer p) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                if (tree instanceof J.Block && tree != region.getValue() &&
                    (parent instanceof J.ClassDeclaration || parent instanceof J.NewClass)) {
                    stopAfterPreVisit();
                }
                return tree;
            }

            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                if (("this".equals(identifier.getSimpleName()) || "super".equals(identifier.getSimpleName())) &&
                    !(parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == identifier)) {
                    named[0] = true;
                }
                return identifier;
            }
        }.visit(region.getValue(), 0, region.getParentOrThrow());
        return named[0];
    }

    private static boolean isUnder(Cursor cursor, J tree) {
        for (Cursor c = cursor; c != null; c = c.getParent()) {
            if (c.getValue() instanceof J && ((J) c.getValue()).getId().equals(tree.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every identifier under the region's tree, grouped by name in one walk.
     */
    private static References referencesWithin(Cursor region) {
        Map<String, List<Cursor>> byName = new HashMap<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                byName.computeIfAbsent(identifier.getSimpleName(), n -> new ArrayList<>()).add(getCursor());
                return identifier;
            }
        }.visit(region.getValue(), 0, region.getParentOrThrow());
        return new References(byName);
    }

    /**
     * The identifiers under one region, grouped by name. A name's identifiers are resolved the first time a binding
     * of that name asks, since a caller usually asks about few of the names a region spells.
     */
    @Value
    private static class References {
        @Getter(AccessLevel.NONE)
        Map<String, List<Cursor>> identifiers;

        @Getter(AccessLevel.NONE)
        Map<String, List<Reference>> resolved = new HashMap<>();

        /**
         * The identifiers in the region that refer to the binding, in source order.
         */
        Stream<Cursor> of(Binding binding) {
            List<Reference> named = resolved.get(binding.getName());
            if (named == null) {
                named = resolve(binding.getName());
                resolved.put(binding.getName(), named);
            }
            return named.stream().filter(reference -> refersTo(reference, binding)).map(reference -> reference.cursor);
        }

        /**
         * The identifiers in the region that assign the binding, in source order. An identifier's parent tells
         * whether it is assigned, so of a name not resolved yet only the assigned identifiers are resolved.
         */
        Stream<Cursor> writesOf(Binding binding) {
            String name = binding.getName();
            List<Reference> named = resolved.get(name);
            Stream<Reference> assigned = named != null ?
                    named.stream().filter(reference -> Binding.isAssigned(reference.cursor)) :
                    identifiers.getOrDefault(name, Collections.emptyList()).stream()
                            .filter(Binding::isAssigned)
                            .map(identifier -> resolve(name, identifier))
                            .filter(Objects::nonNull);
            return assigned.filter(reference -> refersTo(reference, binding)).map(reference -> reference.cursor);
        }

        private static boolean refersTo(Reference reference, Binding binding) {
            return reference.binding != null ? reference.binding.equals(binding) : binding.selects(reference.cursor);
        }

        private List<Reference> resolve(String name) {
            List<Reference> references = new ArrayList<>();
            List<Cursor> named = identifiers.remove(name);
            for (Cursor identifier : named == null ? Collections.<Cursor>emptyList() : named) {
                Reference reference = resolve(name, identifier);
                if (reference != null) {
                    references.add(reference);
                }
            }
            return references;
        }

        private @Nullable Reference resolve(String name, Cursor identifier) {
            Namespace namespace = VariableAccess.namespaceOf(identifier);
            Binding binding = null;
            if (namespace != null) {
                binding = at(identifier).lookup(name, namespace).orElse(null);
                if (binding == null) {
                    return null;
                }
            } else {
                Object parent = identifier.getParentTreeCursor().getValue();
                J.Identifier ident = identifier.getValue();
                if (!(parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == ident ||
                      parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getName() == ident ||
                      parent instanceof J.Case && ((J.Case) parent).getCaseLabels().contains(ident))) {
                    return null;
                }
            }
            return new Reference(identifier, binding);
        }

        /**
         * One identifier, with the binding its name resolves to, or none where it names a member after a dot or
         * an enum constant in a case label.
         */
        @Value
        private static class Reference {
            Cursor cursor;

            @Nullable
            Binding binding;
        }
    }

    /**
     * What a name denotes. Java looks variables, methods and types up separately, so one name can be bound in each.
     */
    @Incubating(since = "8.113.0")
    public enum Namespace {
        VARIABLE,
        METHOD,
        TYPE
    }

    /**
     * Where a bound name comes from.
     */
    @Incubating(since = "8.113.0")
    public enum Kind {
        /**
         * Declared in code: a local variable, a catch or loop variable, a pattern variable, a local class.
         */
        LOCAL,
        /**
         * A parameter of a method, constructor or lambda.
         */
        PARAMETER,
        /**
         * Declared in the body of the class that binds it, or at the top of the source file.
         */
        MEMBER,
        /**
         * A member the class that binds it has without declaring it in its body. It is taken from a supertype, or
         * only attribution lists it, as an enum's {@code values()}.
         */
        INHERITED,
        /**
         * Brought in by an import.
         */
        IMPORTED
    }

    /**
     * One name a scope binds. It is anchored on its declaring identifier, or on the static import or inheriting
     * class when the field is declared elsewhere.
     */
    @Incubating(since = "8.113.0")
    @Value
    @AllArgsConstructor(access = AccessLevel.PACKAGE)
    public static class Binding implements Trait<J> {
        Cursor cursor;
        String name;
        Namespace namespace;

        /**
         * The cursor of the tree whose scope binds the name.
         */
        Cursor scope;

        /**
         * The attributed variable, method or type, where attribution knows it.
         */
        @Nullable
        JavaType type;

        public Scope getScope() {
            return new Scope(scope, scope);
        }

        /**
         * The tree that declares the name: the named variable of a local, parameter or field, a method or class
         * declaration, a type parameter, an enum constant, or the {@code instanceof} of a pattern variable. Empty
         * for a name the scope's tree does not declare, which is inherited, imported or implied.
         */
        public Optional<Cursor> getDeclaration() {
            return getTree() instanceof J.Identifier ? Optional.of(cursor.getParentTreeCursor()) : Optional.empty();
        }

        public Kind getKind() {
            J tree = getTree();
            Object scopeTree = scope.getValue();
            if (tree instanceof J.Import) {
                return Kind.IMPORTED;
            }
            if (scopeTree instanceof JavaSourceFile) {
                return Kind.MEMBER;
            }
            if (scopeTree instanceof J.ClassDeclaration || scopeTree instanceof J.NewClass) {
                if (tree == scopeTree) {
                    return Kind.INHERITED;
                }
                // A pattern variable in a field initializer is bound by the class but local to that initializer.
                if (!(tree instanceof J.Identifier) || cursor.firstEnclosing(J.InstanceOf.class) == null) {
                    return Kind.MEMBER;
                }
            }
            if (tree == scopeTree && tree instanceof J.Lambda) {
                // A parameter the lambda takes without naming it, such as Kotlin's or Groovy's `it`
                return Kind.PARAMETER;
            }
            if (tree instanceof J.Identifier) {
                Cursor declarations = cursor.getParentTreeCursor().getParentTreeCursor();
                Object declaredIn = declarations.getParentTreeCursor().getValue();
                if (declarations.getValue() instanceof J.VariableDeclarations &&
                    (declaredIn instanceof J.MethodDeclaration || declaredIn instanceof J.Lambda.Parameters ||
                     declaredIn instanceof J.Lambda)) {
                    return Kind.PARAMETER;
                }
            }
            return Kind.LOCAL;
        }

        /**
         * Whether the name is local to code, as a local or a parameter is, rather than belonging to a class or
         * coming in through an import.
         */
        public boolean isLocal() {
            Kind kind = getKind();
            return kind == Kind.LOCAL || kind == Kind.PARAMETER;
        }

        /**
         * The identifiers in the binding's scope that refer to it, by its simple name, as {@code this.name} or
         * {@code super.name} in its own class, or for a field as {@code other.name} where attribution says so.
         * Where a class redeclares a member of its superclass, {@code super.name} refers to the inherited one, which
         * the class binds too. They are read from the scope's tree as it was when the binding was found, so a binding
         * found before an edit does not see it. Finding the binding again from a cursor on the edited tree does.
         * <p>
         * A field is read from outside its class too, and a subclass binds the field it inherits anew, so these are
         * not every use of a field. The declaring identifier is not among them.
         */
        public Stream<Cursor> references() {
            return referencesInScope().of(this);
        }

        /**
         * The identifiers under the region's tree that refer to the binding, as {@link #references()} tells them.
         * They are read from the region's own tree, which may be an edited copy the binding's scope does not hold.
         */
        public Stream<Cursor> references(Cursor region) {
            return referencesWithin(region).of(this);
        }

        /**
         * The identifiers of the binding's scope, which one walk gathers for every binding in it.
         */
        private References referencesInScope() {
            Map<Object, References> references = perSourceFile(scope).computeMessageIfAbsent(REFERENCES, k -> new IdentityHashMap<>());
            References inScope = references.get(scope.getValue());
            if (inScope == null) {
                inScope = referencesWithin(scope);
                references.put(scope.getValue(), inScope);
            }
            return inScope;
        }

        /**
         * Whether renaming this binding to {@code newName} keeps every name in the file reading what it reads now.
         * It does not where its own scope already binds the name, where a nearer binding of the name would take one
         * of its references, where it would take a reference that now reads a binding further out or none, or where
         * a local would come to share its name with another local in reach, with no class body between them, and the
         * language forbids that.
         * The answer is for the tree the cursor holds, so a visitor renaming several bindings keeps track of the
         * names it has handed out.
         */
        public boolean canRenameTo(String newName) {
            Scope declaring = getScope();
            for (Binding sibling : declaring.getBindings()) {
                if (sibling.namespace == namespace && sibling.name.equals(newName)) {
                    return false;
                }
            }
            for (Cursor reference : (Iterable<Cursor>) references()::iterator) {
                if (VariableAccess.namespaceOf(reference) != null &&
                    at(reference).lookup(newName, namespace).filter(nearer -> isUnder(nearer.scope, scope.getValue())).isPresent()) {
                    return false;
                }
            }
            boolean[] safe = {true};
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                    if (safe[0] && identifier.getSimpleName().equals(newName) && VariableAccess.namespaceOf(getCursor()) == namespace &&
                        isVisibleAt(Binding.this, getCursor()) &&
                        !at(getCursor()).lookup(newName, namespace).filter(read -> isUnder(read.scope, scope.getValue())).isPresent()) {
                        safe[0] = false;
                    }
                    return identifier;
                }
            }.visit(declaring.getTree(), 0, scope.getParentOrThrow());
            if (!safe[0]) {
                return false;
            }
            if (namespace == Namespace.VARIABLE && isLocal()) {
                // A local may not share its name with a local declared inside its scope or visible where it is
                // declared, unless a class body lies between the two
                return !at(cursor).lookup(newName).filter(outer -> outer.isLocal() && !crossesClassBody(cursor, outer.scope)).isPresent() &&
                       declaredWithin(scope).noneMatch(inner -> inner.namespace == namespace && inner.name.equals(newName) &&
                                                                !crossesClassBody(inner.cursor, scope));
            }
            return true;
        }

        /**
         * Whether the identifier names this member after a dot or as a case label. After a dot it is selected from
         * {@code this} or {@code super} in its own class, or for a field from another instance.
         */
        private boolean selects(Cursor identifier) {
            return selectedFromOwnClass(identifier) || isSameField(identifier) || isCaseLabelOfThisConstant(identifier);
        }

        /**
         * Whether the identifier is a case label naming this enum constant, as the label's attribution tells.
         */
        private boolean isCaseLabelOfThisConstant(Cursor identifier) {
            J.Identifier label = identifier.getValue();
            Object enumClass = scope.getValue();
            return identifier.getParentTreeCursor().getValue() instanceof J.Case &&
                   cursor.getParentTreeCursor().getValue() instanceof J.EnumValue &&
                   enumClass instanceof J.ClassDeclaration && label.getFieldType() != null &&
                   TypeUtils.isOfType(label.getFieldType().getOwner(), ((J.ClassDeclaration) enumClass).getType());
        }

        /**
         * Whether the identifier selects this field from some other instance, as attribution tells.
         */
        private boolean isSameField(Cursor identifier) {
            Object parent = identifier.getParentTreeCursor().getValue();
            J.Identifier selected = identifier.getValue();
            return namespace == Namespace.VARIABLE && type instanceof JavaType.Variable &&
                   parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName() == selected &&
                   selected.getFieldType() != null && TypeUtils.isOfType(selected.getFieldType(), type);
        }

        /**
         * Whether a binding of the same name and namespace comes before this one in its scope, as the member a class
         * declares does before the inherited one it hides.
         */
        private boolean isHidden() {
            for (Binding sibling : getScope().getBindings()) {
                if (sibling.namespace == namespace && sibling.name.equals(name)) {
                    return !sibling.equals(this);
                }
            }
            return false;
        }

        /**
         * Whether the identifier is this member's name selected from {@code this} or {@code super} of the class
         * binding it, which is the innermost class around the identifier.
         */
        private boolean selectedFromOwnClass(Cursor identifier) {
            J scopeTree = scope.getValue();
            if (!(scopeTree instanceof J.ClassDeclaration || scopeTree instanceof J.NewClass)) {
                return false;
            }
            Object parent = identifier.getParentTreeCursor().getValue();
            Expression select = parent instanceof J.FieldAccess && namespace == Namespace.VARIABLE &&
                                ((J.FieldAccess) parent).getName() == identifier.getValue() ? ((J.FieldAccess) parent).getTarget() :
                    parent instanceof J.MethodInvocation && namespace == Namespace.METHOD &&
                    ((J.MethodInvocation) parent).getName() == identifier.getValue() ? ((J.MethodInvocation) parent).getSelect() : null;
            if (!(select instanceof J.Identifier)) {
                return false;
            }
            String qualifier = ((J.Identifier) select).getSimpleName();
            // `super` reaches past a member the class declares itself to the one it inherits, and `this` does not
            if (!("this".equals(qualifier) && !isHidden()) && !("super".equals(qualifier) && getKind() == Kind.INHERITED)) {
                return false;
            }
            for (Cursor c = identifier.getParent(); c != null; c = c.getParent()) {
                if (c.getValue() instanceof J.ClassDeclaration || c.getValue() instanceof J.NewClass && ((J.NewClass) c.getValue()).getBody() != null) {
                    return ((J) c.getValue()).getId().equals(scopeTree.getId());
                }
            }
            return false;
        }

        /**
         * Whether the variable is final or never assigned after its declaration (JLS 4.12.4). A field not declared
         * final counts as assigned, since code outside its scope may assign it. A method or type is never assigned.
         */
        public boolean isEffectivelyFinal() {
            if (namespace != Namespace.VARIABLE) {
                return true;
            }
            J anchor = getTree();
            if (!(anchor instanceof J.Identifier)) {
                if (isLocal()) {
                    // No identifier declares it, as with the parameter a lambda takes without naming it
                    return !referencesInScope().writesOf(this).findAny().isPresent();
                }
                return type instanceof JavaType.Variable && ((JavaType.Variable) type).hasFlags(Flag.Final);
            }
            Cursor declaring = cursor.getParentTreeCursor();
            if (declaring.getValue() instanceof J.EnumValue) {
                return true;
            }
            if (declaring.getValue() instanceof J.VariableDeclarations.NamedVariable) {
                Cursor declarations = declaring.getParentTreeCursor();
                if (declarations.getValue() instanceof J.VariableDeclarations &&
                    ((J.VariableDeclarations) declarations.getValue()).hasModifier(J.Modifier.Type.Final)) {
                    return true;
                }
                Cursor owner = declarations.getParentTreeCursor();
                if (owner.getValue() instanceof J.ClassDeclaration) {
                    // A record component, which is final.
                    return true;
                }
                if (owner.getValue() instanceof J.Block) {
                    Object type = owner.getParentTreeCursor().getValue();
                    if (type instanceof J.ClassDeclaration || type instanceof J.NewClass) {
                        return false;
                    }
                }
            }
            boolean blank = declaring.getValue() instanceof J.VariableDeclarations.NamedVariable &&
                            ((J.VariableDeclarations.NamedVariable) declaring.getValue()).getInitializer() == null &&
                            declaring.getParentTreeCursor().getParentTreeCursor().getValue() instanceof J.Block;
            Set<UUID> assignments = new HashSet<>();
            // The checks above read the declaration alone, and the scope is walked where they do not decide
            for (Cursor write : (Iterable<Cursor>) referencesInScope().writesOf(this)::iterator) {
                if (!blank || !isSimpleAssignment(write) || isInLoopBelow(write, scope)) {
                    return false;
                }
                assignments.add(((J) write.getValue()).getId());
            }
            // A local declared without an initializer may be assigned once on each path (JLS 4.12.4).
            return assignments.size() <= 1 || mostOnOnePath(scope.getValue(), assignments) <= 1;
        }

        /**
         * The most of the given identifiers that one run through the tree can reach, where only one branch of an
         * {@code if}, a conditional expression or an arrow {@code switch} runs.
         */
        private static int mostOnOnePath(J tree, Set<UUID> identifiers) {
            int[] count = {0};
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                    if (identifiers.contains(identifier.getId())) {
                        count[0]++;
                    }
                    return identifier;
                }

                @Override
                public J.If visitIf(J.If iff, Integer p) {
                    visit(iff.getIfCondition(), p);
                    oneOf(Arrays.asList(iff.getThenPart(), iff.getElsePart()), p);
                    return iff;
                }

                @Override
                public J.Ternary visitTernary(J.Ternary ternary, Integer p) {
                    visit(ternary.getCondition(), p);
                    oneOf(Arrays.asList(ternary.getTruePart(), ternary.getFalsePart()), p);
                    return ternary;
                }

                @Override
                public J.Switch visitSwitch(J.Switch switch_, Integer p) {
                    for (Statement case_ : switch_.getCases().getStatements()) {
                        if (!(case_ instanceof J.Case) || ((J.Case) case_).getType() != J.Case.Type.Rule) {
                            return super.visitSwitch(switch_, p);
                        }
                    }
                    visit(switch_.getSelector(), p);
                    oneOf(switch_.getCases().getStatements(), p);
                    return switch_;
                }

                private void oneOf(List<? extends @Nullable J> branches, Integer p) {
                    int before = count[0];
                    int most = before;
                    for (J branch : branches) {
                        count[0] = before;
                        visit(branch, p);
                        most = Math.max(most, count[0]);
                    }
                    count[0] = most;
                }
            }.visit(tree, 0);
            return count[0];
        }

        /**
         * Two bindings are the same where they bind one name in one namespace from one tree, whichever cursors hold
         * it, so a binding is a stable key for facts computed about it.
         */
        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Binding)) {
                return false;
            }
            Binding other = (Binding) o;
            return namespace == other.namespace && name.equals(other.name) && getTree().getId().equals(other.getTree().getId());
        }

        @Override
        public int hashCode() {
            return Objects.hash(namespace, name, getTree().getId());
        }

        private static boolean isSimpleAssignment(Cursor identifier) {
            Object child = identifier.getValue();
            for (Cursor c = identifier.getParentTreeCursor(); ; c = c.getParentTreeCursor()) {
                if (c.getValue() instanceof J.Parentheses) {
                    child = c.getValue();
                    continue;
                }
                return c.getValue() instanceof J.Assignment && ((J.Assignment) c.getValue()).getVariable() == child;
            }
        }

        /**
         * Whether a loop between the identifier and the scope declaring it repeats the identifier.
         */
        private static boolean isInLoopBelow(Cursor identifier, Cursor scope) {
            J scopeTree = scope.getValue();
            for (Cursor c = identifier.getParent(); c != null; c = c.getParent()) {
                if (c.getValue() instanceof J && ((J) c.getValue()).getId().equals(scopeTree.getId())) {
                    return false;
                }
                if (c.getValue() instanceof Loop) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isAssigned(Cursor identifier) {
            return new VariableAccess(identifier).isWriteAccess();
        }

        /**
         * The binding an identifier declares, looked for in each scope around it.
         */
        private static @Nullable Binding declaredBy(Cursor cursor) {
            return cursor.getValue() instanceof J.Identifier && cursor.getParent() != null ?
                    declaredBy(cursor.getParent(), cursor.getValue()) : null;
        }

        /**
         * The binding an identifier declares, looked for in each scope around the cursor.
         */
        private static @Nullable Binding declaredBy(Cursor from, J.Identifier identifier) {
            for (Cursor scope = enclosingScope(from);
                 scope != null;
                 scope = scope.getParent() == null ? null : enclosingScope(scope.getParent())) {
                for (Binding binding : new Scope(scope, scope).getBindings()) {
                    if (binding.getTree() instanceof J.Identifier && binding.getTree().getId().equals(identifier.getId())) {
                        return binding;
                    }
                }
            }
            return null;
        }
    }
}
