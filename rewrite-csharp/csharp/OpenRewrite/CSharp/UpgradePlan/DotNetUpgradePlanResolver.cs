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
using NuGet.Common;
using NuGet.Frameworks;
using NuGet.LibraryModel;
using NuGet.ProjectModel;
using NuGet.Versioning;
using OpenRewrite.Core;
using OpenRewrite.CSharp.NuGet;
using OpenRewrite.Xml;
using Serilog;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.CSharp;

/// <summary>
/// Resolves a <see cref="DotNetUpgradePlan"/> in a fixed sequence with one restore at the end:
/// <list type="number">
/// <item>write the planned state to a temporary copy of the build files and confirm by evaluation that each edit gives
/// the planned value;</item>
/// <item>walk the package graph of each planned project and target framework, without a restore;</item>
/// <item>derive the final direct references from that graph: remove the redundant ones, raise the ones below the
/// graph's version, and add those a rule covers that nothing else brings to the rule's line;</item>
/// <item>restore the final state of the projects that are viable so far, which gives the final markers.</item>
/// </list>
/// A project whose end state cannot be made to work, and the projects tied to it, stay unchanged.
/// </summary>
internal static class DotNetUpgradePlanResolver
{
    private sealed class CheckFailedException(string message) : Exception(message);

    /// <summary>The planned or final version of one direct reference, with the recipe credited with it.</summary>
    /// <param name="Pin">A central version that pins a package the project only has transitively.</param>
    private sealed record Intent(NuGetVersion? Version, PlannedPackageAction Action, Recipe? Recipe, bool Pin = false);

    private sealed class ProjectWork(PlannedProject project)
    {
        public PlannedProject Project { get; } = project;
        public List<FrameworkTarget> Frameworks { get; } = [];
        public List<FrameworkReferenceTarget> FrameworkReferences { get; } = [];
        public List<PropertyRemoval> PropertyRemovals { get; } = [];
        public List<ItemRemoval> ItemRemovals { get; } = [];

        /// <summary>Per planned framework, the direct references to change, by package id.</summary>
        public Dictionary<PlannedFramework, Dictionary<string, Intent>> Packages { get; } = new(ReferenceEqualityComparer.Instance);

        public bool Upgraded => Frameworks.Any(f => f.OriginalName == null || f.Name == null ||
                                                    !string.Equals(f.OriginalName, f.Name, StringComparison.OrdinalIgnoreCase)) ||
                                Packages.Values.Any(p => p.Count > 0) || FrameworkReferences.Count > 0 ||
                                PropertyRemovals.Count > 0 || ItemRemovals.Count > 0;

        public ProjectTarget Target() => new(Project.SourcePath, Frameworks,
            Packages.SelectMany(fw => fw.Value.Select(p => new PackageTarget(fw.Key.OriginalName!, fw.Key.Name, p.Key, p.Value.Version, p.Value.Recipe, p.Value.Pin)))
                .ToList(),
            FrameworkReferences, PropertyRemovals, ItemRemovals);
    }

    internal static ResolvedUpgradePlan Resolve(DotNetUpgradePlan plan, ExecutionContext ctx)
    {
        try
        {
            return ResolveAsync(plan, ctx, CancellationToken.None).GetAwaiter().GetResult();
        }
        catch (CheckFailedException ex)
        {
            Log.Warning("DotNetUpgradePlan: the planned end state could not be checked, so no project file is changed: {Reason}", ex.Message);
            return ResolvedUpgradePlan.CheckFailed(plan, ctx, ex.Message);
        }
    }

