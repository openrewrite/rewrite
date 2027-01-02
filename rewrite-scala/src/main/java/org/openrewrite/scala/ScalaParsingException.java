/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.scala;

import org.openrewrite.internal.ToBeRemoved;

/**
 * Exception thrown when parsing Scala source code fails.
 *
 * @deprecated Nothing in OpenRewrite uses this.
 */
@Deprecated
@ToBeRemoved(after = "2027-04-02", reason = "Unused")
public class ScalaParsingException extends RuntimeException {
    public ScalaParsingException(String message) {
        super(message);
    }

    public ScalaParsingException(String message, Throwable cause) {
        super(message, cause);
    }
}
