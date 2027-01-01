/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.kotlin;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.openrewrite.*;
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.kotlin.tree.K;

import java.util.concurrent.atomic.AtomicBoolean;

@Value
@EqualsAndHashCode(callSuper = false)
public class RenameTypeAlias extends Recipe {

    @Option(displayName = "Old alias name",
            description = "Name of the alias type.",
            example = "OldAlias")
    String aliasName;

    @Option(displayName = "New alias name",
            description = "Name of the alias type.",
            example = "NewAlias")
    String newName;

    @Option(displayName = "Target fully qualified type",
            description = "Fully-qualified class name of the aliased type.",
            example = "org.junit.Assume")
    String fullyQualifiedAliasedType;


    String displayName = "Rename type alias";

    String description = "Change the name of a given type alias.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesType<>(fullyQualifiedAliasedType, true), new KotlinIsoVisitor<ExecutionContext>() {
            @Override
            public K.TypeAlias visitTypeAlias(K.TypeAlias typeAlias, ExecutionContext ctx) {
                K.TypeAlias t = super.visitTypeAlias(typeAlias, ctx);
                if (!aliasName.equals(t.getSimpleName()) || !TypeUtils.isOfClassType(t.getType(), fullyQualifiedAliasedType)) {
                    return t;
                }
                return t.withName(t.getName().withSimpleName(newName));
            }

            @Override
            public J.Import visitImport(J.Import anImport, ExecutionContext ctx) {
                J.Import i = super.visitImport(anImport, ctx);
                J.Identifier name = i.getQualid().getName();
                // The import of a type alias has no type, so its uses tell what it stands for
                if (aliasName.equals(name.getSimpleName()) &&
                    isUsedForAliasedType(anImport.getAlias() == null ? name : anImport.getAlias())) {
                    return i.withQualid(i.getQualid().withName(name.withSimpleName(newName)));
                }
                return i;
            }

            private boolean isUsedForAliasedType(J.Identifier imported) {
                return new KotlinIsoVisitor<AtomicBoolean>() {
                    @Override
                    public J.Import visitImport(J.Import anImport, AtomicBoolean used) {
                        return anImport;
                    }

                    @Override
                    public J.Identifier visitIdentifier(J.Identifier i, AtomicBoolean used) {
                        if (isNameOfAliasedType(i, imported.getSimpleName())) {
                            used.set(true);
                        }
                        return i;
                    }
                }.reduce(getCursor().firstEnclosingOrThrow(JavaSourceFile.class), new AtomicBoolean()).get();
            }

            @Override
            public J.Identifier visitIdentifier(J.Identifier i, ExecutionContext ctx) {
                return isNameOfAliasedType(i, aliasName) ? i.withSimpleName(newName) : i;
            }
        });
    }

    /**
     * Whether an identifier names the aliased type by the given name. Only the name of a variable has a field type,
     * and only the name of a function has a method type.
     */
    private boolean isNameOfAliasedType(J.Identifier i, String name) {
        return name.equals(i.getSimpleName()) && i.getFieldType() == null && !(i.getType() instanceof JavaType.Method) &&
               TypeUtils.isOfClassType(i.getType(), fullyQualifiedAliasedType);
    }
}
