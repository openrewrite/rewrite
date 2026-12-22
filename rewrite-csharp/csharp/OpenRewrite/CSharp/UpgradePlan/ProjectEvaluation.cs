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
using System.Text.RegularExpressions;
using Microsoft.Build.Construction;
using Microsoft.Build.Evaluation;
using NuGet.Frameworks;
using OpenRewrite.CSharp.NuGet;
using Serilog;

namespace OpenRewrite.CSharp;

/// <summary>
/// Where an evaluated value is written: a property element, or the attribute or child element of an item. An element
/// is named by its file, its name and its position among the elements of that name in the file, which is how the
/// same element is found in the file's LST.
/// </summary>
internal sealed record ValueLocation(string File, string ElementName, bool IsItem, int Ordinal, string? Metadata,
    bool AsAttribute, string Value);

/// <summary>An item element of a project, such as a <c>PackageReference</c>.</summary>
internal sealed record ItemLocation(string File, string ItemType, int Ordinal);

/// <summary>A package reference as one target framework of a project evaluates it.</summary>
internal sealed record EvaluatedPackageReference(
    string Id,
    string? Version,
    ItemLocation? Element,
    ValueLocation? VersionSource,
    bool InProjectFile,
    bool Conditional,
    bool HasOtherMetadata,
    string? VersionText,
    IReadOnlyList<string> Metadata);

/// <summary>One target framework of a project as MSBuild evaluates it.</summary>
internal sealed record EvaluatedFramework(
    string Alias,
    NuGetFramework Framework,
    bool CentralVersions,
    IReadOnlyDictionary<string, EvaluatedPackageReference> Packages,
    IReadOnlyDictionary<string, ValueLocation?> CentralPackageVersions,
    IReadOnlyDictionary<string, string> CentralVersionTexts,
    ItemLocation? FirstCentralPackageVersion,
    IReadOnlyDictionary<string, ItemLocation?> FrameworkReferences);

/// <summary>An evaluated item that is not a package or framework reference, such as a <c>DotNetCliToolReference</c>.</summary>
internal sealed record EvaluatedItem(string ItemType, string Include, ItemLocation Element);

