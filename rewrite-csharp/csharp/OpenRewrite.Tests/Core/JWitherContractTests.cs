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
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.Tests.Core;

/// <summary>
/// Every LST node has a prefix and markers, so every concrete node type must expose the withers for
/// them. <c>Markup</c>, <c>SearchResult</c>, <c>J.SetPrefix</c> and <c>J.SetMarkers</c> all reach
/// those withers reflectively and now throw when a type has none — this test is what keeps that
/// throw unreachable for in-tree nodes.
/// <para>
/// The gap this guards against is invisible without it: <c>Cs.ExpressionStatement</c> delegated
/// <c>Prefix</c>/<c>Markers</c> to the expression it wraps but declared neither wither, so every
/// search recipe that marked a bare expression statement (<c>Foo();</c>) reported nothing at all.
/// </para>
/// </summary>
public class JWitherContractTests
{
    public static TheoryData<Type> NodeTypes()
    {
        var data = new TheoryData<Type>();
        foreach (var type in typeof(J).Assembly.GetTypes())
        {
            if (type is { IsClass: true, IsAbstract: false } && typeof(J).IsAssignableFrom(type))
            {
                data.Add(type);
            }
        }
        return data;
    }

    /// <summary>
    /// Every concrete <c>Tree</c> in the assembly — not just the J family — because
    /// <c>SearchResult.Found</c> accepts any <c>Tree</c> (e.g. <c>ParseError</c> in parse-failure
    /// flows, the Xml family) and throws where the wither is missing.
    /// </summary>
    public static TheoryData<Type> TreeNodeTypes()
    {
        var data = new TheoryData<Type>();
        foreach (var type in typeof(global::OpenRewrite.Core.Tree).Assembly.GetTypes())
        {
            if (type is { IsClass: true, IsAbstract: false } && typeof(global::OpenRewrite.Core.Tree).IsAssignableFrom(type))
            {
                data.Add(type);
            }
        }
        return data;
    }

    [Fact]
    public void WithMethodTypeGivesTheNameTheSameType()
    {
        var type = new JavaType.Method { Name = "M" };
        var name = new Identifier(Guid.NewGuid(), Space.Empty, Markers.Empty, [], "M", null, null);

        var call = new MethodInvocation(Guid.NewGuid(), Space.Empty, Markers.Empty, null, name, null,
            new JContainer<Expression>(Space.Empty, [], Markers.Empty), null).WithMethodType(type);
        Assert.Same(type, call.Name.Type);

        var declaration = new MethodDeclaration(Guid.NewGuid(), Space.Empty, Markers.Empty, [], [], null, null, name,
            new JContainer<Statement>(Space.Empty, [], Markers.Empty), [], null, null, null, null).WithMethodType(type);
        Assert.Same(type, declaration.Name.Type);
    }

    [Fact]
    public void AWitherOfATypeChangesNothingElse()
    {
        var names = new List<string>();
        var types = new List<JavaType>();
        var annotations = new List<JavaType.FullyQualified>();
        var owner = new JavaType.Class { FullyQualifiedName = "Owner" };
        var method = new JavaType.Method(owner, "M", 1L, owner, names, types, types, annotations, ["default"], ["T"]);
        var variable = new JavaType.Variable("v", owner, owner, annotations) { FlagsBitMap = 1L };

        AssertChangesOnly("Name", method, method.WithName("N"));
        AssertChangesOnly("DeclaringType", method, method.WithDeclaringType(null));
        AssertChangesOnly("ReturnType", method, method.WithReturnType(null));
        AssertChangesOnly("ParameterNames", method, method.WithParameterNames(["p"]));
        AssertChangesOnly("ParameterTypes", method, method.WithParameterTypes([owner]));
        AssertChangesOnly("Name", variable, variable.WithName("w"));
        AssertChangesOnly("Owner", variable, variable.WithOwner(null));
        AssertChangesOnly("Type", variable, variable.WithType(null));
    }

    private static void AssertChangesOnly(string property, JavaType before, JavaType after) =>
        Assert.Equal([property], before.GetType().GetProperties()
            .Where(p => !Equals(p.GetValue(before), p.GetValue(after))).Select(p => p.Name));

    [Theory]
    [MemberData(nameof(TreeNodeTypes))]
    public void ExposesWithMarkers(Type nodeType) =>
        Assert.True(nodeType.GetMethod("WithMarkers", [typeof(Markers)]) != null,
            $"{nodeType.FullName} has no WithMarkers(Markers); markers attached to it would be silently dropped.");

    [Theory]
    [MemberData(nameof(NodeTypes))]
    public void ExposesWithPrefix(Type nodeType) =>
        Assert.True(nodeType.GetMethod("WithPrefix", [typeof(Space)]) != null,
            $"{nodeType.FullName} has no WithPrefix(Space); whitespace assigned to it would be silently dropped.");
}
