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
package org.openrewrite.groovy.service;

import org.jspecify.annotations.Nullable;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.groovy.format.AutoFormatVisitor;
import org.openrewrite.groovy.format.NormalizeFormatVisitor;
import org.openrewrite.groovy.format.SpacesVisitor;
import org.openrewrite.groovy.format.WrappingAndBracesVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.service.AutoFormatService;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.style.StyleHelper;

import static java.util.Collections.singletonList;

public class GroovyAutoFormatService extends AutoFormatService {
    @Override
    public <P> JavaVisitor<P> autoFormatVisitor(@Nullable Tree stopAfter) {
        return new AutoFormatVisitor<>(stopAfter);
    }

    @Override
    public <P> JavaVisitor<P> normalizeFormatVisitor(@Nullable Tree stopAfter) {
        return new NormalizeFormatVisitor<>(stopAfter);
    }

    @Override
    public <P> JavaVisitor<P> wrappingAndBracesVisitor(SourceFile sourceFile, @Nullable Tree stopAfter) {
        return new WrappingAndBracesVisitor<>(sourceFile.getMarkers().findAll(NamedStyles.class), stopAfter);
    }

    @Override
    public <P> JavaVisitor<P> spacesVisitor(SourceFile sourceFile, SpacesStyle spacesStyle, @Nullable Tree stopAfter) {
        return new SpacesVisitor<>(singletonList(StyleHelper.fromStyles(spacesStyle)), stopAfter);
    }
}
