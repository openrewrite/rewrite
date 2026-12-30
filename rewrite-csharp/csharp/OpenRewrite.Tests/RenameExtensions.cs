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
using OpenRewrite.Java;

namespace OpenRewrite.Tests;

/// <summary>
/// Edits for the recipes of tests, which leave the renamed node with the type the compiler gives it.
/// </summary>
internal static class RenameExtensions
{
    /// <summary>The call, to a method that differs from the called one only in its name.</summary>
    public static MethodInvocation RenamedTo(this MethodInvocation call, string name)
    {
        var method = Named(call.MethodType, name);
        return call.WithName(call.Name.WithSimpleName(name).WithType(method)).WithMethodType(method);
    }

    public static MethodDeclaration RenamedTo(this MethodDeclaration declaration, string name)
    {
        var method = Named(declaration.MethodType, name);
        return declaration.WithName(declaration.Name.WithSimpleName(name).WithType(method)).WithMethodType(method);
    }

    public static ClassDeclaration RenamedTo(this ClassDeclaration declaration, string name)
    {
        var type = declaration.Type is JavaType.Class { FullyQualifiedName: var old } c
            ? new JavaType.Class
            {
                FullyQualifiedName = old[..^declaration.Name.SimpleName.Length] + name, ClassKind = c.ClassKind,
                FlagsBitMap = c.FlagsBitMap, Supertype = c.Supertype, Interfaces = c.Interfaces
            }
            : declaration.Type;
        return declaration.WithName(declaration.Name.WithSimpleName(name).WithType(type)).WithType(type);
    }

    private static JavaType.Method? Named(JavaType.Method? method, string name) =>
        method == null
            ? null
            : new JavaType.Method(method.DeclaringType, name, method.FlagsBitMap, method.ReturnType, method.ParameterNames,
                method.ParameterTypes, method.ThrownExceptions, method.Annotations, method.DefaultValue,
                method.DeclaredFormalTypeNames);
}