    private static async Task<ResolvedUpgradePlan> ResolveAsync(DotNetUpgradePlan plan, ExecutionContext ctx, CancellationToken ct)
    {
        var projects = plan.Projects(ctx);
        var context = DotNetBuildContext.Get(ctx);
        var noChange = projects.ToDictionary(p => p.SourcePath, p => ResolvedUpgradePlan.Unchanged(p, null), StringComparer.OrdinalIgnoreCase);
        var transitiveRules = plan.Rules.Where(r => r.Rule.CoversTransitive).ToList();
        bool Covered(PlannedProject project) => transitiveRules.Any(r => r.Rule.AppliesTo?.Invoke(project.SourcePath) != false &&
            project.OriginalMarker.TargetFrameworks.SelectMany(t => t.ResolvedPackages).Any(p => r.Rule.Matches(p.Name)));
        var candidates = projects.Where(p => p.IsChanged || Covered(p)).ToList();
        if (context == null || candidates.Count == 0)
            return new ResolvedUpgradePlan(null, noChange, [], new Dictionary<string, (MSBuildProject, Recipe)>());

        var timings = new Timings();
        var documents = context.DocumentSnapshot();
        using var workspace = new Workspace();
        workspace.AddPackageSources(projects.SelectMany(p => p.OriginalMarker.PackageSources));
        var originalRoot = workspace.Create("original");
        context.MaterializeAll(originalRoot);

        var (evaluations, evaluationFailures) = plan.Evaluate(context);
        timings.Lap("evaluate");
        if (evaluationFailures.TryGetValue("*", out var failure))
            throw new CheckFailedException($"MSBuild cannot evaluate the projects: {failure}");

        using var walk = new PackageGraphWalk(NuGetResolver.LoadSettings(originalRoot));
        var versions = new Dictionary<string, IReadOnlyCollection<NuGetVersion>>(StringComparer.OrdinalIgnoreCase);
        async Task<NuGetVersion?> Pick(string id, PackageVersionSpec spec)
        {
            if (spec.Exact != null && walk.IsInstalled(id, spec.Exact))
                return spec.Exact;
            if (!versions.TryGetValue(id, out var available))
                versions[id] = available = await walk.ListVersionsAsync(id, ct);
            return spec.Pick(available);
        }

        // 1. The planned state, written and confirmed.
        var notViable = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        // A project MSBuild cannot evaluate is left unchanged, with the projects tied to it; the others go ahead.
        foreach (var project in candidates)
            if (evaluationFailures.TryGetValue(project.SourcePath.Replace('\\', '/'), out var error) ||
                evaluationFailures.TryGetValue(project.SourcePath, out error))
                notViable[project.SourcePath] = "MSBuild cannot evaluate the project: " + error;
        var work = new Dictionary<string, ProjectWork>(StringComparer.OrdinalIgnoreCase);
        foreach (var project in candidates)
            work[project.SourcePath] = await PlannedWork(project, Pick);

        var planned = PlannedStateWriter.Write(documents, evaluations, work.Values.Select(w => w.Target()));
        foreach (var (path, reason) in planned.Failures)
            notViable.TryAdd(path, "the planned change cannot be written: " + reason);
        var plannedRoot = workspace.Create("planned");
        context.MaterializeAll(plannedRoot, planned.Edits);
        timings.Lap("write");

        var specs = new Dictionary<string, DependencyGraphSpec>(StringComparer.OrdinalIgnoreCase);
        var toConfirm = work.Where(w => !notViable.ContainsKey(w.Key) && (w.Value.Upgraded || Covered(w.Value.Project))).Select(w => w.Key).ToList();
        var plannedGraph = GraphOf(plannedRoot, toConfirm);
        foreach (var path in toConfirm)
        {
            var item = work[path];
            var dgSpec = plannedGraph;
            var spec = dgSpec == null ? null : SpecOf(dgSpec, Path.Combine(plannedRoot, path));
            if (dgSpec == null || spec == null)
            {
                notViable[path] = "MSBuild cannot evaluate the planned project";
                continue;
            }
            if (Unconfirmed(item, spec) is { } mismatch)
            {
                notViable[path] = "the planned change does not take effect: " + mismatch;
                continue;
            }
            specs[path] = dgSpec;
        }

        timings.Lap("confirm");

        // 2 and 3. The package graph of each planned project, and the final references derived from it.
        var walked = new HashSet<(string Id, NuGetVersion Version)>();
        var removals = new List<(string Path, PlannedFramework Framework, string Id, Intent? Before)>();
        foreach (var (path, dgSpec) in specs)
        {
            var item = work[path];
            var spec = SpecOf(dgSpec, Path.Combine(plannedRoot, path))!;
            var evaluation = evaluations[path];
            var removable = new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
            var pinning = spec.RestoreMetadata is { CentralPackageVersionsEnabled: true, CentralPackageTransitivePinningEnabled: true };
            foreach (var tfi in spec.TargetFrameworks)
            {
                var framework = item.Project.Frameworks.FirstOrDefault(f => TargetFrameworkMatch.Matches(f.Name, tfi.FrameworkName.GetShortFolderName()) ||
                                                                            TargetFrameworkMatch.Matches(f.Name, tfi.TargetAlias));
                var original = framework == null ? null : item.Project.OriginalFramework(framework);
                var direct = tfi.Dependencies.Where(d => !d.AutoReferenced && d.LibraryRange.VersionRange != null &&
                                                         d.LibraryRange.TypeConstraintAllows(LibraryDependencyTarget.Package)).ToList();
                var roots = direct.Select(d => new WalkRoot(d.Name, d.LibraryRange.VersionRange!, WalkRootKind.Direct)).ToList();
                roots.AddRange(tfi.Dependencies.Where(d => d.AutoReferenced && d.LibraryRange.VersionRange != null &&
                                                           d.LibraryRange.TypeConstraintAllows(LibraryDependencyTarget.Package))
                    .Select(d => new WalkRoot(d.Name, d.LibraryRange.VersionRange!, WalkRootKind.Implicit)));
                roots.AddRange(ProjectRoots(dgSpec, spec, tfi, new HashSet<string>(StringComparer.OrdinalIgnoreCase)));
                var ruleRoots = new List<(WalkRoot Root, PackageRule Rule, Recipe Recipe)>();
                foreach (var package in original?.ResolvedPackages ?? [])
                {
                    if (framework == null || direct.Any(d => d.Name.Equals(package.Name, StringComparison.OrdinalIgnoreCase)) ||
                        !NuGetVersion.TryParse(package.ResolvedVersion, out var resolved))
                        continue;
                    (WalkRoot Root, PackageRule Rule, Recipe Recipe)? best = null;
                    foreach (var (rule, recipe) in plan.Rules)
                    {
                        if (!rule.CoversTransitive || rule.AppliesTo?.Invoke(path) == false || !rule.AppliesToFramework(framework.Name) ||
                            !rule.Matches(package.Name) || rule.CurrentVersions != null && !rule.CurrentVersions.Satisfies(resolved))
                            continue;
                        if (await Pick(package.Name, rule.Version) is { } version && version > resolved &&
                            (best == null || version > best.Value.Root.Range.MinVersion))
                            best = (new WalkRoot(package.Name, new VersionRange(version), WalkRootKind.Rule), rule, recipe);
                    }
                    if (best != null)
                        ruleRoots.Add(best.Value);
                }
                roots.AddRange(ruleRoots.Select(r => r.Root));

                var graph = await walk.WalkAsync(tfi.FrameworkName, roots, ct);
                foreach (var (id, selected) in graph.Selected)
                    walked.Add((id.ToLowerInvariant(), selected));
                if (graph.Unresolved.Count > 0)
                {
                    if (walk.FailedSources.Count > 0)
                        throw new CheckFailedException(
                            $"a package feed is unreachable ({string.Join(", ", walk.FailedSources)}) and {string.Join(", ", graph.Unresolved)} could not be resolved");
                    if (plan.RejectsIncompatibleProjects)
                    {
                        notViable[path] = $"NU1101/NU1102: no feed has {string.Join(", ", graph.Unresolved)} for {tfi.TargetAlias}";
                        break;
                    }
                }
                // Without rejection, the final restore reports these conflicts, and they become warnings.
                if (graph.Conflicts.Count > 0 && plan.RejectsIncompatibleProjects)
                {
                    notViable[path] = $"NU1608: {string.Join("; ", graph.Conflicts)} ({tfi.TargetAlias})";
                    break;
                }
                if (framework == null)
                    continue;

                var changes = item.Packages.TryGetValue(framework, out var existing) ? existing : item.Packages[framework] = new(StringComparer.OrdinalIgnoreCase);
                foreach (var dependency in direct)
                {
                    var plannedVersion = dependency.LibraryRange.VersionRange!.MinVersion;
                    if (plannedVersion == null || !graph.Selected.TryGetValue(dependency.Name, out var selected))
                        continue;
                    var others = graph.RequiredByOthers(dependency.Name);
                    var facts = evaluation.Frameworks.FirstOrDefault(f => original != null &&
                        TargetFrameworkMatch.Matches(original.TargetFrameworkMoniker, f.Framework.GetShortFolderName()))?.Packages.GetValueOrDefault(dependency.Name);
                    // Under transitive pinning a removed reference is still pinned to its central version, which the
                    // plan raises only while the reference stays.
                    var canRemove = item.Upgraded && others != null && others >= plannedVersion && facts is { InProjectFile: true, Conditional: false, HasOtherMetadata: false } &&
                                    !HasBuildAssets(original, dependency.Name) &&
                                    !(pinning && (changes.ContainsKey(dependency.Name) || PinOf(tfi, dependency.Name) < selected));
                    removable[dependency.Name] = removable.GetValueOrDefault(dependency.Name, true) && canRemove;
                    if (selected > plannedVersion && !canRemove)
                    {
                        var recipe = changes.GetValueOrDefault(dependency.Name)?.Recipe ?? LastRecipe(plan);
                        changes[dependency.Name] = new Intent(selected, PlannedPackageAction.Raise, recipe);
                    }
                }
                if (pinning)
                    foreach (var (id, selected) in graph.Selected)
                        if (!direct.Any(d => d.Name.Equals(id, StringComparison.OrdinalIgnoreCase)) && !changes.ContainsKey(id) &&
                            PinOf(tfi, id) is { } pinned && pinned < selected)
                            changes[id] = new Intent(selected, PlannedPackageAction.Raise, LastRecipe(plan), Pin: true);
                foreach (var (root, rule, recipe) in ruleRoots)
                {
                    // Only a package something else still brings in: a rule keeps a family together, it adds no new dependency.
                    var others = graph.RequiredByOthers(root.Id);
                    if (others != null && rule.Version.MinVersion is { } lineMin && others < lineMin)
                        changes[root.Id] = new Intent(root.Range.MinVersion, PlannedPackageAction.Add, recipe);
                }
            }
            if (notViable.ContainsKey(path))
                continue;
            foreach (var (id, canRemove) in removable.Where(r => r.Value))
            foreach (var framework in item.Project.Frameworks)
            {
                if (item.Project.OriginalFramework(framework)?.PackageReferences.Any(r => r.Include.Equals(id, StringComparison.OrdinalIgnoreCase)) != true)
                    continue;
                var changes = item.Packages.TryGetValue(framework, out var existing) ? existing : item.Packages[framework] = new(StringComparer.OrdinalIgnoreCase);
                removals.Add((path, framework, id, changes.GetValueOrDefault(id)));
                changes[id] = new Intent(null, PlannedPackageAction.Remove, changes.GetValueOrDefault(id)?.Recipe ?? LastRecipe(plan));
            }
        }

        timings.Lap("walk");

        // 4. The final state, restored once for the projects that are viable so far.
        var ties = Ties(projects, planned, originalRoot);
        var consumers = Consumers(projects, originalRoot);
        Exclude(notViable, ties);
        var final = WriteFinal(documents, evaluations, work, notViable, ties);
        var finalRoot = workspace.Create("final");
        context.MaterializeAll(finalRoot, final.Edits);

        var editedFiles = final.Edits.Select(e => e.SourcePath).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var affected = Affected(projects, evaluations, editedFiles, consumers);
        // Every package the restores below need, read from the feeds at once rather than one by one as they come to it.
        await RemotePackageFileCache.PrefetchAsync(NuGetResolver.LoadSettings(originalRoot),
            walked.Concat(affected.SelectMany(path => work.GetValueOrDefault(path)?.Project.OriginalMarker.TargetFrameworks ?? [])
                .SelectMany(t => t.ResolvedPackages)
                .Select(p => NuGetVersion.TryParse(p.ResolvedVersion, out var v) ? (p.Name.ToLowerInvariant(), v) : default)
                .Where(p => p.Item1 != null)), ct);
        timings.Lap("prefetch");
        var finalLocks = await RestoreAsync(finalRoot, affected, ct);
        timings.Lap("restore final");
        Dictionary<string, LockFile> originalLocks;
        try
        {
            originalLocks = await RestoreAsync(originalRoot, affected, ct);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            // The original state is restored only to compare messages with; one that cannot be restored has none.
            Log.Debug("DotNetUpgradePlan: the original state does not restore: {Error}", ex.Message);
            originalLocks = new Dictionary<string, LockFile>(StringComparer.OrdinalIgnoreCase);
        }
        timings.Lap("restore original");

        // A reference is kept when the final restore shows fewer compile assemblies or build files without it: the
        // feeds' metadata does not say which assets a dependency leaves out, so this is known only now.
        var kept = removals.Where(r => finalLocks.TryGetValue(r.Path, out var finalLock) &&
                                       LosesAssets(finalLock, originalLocks.GetValueOrDefault(r.Path), r.Id)).ToList();
        if (kept.Count > 0)
        {
            foreach (var (path, framework, id, before) in kept)
            {
                if (before == null)
                    work[path].Packages[framework].Remove(id);
                else
                    work[path].Packages[framework][id] = before;
            }
            final = WriteFinal(documents, evaluations, work, notViable, ties);
            context.MaterializeAll(finalRoot = workspace.Create("final-kept"), final.Edits);
            editedFiles = final.Edits.Select(e => e.SourcePath).ToHashSet(StringComparer.OrdinalIgnoreCase);
            affected = Affected(projects, evaluations, editedFiles, consumers);
            finalLocks = await RestoreAsync(finalRoot, affected, ct);
            timings.Lap("restore kept");
        }
        var conflicts = new Dictionary<string, List<ProjectConflict>>(StringComparer.OrdinalIgnoreCase);
        foreach (var path in affected)
        {
            var problems = finalLocks.TryGetValue(path, out var finalLock)
                ? NewProblems(finalLock, originalLocks.GetValueOrDefault(path))
                : [new ProjectConflict("the final state does not restore", null)];
            if (problems.Count == 0)
                continue;
            if (plan.RejectsIncompatibleProjects)
                notViable[path] = string.Join("; ", problems.Select(p => p.Message));
            else
                conflicts[path] = problems;
        }
        if (affected.Any(notViable.ContainsKey))
        {
            Exclude(notViable, ties);
            final = WriteFinal(documents, evaluations, work, notViable, ties);
            context.MaterializeAll(finalRoot = workspace.Create("final-viable"), final.Edits);
            editedFiles = final.Edits.Select(e => e.SourcePath).ToHashSet(StringComparer.OrdinalIgnoreCase);
            affected = Affected(projects, evaluations, editedFiles, consumers).Where(p => !notViable.ContainsKey(p)).ToList();
        }

        var markers = new Dictionary<string, (MSBuildProject, Recipe)>(StringComparer.OrdinalIgnoreCase);
        var registered = plan.Registered.ToList();
        foreach (var path in affected)
        {
            if (notViable.ContainsKey(path) || !finalLocks.TryGetValue(path, out var finalLock) || !documents.TryGetValue(path, out var document))
                continue;
            var projectDirectory = Path.GetDirectoryName(Path.Combine(finalRoot, path))!;
            var marker = MSBuildProjectHelper.CreateMarker(BuildFileEdit.Apply(document, final.Edits.Where(e => e.SourcePath.Equals(path, StringComparison.OrdinalIgnoreCase))),
                finalLock, projectDirectory);
            if (document.Markers.FindFirst<MSBuildProject>() is { } recorded)
                marker = marker.WithGlobalJson(recorded.GlobalJsonPath, recorded.GlobalJson);
            var credited = final.Edits.Where(e => e.SourcePath.Equals(path, StringComparison.OrdinalIgnoreCase) && e.Recipe != null)
                .Select(e => e.Recipe!).ToList();
            var owner = credited.Count > 0 ? credited.MaxBy(r => registered.IndexOf(r))! : registered[0];
            markers[path] = (marker, owner);
        }

        // Each conflict is marked on the project file's reference to the package it names, or on the project.
        var warnings = new Dictionary<string, (IReadOnlyList<(Guid? TagId, string Message)> Warnings, Recipe Owner)>(StringComparer.OrdinalIgnoreCase);
        foreach (var (path, problems) in conflicts)
        {
            if (notViable.ContainsKey(path) || !documents.TryGetValue(path, out var document))
                continue;
            var owner = markers.TryGetValue(path, out var entry) ? entry.Item2
                : final.Edits.Where(e => e.SourcePath.Equals(path, StringComparison.OrdinalIgnoreCase) && e.Recipe != null)
                      .Select(e => e.Recipe!).MaxBy(r => registered.IndexOf(r)) ?? registered[0];
            var located = problems.Select(problem =>
            {
                var element = problem.Package == null || !evaluations.TryGetValue(path, out var evaluation) ? null
                    : evaluation.Frameworks.Select(f => f.Packages.GetValueOrDefault(problem.Package))
                        .FirstOrDefault(r => r is { InProjectFile: true, Element: not null })?.Element;
                var tag = element == null ? null : BuildFileLocator.Find(document, element);
                return (tag?.Id, problem.Message);
            }).ToList();
            warnings[path] = (located, owner);
        }

        var resolvedProjects = new Dictionary<string, ResolvedProject>(StringComparer.OrdinalIgnoreCase);
        foreach (var project in projects)
        {
            var path = project.SourcePath;
            if (notViable.TryGetValue(path, out var reason))
                resolvedProjects[path] = ResolvedUpgradePlan.Unchanged(project, reason);
            else if (work.TryGetValue(path, out var item) && item.Upgraded && final.FilesByProject.ContainsKey(path) && finalLocks.TryGetValue(path, out var finalLock))
                resolvedProjects[path] = Final(project, finalLock, conflicts.GetValueOrDefault(path));
            else if (work.TryGetValue(path, out item) && item.Upgraded && final.FilesByProject.ContainsKey(path))
                resolvedProjects[path] = ResolvedUpgradePlan.Upgraded(project, conflicts.GetValueOrDefault(path) ?? []);
            else
                resolvedProjects[path] = ResolvedUpgradePlan.Unchanged(project, null);
        }
        // A project MSBuild cannot evaluate may be one a recipe would have changed: report it, as it stays unchanged.
        foreach (var (path, error) in evaluationFailures)
            if (!resolvedProjects.ContainsKey(path) && documents.ContainsKey(path))
                resolvedProjects[path] = new ResolvedProject(path, [], new Dictionary<string, IReadOnlyDictionary<string, string>>(), false,
                    "MSBuild cannot evaluate the project: " + error);
        timings.Lap("markers");
        Log.Information("DotNetUpgradePlan: resolved {Projects} projects, {Planned} planned, {Affected} restored, {NotViable} not viable, " +
                        "{Conflicting} upgraded with conflicts in {Timings}",
            projects.Count, work.Count, affected.Count, notViable.Count, warnings.Count, timings);
        return new ResolvedUpgradePlan(null, resolvedProjects, final.Edits, markers, warnings);
    }

