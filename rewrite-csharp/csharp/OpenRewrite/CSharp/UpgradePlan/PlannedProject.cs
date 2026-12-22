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
using NuGet.Frameworks;
using NuGet.Versioning;
using OpenRewrite.Core;

namespace OpenRewrite.CSharp;

/// <summary>What a recipe asked for a package in a project and target framework.</summary>
public enum PlannedPackageAction
{
    /// <summary>The original reference, unchanged.</summary>
    Keep,
    /// <summary>Raise to at least the planned version; never lowers.</summary>
    Raise,
    /// <summary>Set exactly to the planned version.</summary>
    Set,
    /// <summary>A reference the project does not have yet.</summary>
    Add,
    /// <summary>Remove the reference.</summary>
    Remove
}

/// <summary>A direct package reference of a project and target framework, as planned so far.</summary>
public sealed class PlannedPackage
{
    internal PlannedPackage(string id, NuGetVersion? originalVersion)
    {
        Id = id;
        OriginalVersion = originalVersion;
    }

    public string Id { get; }

    /// <summary>The version the project references before the run, or null for an added reference.</summary>
    public NuGetVersion? OriginalVersion { get; }

    public PlannedPackageAction Action { get; internal set; } = PlannedPackageAction.Keep;

    /// <summary>The planned version, or null when the original version stays or the reference is removed.</summary>
    public PackageVersionSpec? Version { get; internal set; }

    /// <summary>The recipe that last amended this entry.</summary>
    public Recipe? ChangedBy { get; internal set; }

    /// <summary>Every spec asked for since the entry was last set, each with its recipe; the highest pick wins.</summary>
    internal List<(PackageVersionSpec Spec, Recipe By)> Specs { get; } = [];

    /// <summary>Whether the project declares the reference before the run.</summary>
    public bool Declared { get; internal init; }

    public bool IsReferenced => Action != PlannedPackageAction.Remove && (Declared || Version != null);

    /// <summary>
    /// The lowest version the project will reference: the planned spec's lowest version, or the original version.
    /// Conditions on the current version are tested against it.
    /// </summary>
    public NuGetVersion? PlannedMinVersion
    {
        get
        {
            if (Action == PlannedPackageAction.Remove) return null;
            if (Version?.MinVersion is not { } min) return OriginalVersion;
            return Action == PlannedPackageAction.Raise && OriginalVersion != null && OriginalVersion > min ? OriginalVersion : min;
        }
    }
}

/// <summary>A target framework of a project, as planned so far, with its package and framework references.</summary>
public sealed class PlannedFramework
{
    internal PlannedFramework(string name, string? originalName)
    {
        Name = name;
        OriginalName = originalName;
    }

    /// <summary>The planned target framework, such as <c>net10.0</c>.</summary>
    public string Name { get; internal set; }

    /// <summary>The target framework this one replaces, or null when a recipe added it.</summary>
    public string? OriginalName { get; }

    public bool Removed { get; internal set; }

    public Recipe? ChangedBy { get; internal set; }

    /// <summary>Rewrites a Condition attribute for this framework change, supplied by the recipe that changed it.</summary>
    internal Func<string, IReadOnlySet<string>, string, string>? ConditionRewriter { get; set; }

    internal Dictionary<string, PlannedPackage> PackageMap { get; } = new(StringComparer.OrdinalIgnoreCase);

    internal Dictionary<string, (bool Referenced, Recipe ChangedBy)> FrameworkReferenceMap { get; } =
        new(StringComparer.OrdinalIgnoreCase);

    public IReadOnlyCollection<PlannedPackage> Packages => PackageMap.Values;

    public PlannedPackage? Package(string id) => PackageMap.GetValueOrDefault(id);

    /// <summary>Framework references recipes asked to add (true) or remove (false).</summary>
    public IReadOnlyDictionary<string, bool> FrameworkReferenceChanges =>
        FrameworkReferenceMap.ToDictionary(f => f.Key, f => f.Value.Referenced, StringComparer.OrdinalIgnoreCase);

    public NuGetFramework Framework => NuGetFramework.Parse(Name);

    internal bool IsChanged => Removed || OriginalName == null || !string.Equals(Name, OriginalName, StringComparison.OrdinalIgnoreCase);
}

