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
package org.openrewrite.python.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.python.PythonIsoVisitor;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.tree.Py;
import org.openrewrite.trait.SimpleTraitMatcher;

import java.util.*;
import java.util.function.Function;

import static java.util.Collections.*;
import static org.openrewrite.Tree.randomId;

/**
 * A setup.py, whose call of {@code setup()} takes lists of requirements. A list can also reach it through variables
 * or functions, so any list of strings counts but one that is another argument, such as {@code packages}.
 */
@Value
public class SetupPyFile implements RequirementLists {
    static final Set<String> REQUIREMENT_ARGUMENTS = new HashSet<>(Arrays.asList(
            "install_requires", "extras_require", "setup_requires", "tests_require"));

    Cursor cursor;
    PythonResolutionResult marker;

    @Override
    public boolean lists(String packageName) {
        boolean[] found = {false};
        withLists(null, null, requirements -> {
            found[0] |= requirements.stream().anyMatch(requirement -> RequirementEdit.declares(requirement, packageName));
            List<List<String>> same = new ArrayList<>();
            requirements.forEach(requirement -> same.add(singletonList(requirement)));
            return same;
        });
        return found[0];
    }

    @Override
    public SetupPyFile withTree(SourceFile tree) {
        return new SetupPyFile(new Cursor(cursor.getParentOrThrow(), tree), marker);
    }

    /**
     * @param scope     the argument of {@code setup()} that has to hold a list for it to be edited, or null for any list
     * @param groupName the extra
     */
    @Override
    public SetupPyFile withLists(@Nullable String scope, @Nullable String groupName, Function<List<String>, List<List<String>>> edit) {
        Py.CompilationUnit setupPy = (Py.CompilationUnit) getTree();
        Map<String, Set<String>> arguments = argumentsByVariable(setupPy);
        Py.CompilationUnit edited = (Py.CompilationUnit) new PythonIsoVisitor<Integer>() {
            @Override
            public Py.CollectionLiteral visitCollectionLiteral(Py.CollectionLiteral collection, Integer p) {
                Py.CollectionLiteral c = super.visitCollectionLiteral(collection, p);
                Set<String> of = argumentsOf(getCursor(), arguments);
                boolean inScope = scope == null ? of.isEmpty() || !disjoint(of, REQUIREMENT_ARGUMENTS) :
                        of.contains(scope) && (groupName == null || groupName.equals(extraOf(getCursor())));
                return inScope ? edited(c, edit) : c;
            }
        }.visitNonNull(setupPy, 0, cursor.getParentOrThrow());
        return edited == setupPy ? this : withTree(edited);
    }

    /**
     * The variables that arguments of a call read, and the names of those arguments.
     */
    private static Map<String, Set<String>> argumentsByVariable(Py.CompilationUnit setupPy) {
        Map<String, Set<String>> arguments = new HashMap<>();
        new PythonIsoVisitor<Integer>() {
            @Override
            public Py.NamedArgument visitNamedArgument(Py.NamedArgument argument, Integer p) {
                new PythonIsoVisitor<Integer>() {
                    @Override
                    public J.Identifier visitIdentifier(J.Identifier identifier, Integer q) {
                        arguments.computeIfAbsent(identifier.getSimpleName(), k -> new HashSet<>())
                                .add(argument.getName().getSimpleName());
                        return identifier;
                    }
                }.visit(argument.getValue(), 0);
                return super.visitNamedArgument(argument, p);
            }
        }.visit(setupPy, 0);
        return arguments;
    }

    /**
     * The arguments that a list is part of or reaches through a variable, or none where that can't be told.
     */
    private static Set<String> argumentsOf(Cursor list, Map<String, Set<String>> argumentsByVariable) {
        for (Cursor c = list.getParentTreeCursor(); !(c.getValue() instanceof SourceFile); c = c.getParentTreeCursor()) {
            Object value = c.getValue();
            if (value instanceof Py.NamedArgument) {
                Object call = c.getParentTreeCursor().getValue();
                // extras_require=dict(test=[...])
                if (!(call instanceof J.MethodInvocation) || !"dict".equals(((J.MethodInvocation) call).getSimpleName())) {
                    return singleton(((Py.NamedArgument) value).getName().getSimpleName());
                }
            } else if (value instanceof Py.KeyValue && c.firstEnclosing(Py.NamedArgument.class) == null) {
                String key = stringValue(((Py.KeyValue) value).getKey());
                if (key != null && REQUIREMENT_ARGUMENTS.contains(key)) {
                    return singleton(key);
                }
            } else if (value instanceof J.Assignment || value instanceof J.AssignmentOperation) {
                Expression variable = value instanceof J.Assignment ? ((J.Assignment) value).getVariable() :
                        ((J.AssignmentOperation) value).getVariable();
                return variable instanceof J.Identifier ?
                        argumentsByVariable.getOrDefault(((J.Identifier) variable).getSimpleName(), emptySet()) : emptySet();
            }
        }
        return emptySet();
    }

    private static @Nullable String extraOf(Cursor list) {
        Object parent = list.getParentTreeCursor().getValue();
        return parent instanceof Py.KeyValue ? stringValue(((Py.KeyValue) parent).getKey()) :
                parent instanceof Py.NamedArgument ? ((Py.NamedArgument) parent).getName().getSimpleName() : null;
    }

    private static @Nullable String stringValue(Expression element) {
        return element instanceof J.Literal && ((J.Literal) element).getValue() instanceof String ?
                (String) ((J.Literal) element).getValue() : null;
    }

