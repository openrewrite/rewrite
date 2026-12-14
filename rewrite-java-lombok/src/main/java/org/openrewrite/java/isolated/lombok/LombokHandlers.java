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
package org.openrewrite.java.isolated.lombok;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Every handler, one instance of each.
 */
final class LombokHandlers {
    private LombokHandlers() {
    }

    static List<LombokHandler> all() {
        return Collections.unmodifiableList(Arrays.asList(
                new HandleUtilityClass(),
                new HandleFieldDefaults(),
                new HandleBuilder(),
                new HandleSuperBuilder(),
                new HandleData(),
                new HandleValue(),
                new HandleJacksonized(),
                new HandleConstructor(),
                new HandleGetter(),
                new HandleSetter(),
                new HandleWith(),
                new HandleWithBy(),
                new HandleToString(),
                new HandleEqualsAndHashCode(),
                new HandleFieldNameConstants(),
                new HandleLog(),
                new HandleStandardException(),
                new HandleDelegate()
        ));
    }
}
