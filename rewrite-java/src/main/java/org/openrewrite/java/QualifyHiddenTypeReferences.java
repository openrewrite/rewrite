/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.java;

import org.openrewrite.Cursor;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.*;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.openrewrite.java.ShortenFullyQualifiedTypeReferences.isTypeQualifierInExpression;
import static org.openrewrite.java.ShortenFullyQualifiedTypeReferences.isTypeReferenceSafeToShorten;

/**
 * Writes the full name of a type where its simple name means something else. That is so where a class around the
 * reference declares or inherits a type of that name, or where a variable of that name comes before the type.
 */
public class QualifyHiddenTypeReferences<P> extends JavaVisitor<P> {
    private static final Pattern TYPE_IMPORT = Pattern.compile("import\\s+((?:\\w+\\.)+(\\w+))\\s*;\\s*");

    // Strings, characters and comments come first, so a name in one of them isn't found as a name
    private static final Pattern TEXT_OR_NAME = Pattern.compile("\"\"\"(?s:.*?)\"\"\"|\"(?:\\\\.|[^\"\\\\])*+\"|'(?:\\\\.|[^'\\\\])*+'|" +
                                                                "//[^\\n]*|/\\*(?s:.*?)\\*/|([\\p{L}_$][\\p{L}\\p{N}_$]*)");

    // What follows a name that can be a variable as well as a type
    private static final Pattern MEMBER_ACCESS = Pattern.compile("\\s*+(?:\\.(?!\\.)\\s*+(?!(?:class|this|super)\\b)|::\\s*+(?!new\\b))");

    @Override
    public J visitPackage(J.Package pkg, P p) {
        return pkg;
    }

    @Override
    public J visitImport(J.Import import_, P p) {
        return import_;
    }

    @Override
    public Space visitSpace(Space space, Space.Location loc, P p) {
        return space;
    }

    @Override
    public J visitIdentifier(J.Identifier identifier, P p) {
        if (identifier.getFieldType() != null || !(identifier.getType() instanceof JavaType.FullyQualified) ||
            identifier.getType() instanceof JavaType.Unknown || isDeclaredName(identifier)) {
            return super.visitIdentifier(identifier, p);
        }
        JavaType.FullyQualified type = (JavaType.FullyQualified) identifier.getType();
        String name = type.getFullyQualifiedName();
        int simpleName = Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1;
        // A name without a package has no longer form, and neither has a local class
        if (name.indexOf('.') < 0 || !name.startsWith(identifier.getSimpleName(), simpleName) ||
            name.length() != simpleName + identifier.getSimpleName().length() ||
            isTypeReferenceSafeToShorten(getCursor(), identifier.getSimpleName(), type) ||
            isImported(identifier.getSimpleName(), name)) {
            return super.visitIdentifier(identifier, p);
        }
        return FullyQualifyTypeReference.qualifiedName(type, identifier.getPrefix(), identifier.getAnnotations());
    }

    /**
     * Whether the name is that of an import of this type. Attribution leaves out the type of some imports, such as a
     * static import of a member type.
     */
    private boolean isImported(String simpleName, String fullyQualifiedName) {
        Scope.Binding binding = Scope.at(getCursor()).lookup(simpleName, Scope.Namespace.TYPE).orElse(null);
        return binding != null && binding.getTree() instanceof J.Import &&
               ((J.Import) binding.getTree()).getTypeName().equals(fullyQualifiedName) &&
               !(isTypeQualifierInExpression(getCursor()) && Scope.at(getCursor()).lookup(simpleName).isPresent());
    }

    /**
     * Writes the full names of imported types that are hidden at the cursor into Java code that hasn't been parsed yet.
     * Parsed there, their simple names would already mean the other types.
     *
     * @param imports The import statements of the code.
     */
    static String qualifyImported(String code, Set<String> imports, Cursor cursor) {
        for (String statement : imports) {
            Matcher type = TYPE_IMPORT.matcher(statement);
            if (!type.matches() || !code.contains(type.group(2))) {
                continue;
            }
            Scope.Binding binding = Scope.at(cursor).lookup(type.group(2), Scope.Namespace.TYPE).orElse(null);
            // An import of the same name is for AddImport to sort out
            boolean hiddenByType = binding != null && !(binding.getTree() instanceof J.Import) &&
                                   (binding.getType() != null || isTypeParameter(binding)) &&
                                   !TypeUtils.isOfClassType(binding.getType(), type.group(1));
            // A variable comes before the type only where either could stand, as in `Duration.ofMillis(1)`
            boolean hiddenByVariable = Scope.at(cursor).lookup(type.group(2)).isPresent();
            if (!hiddenByType && !hiddenByVariable) {
                continue;
            }
            StringBuffer qualified = new StringBuffer();
            Matcher name = TEXT_OR_NAME.matcher(code);
            while (name.find()) {
                boolean isHidden = type.group(2).equals(name.group(1)) && !isSelected(code, name.start()) &&
                                   (hiddenByType || MEMBER_ACCESS.matcher(code).region(name.end(), code.length()).lookingAt());
                name.appendReplacement(qualified, Matcher.quoteReplacement(isHidden ? type.group(1) : name.group()));
            }
            code = name.appendTail(qualified).toString();
        }
        return code;
    }

    private static boolean isTypeParameter(Scope.Binding binding) {
        return binding.getTree() instanceof J.Identifier &&
               binding.getCursor().getParentTreeCursor().getValue() instanceof J.TypeParameter;
    }

    private static boolean isSelected(String code, int start) {
        int before = start - 1;
        while (before >= 0 && Character.isWhitespace(code.charAt(before))) {
            before--;
        }
        return before >= 0 && code.charAt(before) == '.' && !code.startsWith("..", before - 1);
    }

    private boolean isDeclaredName(J.Identifier identifier) {
        Object parent = getCursor().getParentTreeCursor().getValue();
        return parent instanceof J.ClassDeclaration && ((J.ClassDeclaration) parent).getName().isScope(identifier) ||
               parent instanceof J.MethodDeclaration && ((J.MethodDeclaration) parent).getName().isScope(identifier) ||
               parent instanceof J.FieldAccess && ((J.FieldAccess) parent).getName().isScope(identifier) ||
               parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getName().isScope(identifier);
    }
}