/// <summary>A project's planned state: its target frameworks and, per framework, its direct references.</summary>
public sealed class PlannedProject
{
    internal PlannedProject(string sourcePath, MSBuildProject originalMarker, EvaluatedProject? evaluated)
    {
        SourcePath = sourcePath;
        OriginalMarker = originalMarker;
        Evaluated = evaluated;
        foreach (var tfm in originalMarker.TargetFrameworks)
        {
            var framework = new PlannedFramework(tfm.TargetFrameworkMoniker, tfm.TargetFrameworkMoniker);
            foreach (var reference in tfm.PackageReferences)
            {
                NuGetVersion.TryParse(reference.RequestedVersion ?? reference.ResolvedVersion ?? "", out var version);
                framework.PackageMap[reference.Include] = new PlannedPackage(reference.Include, version) { Declared = true };
            }
            // A reference evaluation sees but the restore leaves out, such as a legacy Microsoft.AspNetCore.App package
            // reference the SDK replaces during the build, can still be removed.
            foreach (var reference in evaluated?.Framework(tfm.TargetFrameworkMoniker)?.References.Values ?? [])
                if (!framework.PackageMap.ContainsKey(reference.Id))
                    framework.PackageMap[reference.Id] = new PlannedPackage(reference.Id, null) { Declared = true };
            FrameworkList.Add(framework);
        }
    }

    /// <summary>The project as MSBuild evaluates its captured build files before the run, or null when it cannot.</summary>
    public EvaluatedProject? Evaluated { get; }

    public string SourcePath { get; }

    public MSBuildProject OriginalMarker { get; }

    internal List<PlannedFramework> FrameworkList { get; } = [];

    internal Dictionary<string, Recipe> RemovedPropertyMap { get; } = new(StringComparer.OrdinalIgnoreCase);

    internal List<(string ItemType, string Pattern, Recipe By)> RemovedItemList { get; } = [];

    /// <summary>The properties a recipe plans to remove from the project file.</summary>
    public IReadOnlyCollection<string> RemovedProperties => RemovedPropertyMap.Keys;

    /// <summary>The items a recipe plans to remove from the project file, by item type and glob of their include.</summary>
    public IReadOnlyList<(string ItemType, string Pattern)> RemovedItems => RemovedItemList.Select(i => (i.ItemType, i.Pattern)).ToList();

    /// <summary>The planned target frameworks, removed ones left out.</summary>
    public IReadOnlyList<PlannedFramework> Frameworks => FrameworkList.Where(f => !f.Removed).ToList();

    public IReadOnlyList<string> TargetFrameworks => Frameworks.Select(f => f.Name).ToList();

    public IReadOnlyList<string> OriginalTargetFrameworks =>
        OriginalMarker.TargetFrameworks.Select(t => t.TargetFrameworkMoniker).ToList();

    /// <summary>The planned framework that matches <paramref name="targetFramework"/>, ignoring a platform version it leaves out.</summary>
    public PlannedFramework? Framework(string targetFramework) =>
        Frameworks.FirstOrDefault(f => TargetFrameworkMatch.Matches(targetFramework, f.Name));

    /// <summary>The original marker's view of the framework a planned framework started from.</summary>
    public TargetFramework? OriginalFramework(PlannedFramework framework) =>
        framework.OriginalName == null ? null
            : OriginalMarker.TargetFrameworks.FirstOrDefault(t =>
                string.Equals(t.TargetFrameworkMoniker, framework.OriginalName, StringComparison.OrdinalIgnoreCase));

    internal bool IsChanged => FrameworkList.Any(f => f.IsChanged ||
                                                      f.PackageMap.Values.Any(p => p.Action != PlannedPackageAction.Keep) ||
                                                      f.FrameworkReferenceMap.Count > 0) ||
                                 RemovedPropertyMap.Count > 0 || RemovedItemList.Count > 0;
}

/// <summary>Compares target framework monikers the way a recipe means them.</summary>
public static class TargetFrameworkMatch
{
    /// <summary>
    /// Whether <paramref name="actual"/> is the framework <paramref name="pattern"/> names. <c>net8</c> matches
    /// <c>net8.0</c>, and a pattern without a platform version, such as <c>net9.0-windows</c>, matches any
    /// platform version.
    /// </summary>
    public static bool Matches(string pattern, string actual)
    {
        if (string.Equals(pattern, actual, StringComparison.OrdinalIgnoreCase))
            return true;
        var p = NuGetFramework.Parse(pattern.TrimStart('.'));
        var a = NuGetFramework.Parse(actual.TrimStart('.'));
        if (p.IsUnsupported || a.IsUnsupported)
            return false;
        return string.Equals(p.Framework, a.Framework, StringComparison.OrdinalIgnoreCase) &&
               p.Version == a.Version &&
               string.Equals(p.Profile, a.Profile, StringComparison.OrdinalIgnoreCase) &&
               string.Equals(p.Platform, a.Platform, StringComparison.OrdinalIgnoreCase) &&
               (p.PlatformVersion == FrameworkConstants.EmptyVersion || p.PlatformVersion == a.PlatformVersion);
    }
}
