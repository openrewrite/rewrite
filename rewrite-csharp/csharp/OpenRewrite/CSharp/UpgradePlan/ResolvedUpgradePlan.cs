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
using OpenRewrite.Xml;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.CSharp;

/// <summary>A project as the resolved plan leaves it.</summary>
public sealed class ResolvedProject
{
    internal ResolvedProject(string sourcePath, IReadOnlyList<string> targetFrameworks,
        IReadOnlyDictionary<string, IReadOnlyDictionary<string, string>> packages, bool upgraded, string? notViable)
    {
        SourcePath = sourcePath;
        TargetFrameworks = targetFrameworks;
        Packages = packages;
        Upgraded = upgraded;
        NotViable = notViable;
    }

    public string SourcePath { get; }

    /// <summary>The project's target frameworks once the run's edits are applied.</summary>
    public IReadOnlyList<string> TargetFrameworks { get; }

    /// <summary>Per target framework, the direct package references and their versions once the edits are applied.</summary>
    public IReadOnlyDictionary<string, IReadOnlyDictionary<string, string>> Packages { get; }

    /// <summary>Whether the run changes the project's frameworks or references.</summary>
    public bool Upgraded { get; }

    /// <summary>Why the planned end state was rejected and the project left unchanged, or null.</summary>
    public string? NotViable { get; }
}

/// <summary>Projects the upgrade plan of a run changed, and those it left unchanged and why.</summary>
public class DotNetUpgradeResults() : DataTable<DotNetUpgradeResults.Row>(
    "OpenRewrite.CSharp.DotNetUpgradeResults", ".NET upgrade results",
    "Each project whose target frameworks or package references the recipes planned to change: whether the end state " +
    "was written, and if not, why MSBuild and NuGet rejected it.")
{
    public static readonly DotNetUpgradeResults Instance = new();

    public record Row
    {
        [Column(DisplayName = "Project", Description = "The project file's path in the repository.")]
        public string Project { get; init; } = "";

        [Column(DisplayName = "Result", Description = "`Upgraded`, `Not viable` (the project and the projects tied to it are left unchanged) or `Not checked` (the check could not run, so no project file is changed).")]
        public string Result { get; init; } = "";

        [Column(DisplayName = "Target frameworks", Description = "The project's target frameworks after the run.")]
        public string TargetFrameworks { get; init; } = "";

        [Column(DisplayName = "Reason", Description = "Why the planned end state was rejected.")]
        public string Reason { get; init; } = "";
    }
}

/// <summary>
/// The outcome of resolving a <see cref="DotNetUpgradePlan"/>: the final edits to the build files, the final marker of
/// every project whose inputs change, and each project's end state.
/// </summary>
public sealed class ResolvedUpgradePlan
{
    internal static readonly ResolvedUpgradePlan Unresolved =
        new("The plan was not resolved.", new Dictionary<string, ResolvedProject>(), [], new Dictionary<string, (MSBuildProject, Recipe)>());

    private readonly IReadOnlyList<BuildFileEdit> _edits;
    private readonly IReadOnlyDictionary<string, (MSBuildProject Marker, Recipe Owner)> _markers;

    internal ResolvedUpgradePlan(string? checkFailure, IReadOnlyDictionary<string, ResolvedProject> projects,
        IReadOnlyList<BuildFileEdit> edits, IReadOnlyDictionary<string, (MSBuildProject Marker, Recipe Owner)> markers)
    {
        CheckFailure = checkFailure;
        Projects = projects;
        _edits = edits;
        _markers = markers;
    }

    /// <summary>Why the plan could not be checked, in which case no project file is changed; null when it was.</summary>
    public string? CheckFailure { get; }

    public IReadOnlyDictionary<string, ResolvedProject> Projects { get; }

