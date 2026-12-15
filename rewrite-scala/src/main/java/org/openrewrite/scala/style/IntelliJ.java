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
package org.openrewrite.scala.style;

import com.fasterxml.jackson.annotation.JsonCreator;
import org.openrewrite.java.style.BlankLinesStyle;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.java.style.TabsAndIndentsStyle;
import org.openrewrite.style.NamedStyles;

import java.util.Arrays;

import static java.util.Collections.emptySet;
import static org.openrewrite.Tree.randomId;

/**
 * The defaults of the Scala plugin for IntelliJ IDEA, expressed with the Java style types that
 * {@link Autodetect} also produces for Scala sources.
 */
public class IntelliJ extends NamedStyles {
    private static final IntelliJ INSTANCE = new IntelliJ();

    public IntelliJ() {
        super(randomId(),
                "org.openrewrite.scala.IntelliJ",
                "IntelliJ IDEA",
                "IntelliJ IDEA defaults for Scala styles.",
                emptySet(),
                Arrays.asList(
                        tabsAndIndents(),
                        blankLines(),
                        spaces()
                )
        );
    }

    @JsonCreator
    public static IntelliJ defaults() {
        return INSTANCE;
    }

    public static TabsAndIndentsStyle tabsAndIndents() {
        return new TabsAndIndentsStyle(false, 2, 2, 2, false);
    }

    public static BlankLinesStyle blankLines() {
        return new BlankLinesStyle(
                new BlankLinesStyle.KeepMaximum(2, 2, 2, 2),
                new BlankLinesStyle.Minimum(0, 1, 1, 1, 1, 0, 0,
                        0, 0, 0, 1, 1, 0, 1)
        );
    }

    public static SpacesStyle spaces() {
        return org.openrewrite.java.style.IntelliJ.spaces();
    }
}
