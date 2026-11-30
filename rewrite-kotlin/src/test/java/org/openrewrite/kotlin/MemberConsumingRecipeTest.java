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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.search.FindFields;
import org.openrewrite.java.search.FindInheritedFields;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

/**
 * How far a defect in a type's tables travels, against one in the type on a node.
 * <p>
 * The parse records a property declared in a Kotlin class body and drops one declared in the
 * primary constructor, so {@code class Bounded<T>(val held: T)} is stored with an empty member
 * list. These cases hold the recipe and the source shape fixed and vary only where the property is
 * declared, which is the whole of the defect.
 * <p>
 * Both searches reach the property, which is the answer and not the one expected. A recipe of this
 * kind walks the syntax and asks each node for its own type; it never reads
 * {@code JavaType.FullyQualified.getMembers()}, which is the table the defect emptied. So the
 * defect is real in the type model and unreachable through this recipe.
 * <p>
 * That distinguishes two kinds of attribution defect by how far they travel. A wrong type on a node
 * — a value type recorded as a primitive — defeats every recipe that matches on it, as
 * {@code ChangeTypeReachTest} and {@code RecipeReachTest} both show. A wrong table hanging off a
 * type is only felt by something that reads the table, and a recipe that can re-derive the answer
 * from the tree does not.
 */
class MemberConsumingRecipeTest implements RewriteTest {

    /**
     * The property is declared in the primary constructor, which the parse records no member for —
     * and the search reaches it anyway, because it reads the tree rather than the type's member
     * list. A defect in a table the recipe never consults cannot be felt through that recipe.
     */
    @Test
    void findingAPropertyDeclaredInThePrimaryConstructor() {
        rewriteRun(
                spec -> spec.recipe(new FindFields("Bounded", false, "held")),
                kotlin(
                        """
                          class Bounded<T>(val held: T)

                          val aBounded: Bounded<String> = Bounded("")
                          """,
                        """
                          class Bounded<T>(val /*~~>*/held: T)

                          val aBounded: Bounded<String> = Bounded("")
                          """
                )
        );
    }

    /**
     * The same property declared in the class body, which the parse records. The difference between
     * the two cases is the defect, and the recipe cannot tell them apart.
     */
    @Test
    void findingAPropertyDeclaredInTheClassBody() {
        rewriteRun(
                spec -> spec.recipe(new FindFields("Holder", false, "held")),
                kotlin(
                        """
                          class Holder {
                              val held: String = ""
                          }

                          val aHolder: Holder = Holder()
                          """,
                        """
                          class Holder {
                              val /*~~>*/held: String = ""
                          }

                          val aHolder: Holder = Holder()
                          """
                )
        );
    }

    /**
     * The same two classes read through the member table instead of the tree, which is where the
     * defect is visible. Nothing that re-derives a member from syntax would see this.
     */
    @Test
    void theMemberTableIsWhereTheDefectIsVisible() {
        Map<String, List<String>> members = membersOf(
                """
                  class Bounded<T>(val held: T)

                  class Holder {
                      val held: String = ""
                  }
                  """);
        assertThat(members.get("Bounded"))
                .as("a property declared in the primary constructor is absent from the member table")
                .isEmpty();
        assertThat(members.get("Holder"))
                .as("the same property declared in a class body is present")
                .containsExactly("held");
    }

    /**
     * An inherited member, which no syntax walk can recover: the subclass's own body holds no node
     * for it, so {@code FindInheritedFields} walks the supertype chain and reads each ancestor's
     * member table. That is the table the defect empties, and this is where it should be felt.
     */
    @Test
    void findingAnInheritedPropertyDeclaredInAPrimaryConstructor() {
        assertThat(inheritedFieldNames(
                """
                  open class Base(val held: String)

                  class Derived : Base("")
                  """))
                .as("an inherited property the superclass declared in its primary constructor")
                .isEmpty();
    }

    /**
     * The same hierarchy with the property in the superclass body, where the table is populated.
     * The difference between the two is the defect, and here a recipe does feel it.
     */
    @Test
    void findingAnInheritedPropertyDeclaredInAClassBody() {
        assertThat(inheritedFieldNames(
                """
                  open class Base {
                      val held: String = ""
                  }

                  class Derived : Base()
                  """))
                .as("an inherited property the superclass declared in its body")
                .containsExactly("held");
    }

    private static List<String> inheritedFieldNames(String source) {
        SourceFile parsed = KotlinParser.builder().build()
                .parse(new InMemoryExecutionContext(Throwable::printStackTrace), source)
                .findFirst().orElseThrow();
        List<String> names = new ArrayList<>();
        for (JavaType.Variable field : FindInheritedFields.find((J) parsed, "kotlin.String")) {
            names.add(field.getName());
        }
        names.sort(null);
        return names;
    }

    private static Map<String, List<String>> membersOf(String source) {
        SourceFile parsed = KotlinParser.builder().build()
                .parse(new InMemoryExecutionContext(Throwable::printStackTrace), source)
                .findFirst().orElseThrow();
        Map<String, List<String>> members = new LinkedHashMap<>();
        new KotlinIsoVisitor<Integer>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                JavaType.FullyQualified type = cd.getType();
                if (type != null) {
                    List<String> names = new ArrayList<>();
                    for (JavaType.Variable member : type.getMembers()) {
                        names.add(member.getName());
                    }
                    members.put(cd.getSimpleName(), names);
                }
                return super.visitClassDeclaration(cd, p);
            }
        }.visit(parsed, 0);
        return members;
    }
}