    private sealed class Timings
    {
        private readonly System.Diagnostics.Stopwatch _watch = System.Diagnostics.Stopwatch.StartNew();
        private readonly List<string> _laps = [];
        private long _last;

        public void Lap(string step)
        {
            var now = _watch.ElapsedMilliseconds;
            _laps.Add($"{step} {now - _last} ms");
            _last = now;
        }

        public override string ToString() => $"{_watch.ElapsedMilliseconds} ms ({string.Join(", ", _laps)})";
    }

    private static Recipe LastRecipe(DotNetUpgradePlan plan) => plan.Registered[^1];

    private static async Task<ProjectWork> PlannedWork(PlannedProject project, Func<string, PackageVersionSpec, Task<NuGetVersion?>> pick)
    {
        var work = new ProjectWork(project);
        work.PropertyRemovals.AddRange(project.RemovedPropertyMap.Select(p => new PropertyRemoval(p.Key, p.Value)));
        work.ItemRemovals.AddRange(project.RemovedItemList.Select(i => new ItemRemoval(i.ItemType, i.Pattern, i.By)));
        foreach (var framework in project.FrameworkList)
        {
            work.Frameworks.Add(new FrameworkTarget(framework.OriginalName, framework.Removed ? null : framework.Name,
                framework.ChangedBy, framework.ConditionRewriter));
            if (framework.Removed || framework.OriginalName == null)
                continue;
            var changes = new Dictionary<string, Intent>(StringComparer.OrdinalIgnoreCase);
            foreach (var package in framework.Packages)
            {
                if (package.Action == PlannedPackageAction.Keep)
                    continue;
                if (package.Action == PlannedPackageAction.Remove)
                {
                    if (package.Declared)
                        changes[package.Id] = new Intent(null, package.Action, package.ChangedBy);
                    continue;
                }
                NuGetVersion? picked = null;
                Recipe? credited = package.ChangedBy;
                foreach (var (spec, by) in package.Specs)
                {
                    if (await pick(package.Id, spec) is { } candidate && (picked == null || candidate > picked))
                        (picked, credited) = (candidate, by);
                }
                if (picked == null)
                    continue;
                var version = package.Action == PlannedPackageAction.Raise && package.OriginalVersion is { } original && original > picked
                    ? original : picked;
                if (version != package.OriginalVersion)
                    changes[package.Id] = new Intent(version, package.Action, credited);
            }
            work.Packages[framework] = changes;
            foreach (var (name, (referenced, recipe)) in framework.FrameworkReferenceMap)
                work.FrameworkReferences.Add(new FrameworkReferenceTarget(framework.OriginalName, framework.Name, name, referenced, recipe));
        }
        return work;
    }

