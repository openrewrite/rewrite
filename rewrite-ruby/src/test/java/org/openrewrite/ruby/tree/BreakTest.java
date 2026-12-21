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

import org.junit.jupiter.api.Test;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

public class BreakTest implements RewriteTest {

    @Test
    void breakStatement() {
        rewriteRun(
          ruby(
            """
              for i in 0..5
                 if i > 2 then
                    break
                 end
              end
              """
          )
        );
    }

    @Test
    void breakIfStatement() {
        rewriteRun(
          ruby(
            """
              for i in 0..5
                 break if i > 2
                 puts "hello"
              end
              """
          )
        );
    }

    @Test
    void multipleArrayValues() {
        rewriteRun(
          ruby(
            """
              loop { break [], [] }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicInteger values = new AtomicInteger();
                new RubyIsoVisitor<Integer>() {
                    @Override
                    public Rb.Break visitBreak(Rb.Break control, Integer p) {
                        assertThat(control.getValue()).isInstanceOfSatisfying(Rb.Array.class,
                          array -> assertThat(array.getElements()).hasSize(2));
                        values.incrementAndGet();
                        return super.visitBreak(control, p);
                    }
                }.visit(cu, 0);
                assertThat(values).hasValue(1);
            })
          )
        );
    }
}
