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
using OpenRewrite.Test;

namespace OpenRewrite.Tests;

/// <summary>
/// Sources that hold what the snippets of many tests use but don't declare. A test adds one after its own source.
/// </summary>
internal static class SharedSources
{
    public static readonly SourceSpec UsingSystem = new("global using System;", null, "Usings.cs");

    /// <summary>Methods <c>Foo</c> and <c>Bar</c>, which take any arguments and are called without a receiver.</summary>
    public static readonly SourceSpec FooAndBar = new(
        """
        global using static Methods;

        static class Methods
        {
            public static void Foo(params object[] args) { }
            public static void Bar(params object[] args) { }
        }
        """, null, "Methods.cs");

    public static readonly SourceSpec FactAttribute = new(
        """
        class FactAttribute : System.Attribute
        {
            public string DisplayName { get; set; }
        }
        """, null, "FactAttribute.cs");
}