    private static NuGetVersion? PinOf(TargetFrameworkInformation tfi, string id) =>
        tfi.CentralPackageVersions.TryGetValue(id, out var central) ? central.VersionRange?.MinVersion : null;

    private static PackageSpec? SpecOf(DependencyGraphSpec dgSpec, string projectPath)
    {
        var full = Path.GetFullPath(projectPath);
        return dgSpec.Projects.FirstOrDefault(p =>
            string.Equals(Path.GetFullPath(p.RestoreMetadata?.ProjectPath ?? p.FilePath ?? ""), full, StringComparison.OrdinalIgnoreCase));
    }

    /// <summary>What the planned project's evaluation disagrees with in the plan, or null when each edit took effect.</summary>
    private static string? Unconfirmed(ProjectWork work, PackageSpec spec)
    {
        var evaluated = spec.TargetFrameworks.Select(t => t.FrameworkName.GetShortFolderName()).ToList();
        var plannedNames = work.Project.TargetFrameworks;
        foreach (var name in plannedNames)
            if (!spec.TargetFrameworks.Any(t => TargetFrameworkMatch.Matches(name, t.FrameworkName.GetShortFolderName()) || TargetFrameworkMatch.Matches(name, t.TargetAlias)))
                return $"target framework {name} is missing (evaluated: {string.Join(";", evaluated)})";
        if (spec.TargetFrameworks.Count != plannedNames.Count)
            return $"the project targets {string.Join(";", evaluated)}, not {string.Join(";", plannedNames)}";
        foreach (var (framework, changes) in work.Packages)
        {
            var tfi = spec.TargetFrameworks.FirstOrDefault(t => TargetFrameworkMatch.Matches(framework.Name, t.FrameworkName.GetShortFolderName()) ||
                                                                TargetFrameworkMatch.Matches(framework.Name, t.TargetAlias));
            if (tfi == null)
                continue;
            foreach (var (id, intent) in changes)
            {
                var dependency = tfi.Dependencies.FirstOrDefault(d => d.Name.Equals(id, StringComparison.OrdinalIgnoreCase));
                var actual = dependency?.LibraryRange.VersionRange?.MinVersion;
                var ok = intent.Version == null
                    ? dependency == null
                    : actual != null && (intent.Action == PlannedPackageAction.Raise ? actual >= intent.Version : actual == intent.Version);
                if (!ok)
                    return $"{id} is {actual?.ToNormalizedString() ?? "absent"} for {tfi.TargetAlias}, planned {intent.Version?.ToNormalizedString() ?? "removed"}";
            }
        }
        return null;
    }