    /// <summary>
    /// The project with this source path, or with this file name without extension when exactly one project has it.
    /// </summary>
    public ResolvedProject? ProjectNamed(string nameOrPath)
    {
        var normalized = nameOrPath.Replace('\\', '/');
        if (Projects.TryGetValue(normalized, out var byPath) || Projects.TryGetValue(nameOrPath, out byPath))
            return byPath;
        var name = DotNetUpgradePlan.IsProjectFile(normalized) ? Path.GetFileNameWithoutExtension(normalized) : Path.GetFileName(normalized);
        var matches = Projects.Values.Where(p =>
            Path.GetFileNameWithoutExtension(p.SourcePath.Replace('\\', '/')).Equals(name, StringComparison.OrdinalIgnoreCase)).ToList();
        return matches.Count == 1 ? matches[0] : null;
    }

    internal IReadOnlyList<BuildFileEdit> Edits => _edits;

    internal static ResolvedUpgradePlan CheckFailed(DotNetUpgradePlan plan, ExecutionContext ctx, string reason)
    {
        var projects = plan.Projects(ctx).ToDictionary(p => p.SourcePath, p => Unchanged(p, p.IsChanged ? reason : null),
            StringComparer.OrdinalIgnoreCase);
        return new ResolvedUpgradePlan(reason, projects, [], new Dictionary<string, (MSBuildProject, Recipe)>());
    }

    internal static ResolvedProject Unchanged(PlannedProject project, string? reason) =>
        new(project.SourcePath, project.OriginalTargetFrameworks,
            project.OriginalMarker.TargetFrameworks.ToDictionary(t => t.TargetFrameworkMoniker,
                t => (IReadOnlyDictionary<string, string>)t.PackageReferences
                    .Where(r => r.RequestedVersion != null)
                    .GroupBy(r => r.Include, StringComparer.OrdinalIgnoreCase)
                    .ToDictionary(g => g.Key, g => g.First().RequestedVersion!, StringComparer.OrdinalIgnoreCase),
                StringComparer.OrdinalIgnoreCase),
            false, reason);

    /// <summary>Gives <paramref name="document"/> the final edits credited to <paramref name="recipe"/>, and its final marker.</summary>
    internal Document Apply(Document document, Recipe recipe)
    {
        var edits = _edits.Where(e => ReferenceEquals(e.Recipe, recipe) &&
                                      string.Equals(e.SourcePath, document.SourcePath.Replace('\\', '/'), StringComparison.OrdinalIgnoreCase))
            .ToList();
        var result = BuildFileEdit.Apply(document, edits);
        if (_markers.TryGetValue(document.SourcePath.Replace('\\', '/'), out var entry) && ReferenceEquals(entry.Owner, recipe) &&
            result.Markers.FindFirst<MSBuildProject>() is { } existing && !ReferenceEquals(existing, entry.Marker))
            result = result.WithMarkers(result.Markers.Remove<MSBuildProject>().Add(entry.Marker.WithId(existing.Id)));
        return result;
    }

    /// <summary>
    /// Gives the captured build files their final state, so that a later recipe outside the plan which restores a
    /// project sees the final files.
    /// </summary>
    internal void UpdateBuildContext(ExecutionContext ctx)
    {
        if (DotNetBuildContext.Get(ctx) is not { } context || _edits.Count == 0 && _markers.Count == 0)
            return;
        foreach (var (path, document) in context.DocumentSnapshot())
        {
            var result = BuildFileEdit.Apply(document, _edits.Where(e => e.SourcePath.Equals(path, StringComparison.OrdinalIgnoreCase)));
            if (_markers.TryGetValue(path, out var entry) && result.Markers.FindFirst<MSBuildProject>() is { } existing)
                result = result.WithMarkers(result.Markers.Remove<MSBuildProject>().Add(entry.Marker.WithId(existing.Id)));
            if (!ReferenceEquals(result, document))
                context.CaptureIfBuildFile(result);
        }
    }

    internal void Report(ExecutionContext ctx)
    {
        foreach (var project in Projects.Values.Where(p => p.Upgraded || p.NotViable != null))
        {
            DotNetUpgradeResults.Instance.InsertRow(ctx, new DotNetUpgradeResults.Row
            {
                Project = project.SourcePath,
                Result = CheckFailure != null ? "Not checked" : project.NotViable != null ? "Not viable" : "Upgraded",
                TargetFrameworks = string.Join(";", project.TargetFrameworks),
                Reason = project.NotViable ?? ""
            });
        }
    }
}
