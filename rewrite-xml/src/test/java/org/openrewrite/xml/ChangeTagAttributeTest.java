/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.xml;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.xml.Assertions.html;
import static org.openrewrite.xml.Assertions.xml;

class ChangeTagAttributeTest implements RewriteTest {

    @DocumentExample
    @Test
    void alterAttributeWhenElementAndAttributeMatch() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", "myBean2.subpackage", "myBean.subpackage", null)),
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            """
              <beans>
                  <bean id='myBean2.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void alterAttributeWithNullOldValue() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", "myBean2.subpackage", null, null)),
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            """
              <beans>
                  <bean id='myBean2.subpackage'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void removeAttribute() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", null, "myBean.subpackage", null)),
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            """
              <beans>
                  <bean/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void attributeNotMatched() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", "myBean2.subpackage", "not.matched", null)),
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }


    @Test
    void alterAttributeWithRegex() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", "myBean2.$1", "myBean\\.(.*)", true)),
          xml(
            """
              <beans>
                  <bean id='myBean.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """,
            """
              <beans>
                  <bean id='myBean2.subpackage.subpackage2'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void changeTagAttributeAndXSDProblem() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("//*[namespace-uri() = 'http://java.sun.com/xml/ns/jaxb' and local-name() = 'bindings']",
            "version", "3.0", "1.0", false)),
          xml(
            """
              <schema xmlns="http://www.w3.org/2001/XMLSchema"
              xmlns:xenc="http://www.w3.org/2001/04/xmlenc#"
              xmlns:ds="http://www.w3.org/2000/09/xmldsig#"
              targetNamespace="http://www.w3.org/2001/04/xmlenc#"
              elementFormDefault="qualified" version="1.0"/>
              """
          )
        );
    }

    @Test
    void idempotentWhenAttributeAlreadyHasNewValue() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", "myBean2.subpackage", null, null)),
          xml(
            """
              <beans>
                  <bean id='myBean2.subpackage'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void idempotentWithOldValueAndRegex() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("bean", "id", "myBean2.$1", "myBean\\.(.*)", true)),
          xml(
            """
              <beans>
                  <bean id='myBean2.subpackage'/>
                  <other id='myBean.subpackage.subpackage2'/>
              </beans>
              """
          )
        );
    }

    @Test
    void htmlBooleanAttributeGetsAValue() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("//input", "disabled", "disabled", null, null)),
          html(
            "<form><input disabled name=q></form>",
            "<form><input disabled=\"disabled\" name=q></form>"
          )
        );
    }

    @Test
    void htmlBooleanAttributeMatchesTrue() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("//input", "disabled", "false", "true", null)),
          html(
            "<form><input disabled name=q></form>",
            "<form><input disabled=\"false\" name=q></form>"
          )
        );
    }

    @Test
    void htmlUnquotedValueStaysUnquotedWhenItCan() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("//div", "class", "sidebar", null, null)),
          html(
            "<div class=main>text</div>",
            "<div class=sidebar>text</div>"
          )
        );
    }

    @Test
    void htmlUnquotedValueIsQuotedWhenItMustBe() {
        rewriteRun(
          spec -> spec.recipe(new ChangeTagAttribute("//div", "class", "main wide", null, null)),
          html(
            "<div class=main>text</div>",
            "<div class=\"main wide\">text</div>"
          )
        );
    }

    @Test
    void instanceName() {
        assertThat(new ChangeTagAttribute("bean", "class", "new.Bean", "old.Bean", null).getInstanceName())
          .isEqualTo("Change XML attribute `class` of `bean` from `old.Bean` to `new.Bean`");
        assertThat(new ChangeTagAttribute("bean", "id", "myBean", null, null).getInstanceName())
          .isEqualTo("Change XML attribute `id` of `bean` to `myBean`");
    }
}