    /// <summary>The references a project gets from the projects it references, each walked as a root of its own.</summary>
    private static IEnumerable<WalkRoot> ProjectRoots(DependencyGraphSpec dgSpec, PackageSpec spec, TargetFrameworkInformation tfi, HashSet<string> visited)
    {
        var metadata = spec.RestoreMetadata?.TargetFrameworks.FirstOrDefault(t => t.TargetAlias == tfi.TargetAlias)
                       ?? spec.RestoreMetadata?.TargetFrameworks.FirstOrDefault(t => t.FrameworkName == tfi.FrameworkName);
        foreach (var reference in metadata?.ProjectReferences ?? [])
        {
            if (reference.PrivateAssets == LibraryIncludeFlags.All || !visited.Add(reference.ProjectUniqueName))
                continue;
            var referenced = dgSpec.GetProjectSpec(reference.ProjectUniqueName);
            if (referenced == null)
                continue;
            var nearest = NuGetFrameworkUtility.GetNearest(referenced.TargetFrameworks, tfi.FrameworkName, t => t.FrameworkName);
            if (nearest == null)
                continue;
            foreach (var dependency in nearest.Dependencies)
            {
                if (!dependency.AutoReferenced && dependency.SuppressParent != LibraryIncludeFlags.All && dependency.LibraryRange.VersionRange != null &&
                    dependency.LibraryRange.TypeConstraintAllows(LibraryDependencyTarget.Package))
                    yield return new WalkRoot(dependency.Name, dependency.LibraryRange.VersionRange, WalkRootKind.Project);
            }
            foreach (var root in ProjectRoots(dgSpec, referenced, nearest, visited))
                yield return root;
        }
    }