    private static Py.CollectionLiteral edited(Py.CollectionLiteral list, Function<List<String>, List<List<String>>> edit) {
        JContainer<Expression> container = list.getPadding().getElements();
        List<JRightPadded<Expression>> elements = new ArrayList<>(container.getPadding().getElements());
        List<String> requirements = new ArrayList<>();
        for (JRightPadded<Expression> element : elements) {
            String requirement = stringValue(element.getElement());
            // an expression, which names no package that is known
            requirements.add(requirement == null ? "" : requirement);
        }
        List<List<String>> edited = edit.apply(requirements);
        boolean changed = false;
        for (int i = elements.size() - 1; i >= 0; i--) {
            List<String> becomes = edited.get(i);
            Expression element = elements.get(i).getElement();
            if (becomes.equals(singletonList(requirements.get(i))) || !(element instanceof J.Literal) ||
                !RequirementEdit.isPlainString(((J.Literal) element).getValueSource())) {
                continue;
            }
            changed = true;
            if (becomes.isEmpty()) {
                remove(elements, i);
                continue;
            }
            if (!becomes.get(0).equals(requirements.get(i))) {
                elements.set(i, elements.get(i).withElement(withValue((J.Literal) element, becomes.get(0))));
            }
            if (becomes.size() > 1) {
                insertAfter(elements, i, withValue((J.Literal) element, becomes.get(1)).withId(randomId()));
            }
        }
        return changed ? list.getPadding().withElements(container.getPadding().withElements(elements)) : list;
    }

    private static J.Literal withValue(J.Literal literal, String value) {
        String source = RequirementEdit.quoted(value, literal.getValueSource().charAt(0));
        return literal.withValueSource(source).withValue(source.substring(1, source.length() - 1));
    }

    private static void remove(List<JRightPadded<Expression>> elements, int i) {
        JRightPadded<Expression> removed = elements.remove(i);
        if (elements.isEmpty()) {
            return;
        }
        Space before = removed.getElement().getPrefix();
        if (i == 0) {
            JRightPadded<Expression> first = elements.get(0);
            elements.set(0, first.withElement(first.getElement().withPrefix(before)));
        } else if (i < elements.size()) {
            JRightPadded<Expression> next = elements.get(i);
            elements.set(i, next.withElement(next.getElement().withPrefix(
                    concatenate(lineEnd(before), afterLineEnd(next.getElement().getPrefix())))));
        } else {
            JRightPadded<Expression> last = elements.get(i - 1);
            TrailingComma comma = removed.getMarkers().findFirst(TrailingComma.class).orElse(null);
            Space after = afterLineEnd(removed.getAfter());
            elements.set(i - 1, comma == null ?
                    last.withAfter(concatenate(lineEnd(before), after)).withMarkers(removed.getMarkers()) :
                    last.withAfter(after).withMarkers(removed.getMarkers().setByType(comma.withSuffix(
                            concatenate(lineEnd(before), afterLineEnd(comma.getSuffix()))))));
        }
    }

    private static void insertAfter(List<JRightPadded<Expression>> elements, int i, J.Literal added) {
        JRightPadded<Expression> old = elements.get(i);
        Space prefix = old.getElement().getPrefix();
        String whitespace = prefix.getComments().isEmpty() ? prefix.getWhitespace() : prefix.getLastWhitespace();
        Space own = Space.format(whitespace.isEmpty() ? " " : whitespace);
        if (i < elements.size() - 1) {
            JRightPadded<Expression> next = elements.get(i + 1);
            Space after = next.getElement().getPrefix();
            elements.set(i + 1, next.withElement(next.getElement().withPrefix(afterLineEnd(after))));
            elements.add(i + 1, new JRightPadded<>(added.withPrefix(concatenate(lineEnd(after), own)), Space.EMPTY, Markers.EMPTY));
            return;
        }
        TrailingComma comma = old.getMarkers().findFirst(TrailingComma.class).orElse(null);
        Space after = comma == null ? old.getAfter() : comma.getSuffix();
        elements.set(i, old.withAfter(Space.EMPTY).withMarkers(Markers.EMPTY));
        elements.add(new JRightPadded<>(added.withPrefix(concatenate(lineEnd(after), own)),
                comma == null ? afterLineEnd(after) : old.getAfter(),
                comma == null ? old.getMarkers() : old.getMarkers().setByType(comma.withSuffix(afterLineEnd(after)))));
    }

    /**
     * The comment that ends the line before {@code next}.
     */
    private static Space lineEnd(Space next) {
        return next.getComments().isEmpty() || next.getWhitespace().contains("\n") ? Space.EMPTY :
                Space.build(next.getWhitespace(), singletonList(next.getComments().get(0).withSuffix("")));
    }

    private static Space afterLineEnd(Space next) {
        return lineEnd(next).isEmpty() ? next : Space.build(next.getComments().get(0).getSuffix(),
                new ArrayList<>(next.getComments().subList(1, next.getComments().size())));
    }

    private static Space concatenate(Space lineEnd, Space next) {
        if (lineEnd.getComments().isEmpty()) {
            return next;
        }
        List<Comment> comments = new ArrayList<>();
        comments.add(lineEnd.getComments().get(0).withSuffix(next.getWhitespace()));
        comments.addAll(next.getComments());
        return Space.build(lineEnd.getWhitespace(), comments);
    }

    public static class Matcher extends SimpleTraitMatcher<SetupPyFile> {
        @Override
        protected @Nullable SetupPyFile test(Cursor cursor) {
            Object value = cursor.getValue();
            return value instanceof Py.CompilationUnit && ((SourceFile) value).getSourcePath().endsWith("setup.py") ?
                    new SetupPyFile(cursor, RequirementLists.markerOf((SourceFile) value)) : null;
        }
    }
}
