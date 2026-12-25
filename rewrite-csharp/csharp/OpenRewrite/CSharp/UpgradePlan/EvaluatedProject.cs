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
namespace OpenRewrite.CSharp;

/// <summary>A package reference as MSBuild evaluates it for one target framework.</summary>
public sealed class EvaluatedReference
{
    internal EvaluatedReference(EvaluatedPackageReference reference)
    {
        Id = reference.Id;
        Version = reference.Version;
        VersionText = reference.VersionText;
        InProjectFile = reference.InProjectFile;
        Conditional = reference.Conditional;
        Metadata = reference.Metadata;
    }

    public string Id { get; }

    /// <summary>The evaluated version, or null when the version is central or missing.</summary>
    public string? Version { get; }

    /// <summary>The version metadata as written on the item, before evaluation, such as <c>$(JsonVersion)</c> or <c>8.*</c>.</summary>
    public string? VersionText { get; }

    /// <summary>Whether the project file itself declares the item, rather than an import.</summary>
    public bool InProjectFile { get; }

    /// <summary>Whether the item, or a group around it, has a condition.</summary>
    public bool Conditional { get; }

    /// <summary>The names of the item's metadata, such as <c>Version</c>, <c>PrivateAssets</c> or <c>Aliases</c>.</summary>
    public IReadOnlyList<string> Metadata { get; }
}

/// <summary>One target framework of a project as MSBuild evaluates it.</summary>
public sealed class EvaluatedTargetFramework
{
    internal EvaluatedTargetFramework(EvaluatedFramework framework)
    {
        Alias = framework.Alias;
        Name = framework.Framework.GetShortFolderName();
        CentralVersions = framework.CentralVersions;
        References = framework.Packages.ToDictionary(p => p.Key, p => new EvaluatedReference(p.Value), StringComparer.OrdinalIgnoreCase);
        CentralVersionTexts = framework.CentralVersionTexts;
        FrameworkReferences = framework.FrameworkReferences.Keys.ToHashSet(StringComparer.OrdinalIgnoreCase);
    }

    /// <summary>The alias the project declares, such as <c>net9.0-windows</c>.</summary>
    public string Alias { get; }

    /// <summary>The framework's short folder name, such as <c>net9.0-windows7.0</c>.</summary>
    public string Name { get; }

    /// <summary>Whether the project manages package versions centrally.</summary>
    public bool CentralVersions { get; }

    public IReadOnlyDictionary<string, EvaluatedReference> References { get; }

    /// <summary>The central versions, as written on their <c>PackageVersion</c> items, by package id.</summary>
    public IReadOnlyDictionary<string, string> CentralVersionTexts { get; }

    /// <summary>The framework references, including those the SDK adds implicitly.</summary>
    public IReadOnlySet<string> FrameworkReferences { get; }
}

/// <summary>
/// A project as MSBuild evaluates its captured build files: every declared target framework, including those a restore
/// leaves out for want of a workload, its references and a few properties. Recipes read these facts instead of the XML.
/// </summary>
public sealed class EvaluatedProject
{
    internal EvaluatedProject(ProjectEvaluation evaluation)
    {
        SourcePath = evaluation.SourcePath;
        Frameworks = evaluation.Frameworks.Select(f => new EvaluatedTargetFramework(f)).ToList();
        Properties = evaluation.Properties;
        ExplicitCompileItems = evaluation.ExplicitCompileItems;
        var projectFile = evaluation.SourcePath.Replace('\\', '/');
        ProjectFileProperties = evaluation.PropertyDefinitions
            .Where(d => d.File.Equals(projectFile, StringComparison.OrdinalIgnoreCase))
            .Select(d => d.ElementName).ToHashSet(StringComparer.OrdinalIgnoreCase);
        ProjectFileItems = evaluation.Items
            .Where(i => i.Element.File.Equals(projectFile, StringComparison.OrdinalIgnoreCase))
            .Select(i => (i.ItemType, i.Include)).ToList();
    }

    /// <summary>The properties the project file defines where its evaluation reads them.</summary>
    public IReadOnlySet<string> ProjectFileProperties { get; }

    /// <summary>The items of the types a recipe can plan to remove that the project file declares.</summary>
    public IReadOnlyList<(string ItemType, string Include)> ProjectFileItems { get; }

    public string SourcePath { get; }

    public IReadOnlyList<EvaluatedTargetFramework> Frameworks { get; }

    /// <summary>
    /// The evaluated values of the properties recipes may ask about: the SDK flags (<c>UsingMicrosoftNETSdk</c>,
    /// <c>UsingMicrosoftNETSdkWeb</c>, ...), <c>ManagePackageVersionsCentrally</c>, the Microsoft Testing Platform
    /// switches, <c>IsTestProject</c>, <c>OutputType</c>, <c>EnableDefaultItems</c> and <c>EnableDefaultCompileItems</c>. A
    /// property without a value is absent.
    /// </summary>
    public IReadOnlyDictionary<string, string> Properties { get; }

    /// <summary>
    /// The source files, relative to the repository root, that the project's <c>Compile</c> items name by path rather
    /// than by a wildcard, such as files linked from another project's directory.
    /// </summary>
    public IReadOnlySet<string> ExplicitCompileItems { get; }

    public bool IsTrue(string property) =>
        Properties.TryGetValue(property, out var value) && value.Equals("true", StringComparison.OrdinalIgnoreCase);

    /// <summary>Whether the project uses the .NET SDK, rather than a classic project file.</summary>
    public bool UsesSdk => IsTrue("UsingMicrosoftNETSdk");

    /// <summary>The evaluated framework a planned or marker framework name stands for.</summary>
    public EvaluatedTargetFramework? Framework(string name) =>
        Frameworks.FirstOrDefault(f => TargetFrameworkMatch.Matches(name, f.Name) || TargetFrameworkMatch.Matches(name, f.Alias));
}