    /// <summary>
    /// Whether the package has build files from its <c>build</c> folder: those reach only the project that references
    /// the package directly, so removing the reference would lose them.
    /// </summary>
    private static bool HasBuildAssets(TargetFramework? original, string id)
    {
        var package = original?.ResolvedPackages.FirstOrDefault(p => p.Name.Equals(id, StringComparison.OrdinalIgnoreCase));
        return package != null && package.BuildFiles.Concat(package.BuildMultiTargetingFiles)
            .Any(f => f.Replace('\\', '/').StartsWith("build/", StringComparison.OrdinalIgnoreCase));
    }

    /// <summary>
    /// The projects each project is tied to: those it references or that reference it, and those whose planned edits
    /// change the same build file.
    /// </summary>
    private static Dictionary<string, HashSet<string>> Ties(IReadOnlyList<PlannedProject> projects, WriteResult planned, string root)
    {
        var ties = projects.ToDictionary(p => p.SourcePath, _ => new HashSet<string>(StringComparer.OrdinalIgnoreCase), StringComparer.OrdinalIgnoreCase);
        var byFullPath = projects.ToDictionary(p => Path.GetFullPath(Path.Combine(root, p.SourcePath)), p => p.SourcePath, StringComparer.OrdinalIgnoreCase);
        foreach (var project in projects)
        {
            var directory = Path.GetDirectoryName(Path.Combine(root, project.SourcePath))!;
            foreach (var reference in project.OriginalMarker.TargetFrameworks.SelectMany(t => t.ProjectReferences))
            {
                if (byFullPath.TryGetValue(Path.GetFullPath(Path.Combine(directory, reference.Include)), out var other))
                {
                    ties[project.SourcePath].Add(other);
                    ties[other].Add(project.SourcePath);
                }
            }
        }
        foreach (var (project, files) in planned.FilesByProject)
        foreach (var (other, otherFiles) in planned.FilesByProject)
        {
            if (!project.Equals(other, StringComparison.OrdinalIgnoreCase) && files.Overlaps(otherFiles) && ties.ContainsKey(project) && ties.ContainsKey(other))
                ties[project].Add(other);
        }
        return ties;
    }