/// <summary>A project as MSBuild evaluates it: its target frameworks and where they and its references are defined.</summary>
/// <param name="PropertyDefinitions">
/// Every property element in the repository's build files that the evaluation of the project, or of one of its target
/// frameworks, reads, including those a later definition overrides.
/// </param>
/// <param name="Items">The project's items of the types in <see cref="ItemTypes"/>, where the repository's build files declare them.</param>
internal sealed record ProjectEvaluation(
    string SourcePath,
    string TargetFrameworksProperty,
    ValueLocation? TargetFrameworksSource,
    IReadOnlyList<EvaluatedFramework> Frameworks,
    IReadOnlySet<string> Imports,
    ItemLocation? PackageReferenceGroup,
    IReadOnlyDictionary<string, string> Properties,
    IReadOnlySet<string> ExplicitCompileItems,
    IReadOnlyList<ValueLocation> PropertyDefinitions,
    IReadOnlyList<EvaluatedItem> Items)
{
    /// <summary>The item types whose items a recipe can plan to remove.</summary>
    internal static readonly string[] ItemTypes = ["DotNetCliToolReference"];

    /// <summary>The properties recipes may ask about, as the project (without a target framework) evaluates them.</summary>
    internal static readonly string[] PropertyNames =
    [
        "UsingMicrosoftNETSdk", "UsingMicrosoftNETSdkWeb", "UsingMicrosoftNETSdkWorker", "UsingMicrosoftNETSdkRazor",
        "UsingMicrosoftNETSdkBlazorWebAssembly", "ManagePackageVersionsCentrally", "TestingPlatformDotnetTestSupport",
        "UseMicrosoftTestingPlatformRunner", "EnableMicrosoftTestingPlatform", "IsTestProject", "OutputType",
        "EnableDefaultItems", "EnableDefaultCompileItems"
    ];

    private static readonly Regex PropertyReference = new(@"^\$\(([A-Za-z_][A-Za-z0-9_\-]*)\)$", RegexOptions.Compiled);

    /// <summary>
    /// Evaluates the projects at <paramref name="sourcePaths"/> under <paramref name="root"/>, once without and once
    /// per target framework. A project MSBuild cannot evaluate is left out of the result.
    /// </summary>
    internal static Dictionary<string, ProjectEvaluation> Evaluate(string root, IEnumerable<string> sourcePaths,
        IDictionary<string, string> failures)
    {
        MSBuildEnvironment.Ensure();
        var result = new Dictionary<string, ProjectEvaluation>(StringComparer.OrdinalIgnoreCase);
        using (MSBuildEnvironment.EnterOperatingEnvironment())
        {
            var globalProps = NuGetResolver.DesignTimeProperties(null, null);
            using var collection = new ProjectCollection(globalProps);
            foreach (var sourcePath in sourcePaths)
            {
                try
                {
                    result[sourcePath] = Evaluate(root, sourcePath, collection, globalProps);
                }
                catch (Exception ex)
                {
                    Log.Debug("ProjectEvaluation: could not evaluate {Project}: {Error}", sourcePath, ex.Message);
                    failures[sourcePath] = ex.Message;
                }
            }
        }
        return result;
    }

    private static ProjectEvaluation Evaluate(string root, string sourcePath, ProjectCollection collection,
        Dictionary<string, string> globalProps)
    {
        var fullPath = Path.GetFullPath(Path.Combine(root, sourcePath));
        var outer = new Project(fullPath, globalProps, null, collection);
        var listProperty = outer.GetProperty("TargetFrameworks") is { EvaluatedValue.Length: > 0 } ? "TargetFrameworks" : "TargetFramework";
        var declared = outer.GetPropertyValue(listProperty);
        var aliases = declared.Split(';', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
            .Distinct(StringComparer.OrdinalIgnoreCase).ToList();
        var source = Locate(root, outer, outer.GetProperty(listProperty));
        var imports = outer.Imports
            .Select(i => Relative(root, i.ImportedProject.FullPath))
            .OfType<string>()
            .ToHashSet(StringComparer.OrdinalIgnoreCase);

        var frameworks = new List<EvaluatedFramework>();
        var definitions = new Dictionary<(string, string, int), ValueLocation>();
        void Definitions(Project project)
        {
            foreach (var property in project.AllEvaluatedProperties)
                if (property.Xml is { } xml && PropertyLocation(root, xml) is { } location)
                    definitions.TryAdd((location.File.ToLowerInvariant(), location.ElementName.ToLowerInvariant(), location.Ordinal), location);
        }
        Definitions(outer);
        foreach (var alias in aliases)
        {
            var props = new Dictionary<string, string>(globalProps, StringComparer.OrdinalIgnoreCase) { ["TargetFramework"] = alias };
            var inner = new Project(fullPath, props, null, collection);
            frameworks.Add(EvaluateFramework(root, sourcePath, alias, inner));
            Definitions(inner);
            foreach (var import in inner.Imports)
                if (Relative(root, import.ImportedProject.FullPath) is { } relative)
                    imports.Add(relative);
        }
        var items = ItemTypes.SelectMany(outer.GetItems)
            .Where(i => i.Xml != null && i.EvaluatedInclude.Length > 0)
            .Select(i => ItemOf(root, i.Xml) is { } location ? new EvaluatedItem(i.ItemType, i.EvaluatedInclude, location) : null)
            .OfType<EvaluatedItem>()
            .ToList();

        var group = outer.Xml.ItemGroups
            .Where(g => string.IsNullOrEmpty(g.Condition) && g.Parent is ProjectRootElement && g.Items.Any(i => i.ItemType == "PackageReference" && i.Include.Length > 0))
            .Select(g => g.Items.First(i => i.ItemType == "PackageReference" && i.Include.Length > 0))
            .Select(i => ItemOf(root, i))
            .FirstOrDefault();
        var properties = PropertyNames.Select(n => (n, outer.GetPropertyValue(n))).Where(p => p.Item2.Length > 0)
            .ToDictionary(p => p.n, p => p.Item2, StringComparer.OrdinalIgnoreCase);
        var compile = outer.GetItems("Compile")
            .Where(i => i.UnevaluatedInclude.IndexOfAny(['*', '?']) < 0)
            .Select(i => Relative(root, Path.GetFullPath(Path.Combine(outer.DirectoryPath, i.EvaluatedInclude))))
            .OfType<string>()
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        return new ProjectEvaluation(sourcePath, listProperty, source, frameworks, imports, group, properties, compile,
            definitions.Values.ToList(), items);
    }

    private static EvaluatedFramework EvaluateFramework(string root, string sourcePath, string alias, Project inner)
    {
        var framework = NuGetFramework.ParseComponents(inner.GetPropertyValue("TargetFrameworkMoniker"),
            inner.GetPropertyValue("TargetPlatformMoniker"));
        if (framework.IsUnsupported)
            framework = NuGetFramework.Parse(alias);
        var central = string.Equals(inner.GetPropertyValue("ManagePackageVersionsCentrally"), "true", StringComparison.OrdinalIgnoreCase);
        var projectFile = sourcePath.Replace('\\', '/');

        var packages = new Dictionary<string, EvaluatedPackageReference>(StringComparer.OrdinalIgnoreCase);
        foreach (var item in inner.GetItems("PackageReference"))
        {
            if (item.EvaluatedInclude.Length == 0 || packages.ContainsKey(item.EvaluatedInclude))
                continue;
            var metadataName = central && item.GetMetadata("VersionOverride") is { EvaluatedValue.Length: > 0 } ? "VersionOverride" : "Version";
            var version = item.GetMetadata(metadataName);
            var element = item.Xml is { } xml ? ItemOf(root, xml) : null;
            ValueLocation? versionSource = version is { Xml: { } metadataXml }
                ? Follow(root, inner, MetadataLocation(root, metadataXml), 0)
                : null;
            var conditional = item.Xml is { } x && (!string.IsNullOrEmpty(x.Condition) || x.AllParents.Any(p => !string.IsNullOrEmpty(p.Condition)));
            var otherMetadata = item.Xml?.Metadata.Any(m => !m.Name.Equals(metadataName, StringComparison.OrdinalIgnoreCase)) == true ||
                                item.Metadata.Any(m => m.Xml != null && !ReferenceEquals(m.Xml.Parent, item.Xml) &&
                                                       !m.Name.Equals(metadataName, StringComparison.OrdinalIgnoreCase));
            // Under Central Package Management NuGet still takes a version the item itself declares (and reports NU1008).
            var itemVersion = !central || metadataName == "VersionOverride" || version?.Xml != null;
            packages[item.EvaluatedInclude] = new EvaluatedPackageReference(
                item.EvaluatedInclude,
                itemVersion ? version?.EvaluatedValue : null,
                element,
                itemVersion ? versionSource : null,
                element != null && element.File.Equals(projectFile, StringComparison.OrdinalIgnoreCase),
                conditional,
                otherMetadata,
                version?.UnevaluatedValue,
                item.Metadata.Select(m => m.Name).Distinct(StringComparer.OrdinalIgnoreCase).ToList());
        }

        var centralVersions = new Dictionary<string, ValueLocation?>(StringComparer.OrdinalIgnoreCase);
        var centralTexts = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        ItemLocation? firstCentral = null;
        if (central)
        {
            foreach (var item in inner.GetItems("PackageVersion"))
            {
                if (item.Xml != null && firstCentral == null)
                    firstCentral = ItemOf(root, item.Xml);
                if (item.GetMetadata("Version") is { Xml: { } metadataXml } versionMetadata)
                {
                    centralVersions[item.EvaluatedInclude] = Follow(root, inner, MetadataLocation(root, metadataXml), 0);
                    centralTexts[item.EvaluatedInclude] = versionMetadata.UnevaluatedValue;
                }
            }
            foreach (var (id, reference) in packages.ToList())
            {
                if (reference.VersionSource == null && centralVersions.TryGetValue(id, out var location))
                    packages[id] = reference with
                    {
                        Version = inner.GetItems("PackageVersion").FirstOrDefault(i => i.EvaluatedInclude.Equals(id, StringComparison.OrdinalIgnoreCase))?.GetMetadataValue("Version"),
                        VersionSource = location
                    };
            }
        }

        var frameworkReferences = new Dictionary<string, ItemLocation?>(StringComparer.OrdinalIgnoreCase);
        foreach (var item in inner.GetItems("FrameworkReference"))
            frameworkReferences.TryAdd(item.EvaluatedInclude, item.Xml is { } xml ? ItemOf(root, xml) : null);

        return new EvaluatedFramework(alias, framework, central, packages, centralVersions, centralTexts, firstCentral, frameworkReferences);
    }

    /// <summary>Where <paramref name="property"/>'s value is written, following a value that is a single property reference.</summary>
    private static ValueLocation? Locate(string root, Project project, ProjectProperty? property)
    {
        if (property?.Xml is not { } xml)
            return null;
        return Follow(root, project, PropertyLocation(root, xml), 0);
    }

    private static ValueLocation? Follow(string root, Project project, ValueLocation? location, int depth)
    {
        if (location == null || depth > 8)
            return null;
        var match = PropertyReference.Match(location.Value.Trim());
        if (!match.Success)
            return location.Value.Contains("$(") ? null : location;
        var property = project.GetProperty(match.Groups[1].Value);
        return property?.Xml is { } xml ? Follow(root, project, PropertyLocation(root, xml), depth + 1) : null;
    }

    private static ValueLocation? PropertyLocation(string root, ProjectPropertyElement element)
    {
        var file = Relative(root, element.ContainingProject.FullPath);
        if (file == null)
            return null;
        var ordinal = element.ContainingProject.AllChildren.OfType<ProjectPropertyElement>()
            .Where(p => p.Name.Equals(element.Name, StringComparison.OrdinalIgnoreCase))
            .TakeWhile(p => !ReferenceEquals(p, element)).Count();
        return new ValueLocation(file, element.Name, false, ordinal, null, false, element.Value);
    }

    private static ValueLocation? MetadataLocation(string root, ProjectMetadataElement element)
    {
        if (element.Parent is not ProjectItemElement item || ItemOf(root, item) is not { } location)
            return null;
        return new ValueLocation(location.File, item.ItemType, true, location.Ordinal, element.Name,
            element.ExpressedAsAttribute, element.Value);
    }

    private static ItemLocation? ItemOf(string root, ProjectItemElement item)
    {
        var file = Relative(root, item.ContainingProject.FullPath);
        if (file == null)
            return null;
        var ordinal = item.ContainingProject.AllChildren.OfType<ProjectItemElement>()
            .Where(i => i.ItemType.Equals(item.ItemType, StringComparison.OrdinalIgnoreCase))
            .TakeWhile(i => !ReferenceEquals(i, item)).Count();
        return new ItemLocation(file, item.ItemType, ordinal);
    }

    /// <summary>The path of <paramref name="fullPath"/> relative to <paramref name="root"/>, or null when it lies outside.</summary>
    internal static string? Relative(string root, string fullPath)
    {
        var relative = Path.GetRelativePath(root, fullPath);
        return relative == ".." || relative.StartsWith(".." + Path.DirectorySeparatorChar) || Path.IsPathRooted(relative)
            ? null
            : relative.Replace('\\', '/');
    }
}