    /// <summary>For each project, the projects that reference it.</summary>
    private static Dictionary<string, HashSet<string>> Consumers(IReadOnlyList<PlannedProject> projects, string root)
    {
        var consumers = projects.ToDictionary(p => p.SourcePath, _ => new HashSet<string>(StringComparer.OrdinalIgnoreCase), StringComparer.OrdinalIgnoreCase);
        var byFullPath = projects.ToDictionary(p => Path.GetFullPath(Path.Combine(root, p.SourcePath)), p => p.SourcePath, StringComparer.OrdinalIgnoreCase);
        foreach (var project in projects)
        {
            var directory = Path.GetDirectoryName(Path.Combine(root, project.SourcePath))!;
            foreach (var reference in project.OriginalMarker.TargetFrameworks.SelectMany(t => t.ProjectReferences))
                if (byFullPath.TryGetValue(Path.GetFullPath(Path.Combine(directory, reference.Include)), out var referenced))
                    consumers[referenced].Add(project.SourcePath);
        }
        return consumers;
    }

    /// <summary>Extends <paramref name="notViable"/> to every project tied to one in it.</summary>
    private static void Exclude(Dictionary<string, string> notViable, Dictionary<string, HashSet<string>> ties)
    {
        var queue = new Queue<string>(notViable.Keys);
        while (queue.TryDequeue(out var path))
        {
            foreach (var tied in ties.GetValueOrDefault(path) ?? [])
            {
                if (notViable.TryAdd(tied, $"tied to {path}, which is not viable: {notViable[path]}"))
                    queue.Enqueue(tied);
            }
        }
    }

    private static WriteResult WriteFinal(IReadOnlyDictionary<string, Document> documents, IReadOnlyDictionary<string, ProjectEvaluation> evaluations,
        Dictionary<string, ProjectWork> work, Dictionary<string, string> notViable, Dictionary<string, HashSet<string>> ties)
    {
        while (true)
        {
            var result = PlannedStateWriter.Write(documents, evaluations,
                work.Where(w => !notViable.ContainsKey(w.Key) && w.Value.Upgraded).Select(w => w.Value.Target()));
            if (result.Failures.Count == 0)
                return result;
            foreach (var (path, reason) in result.Failures)
                notViable[path] = "the final change cannot be written: " + reason;
            Exclude(notViable, ties);
        }
    }

    /// <summary>The projects whose inputs the final edits change, and those that reference them, directly or not.</summary>
    private static List<string> Affected(IReadOnlyList<PlannedProject> projects, IReadOnlyDictionary<string, ProjectEvaluation> evaluations,
        HashSet<string> editedFiles, Dictionary<string, HashSet<string>> consumers)
    {
        var affected = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var project in projects)
        {
            if (editedFiles.Contains(project.SourcePath.Replace('\\', '/')) ||
                evaluations.TryGetValue(project.SourcePath, out var evaluation) && evaluation.Imports.Overlaps(editedFiles))
                affected.Add(project.SourcePath);
        }
        var queue = new Queue<string>(affected);
        while (queue.TryDequeue(out var path))
        {
            foreach (var consumer in consumers.GetValueOrDefault(path) ?? [])
                if (affected.Add(consumer))
                    queue.Enqueue(consumer);
        }
        return affected.ToList();
    }

    /// <summary>
    /// The restore graph of <paramref name="projects"/> under <paramref name="root"/>, from one MSBuild evaluation of a
    /// temporary solution that lists them, so that projects referenced by several are evaluated once.
    /// </summary>
    private static DependencyGraphSpec? GraphOf(string root, IReadOnlyCollection<string> projects)
    {
        if (projects.Count == 0)
            return null;
        var solution = Path.Combine(root, "openrewrite-plan-" + Tree.RandomId().ToString("N")[..8] + ".slnx");
        // A solution allows a project name once per solution folder, so a repeated name goes into a folder of its own.
        var seen = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        var solutionXml = new System.Xml.Linq.XElement("Solution");
        foreach (var project in projects)
        {
            var element = new System.Xml.Linq.XElement("Project", new System.Xml.Linq.XAttribute("Path", project));
            var name = Path.GetFileNameWithoutExtension(project);
            var occurrence = seen[name] = seen.GetValueOrDefault(name) + 1;
            solutionXml.Add(occurrence == 1 ? element
                : new System.Xml.Linq.XElement("Folder", new System.Xml.Linq.XAttribute("Name", $"/duplicate-{occurrence}-{name}/"), element));
        }
        File.WriteAllText(solution, solutionXml.ToString());
        try
        {
            return NuGetResolver.CreateDependencyGraphSpec(solution);
        }
        finally
        {
            File.Delete(solution);
        }
    }

    private static async Task<Dictionary<string, LockFile>> RestoreAsync(string root, IReadOnlyCollection<string> projects, CancellationToken ct)
    {
        var merged = GraphOf(root, projects);
        if (merged == null)
            return new Dictionary<string, LockFile>(StringComparer.OrdinalIgnoreCase);
        var lockFiles = await NuGetResolver.RestoreAsync(merged, commit: false, readPackagesFromFeeds: true, ct);
        var result = new Dictionary<string, LockFile>(StringComparer.OrdinalIgnoreCase);
        foreach (var path in projects)
            if (lockFiles.TryGetValue(Path.GetFullPath(Path.Combine(root, path)), out var lockFile))
                result[path] = lockFile;
        return result;
    }

    /// <summary>
    /// What the final state's restore reports that the original's did not, or a package that had compile assets in the
    /// original restore and has none for the framework in the final one; null when there is nothing new.
    /// </summary>
    private static List<ProjectConflict> NewProblems(LockFile final, LockFile? original)
    {
        var before = (original?.LogMessages ?? []).Select(m => (m.Code, m.LibraryId)).ToHashSet();
        var problems = final.LogMessages
            .Where(m => m.Level is LogLevel.Error or LogLevel.Warning && !Advisory(m.Code) && !before.Contains((m.Code, m.LibraryId)))
            .Select(m => new ProjectConflict($"{m.Code}: {m.Message}", string.IsNullOrEmpty(m.LibraryId) ? null : m.LibraryId))
            .DistinctBy(p => p.Message).ToList();
        if (problems.Count > 0)
            return problems;
        // An empty list means the package has nothing for the framework. A "_._" placeholder means the framework
        // itself supplies the assemblies, as for System.* packages that later .NET ships in-box.
        static bool Compiles(LockFileTargetLibrary library) => library.CompileTimeAssemblies.Count > 0;
        var compiledBefore = (original?.Targets ?? []).Where(t => string.IsNullOrEmpty(t.RuntimeIdentifier))
            .SelectMany(t => t.Libraries).Where(l => l.Type == "package" && Compiles(l)).Select(l => l.Name)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        // A package with assemblies for other frameworks only does not support this one; one with no lib or ref
        // folder at all, such as an analyzer package, is not meant to be compiled against.
        var hasAssemblies = final.Libraries.Where(l => l.Type == "package" && l.Files.Any(f =>
                f.StartsWith("lib/", StringComparison.OrdinalIgnoreCase) || f.StartsWith("ref/", StringComparison.OrdinalIgnoreCase)))
            .Select(l => l.Name + "/" + l.Version).ToHashSet(StringComparer.OrdinalIgnoreCase);
        foreach (var target in final.Targets.Where(t => string.IsNullOrEmpty(t.RuntimeIdentifier)))
        {
            foreach (var library in target.Libraries.Where(l => l.Type == "package" && !Compiles(l) && compiledBefore.Contains(l.Name ?? "") &&
                                                                hasAssemblies.Contains(l.Name + "/" + l.Version)))
                return [new ProjectConflict($"{library.Name} {library.Version} has no compile assemblies for {target.TargetFramework.GetShortFolderName()}", library.Name)];
        }
        return [];
    }

    /// <summary>
    /// Warnings that advise rather than say the restore is broken: a reference the framework already provides (NU1510)
    /// and known vulnerabilities (NU1900 to NU1905).
    /// </summary>
    private static bool Advisory(NuGetLogCode code) =>
        code == NuGetLogCode.NU1510 || code is >= NuGetLogCode.NU1900 and <= NuGetLogCode.NU1905;

    /// <summary>Whether <paramref name="id"/> has fewer compile assemblies or build files in the final restore than in the original.</summary>
    private static bool LosesAssets(LockFile final, LockFile? original, string id)
    {
        static (int Compile, int Build) Assets(LockFile? lockFile, string id) => (lockFile?.Targets ?? [])
            .Where(t => string.IsNullOrEmpty(t.RuntimeIdentifier))
            .SelectMany(t => t.Libraries).Where(l => string.Equals(l.Name, id, StringComparison.OrdinalIgnoreCase))
            .Aggregate((0, 0), (sum, l) => (sum.Item1 + l.CompileTimeAssemblies.Count(a => !a.Path.EndsWith("_._", StringComparison.Ordinal)),
                sum.Item2 + l.Build.Count(a => !a.Path.EndsWith("_._", StringComparison.Ordinal))));
        var before = Assets(original, id);
        var after = Assets(final, id);
        return after.Compile < before.Compile || after.Build < before.Build;
    }

    private static ResolvedProject Final(PlannedProject project, LockFile lockFile, IReadOnlyList<ProjectConflict>? conflicts)
    {
        var spec = lockFile.PackageSpec;
        var frameworks = spec.TargetFrameworks.Select(t => t.FrameworkName.GetShortFolderName()).ToList();
        var packages = spec.TargetFrameworks.ToDictionary(t => t.FrameworkName.GetShortFolderName(),
            t => (IReadOnlyDictionary<string, string>)t.Dependencies
                .Where(d => !d.AutoReferenced && d.LibraryRange.VersionRange?.MinVersion != null)
                .GroupBy(d => d.Name, StringComparer.OrdinalIgnoreCase)
                .ToDictionary(g => g.Key, g => g.First().LibraryRange.VersionRange!.MinVersion!.ToNormalizedString(), StringComparer.OrdinalIgnoreCase),
            StringComparer.OrdinalIgnoreCase);
        return new ResolvedProject(project.SourcePath, frameworks, packages, true, null, conflicts ?? []);
    }

    /// <summary>Temporary copies of the build files, removed when the plan is resolved.</summary>
    private sealed class Workspace : IDisposable
    {
        private readonly string _root = NuGetResolver.WithoutSymbolicLinks(
            Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "openrewrite-plan-" + Tree.RandomId().ToString("N")[..8])).FullName);

        public string Create(string name) => Directory.CreateDirectory(Path.Combine(_root, name)).FullName;

        /// <summary>Makes the package sources the projects were built with visible to every restore in the workspace.</summary>
        public void AddPackageSources(IEnumerable<PackageSource> sources) => NuGetResolver.WriteInheritedPackageSources(_root, sources);

        public void Dispose()
        {
            try
            {
                Directory.Delete(_root, true);
            }
            catch (Exception ex)
            {
                Log.Debug("DotNetUpgradePlan: could not remove {Root}: {Error}", _root, ex.Message);
            }
        }
    }
}
