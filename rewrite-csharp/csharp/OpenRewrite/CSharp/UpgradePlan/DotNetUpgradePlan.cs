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
using NuGet.Versioning;
using OpenRewrite.Core;
using OpenRewrite.Xml;
using Serilog;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.CSharp;

/// <summary>
/// A rule a recipe states for a family of packages, such as <c>Microsoft.EntityFrameworkCore*</c> at <c>10.0.x</c>.
/// It raises the matching direct references. With <paramref name="CoversTransitive"/> it also covers packages a project
/// only has transitively: one that the planned graph still brings in, but below the rule's line, gets a direct reference.
/// </summary>
/// <param name="Pattern">Package ids, with <c>*</c> as a wildcard.</param>
/// <param name="Version">The version the packages should have at least.</param>
/// <param name="CurrentVersions">When set, only packages whose planned version lies in this range.</param>
/// <param name="AppliesTo">When set, only projects it accepts, by source path.</param>
/// <param name="CoversTransitive">Whether the rule also covers packages the projects only have transitively.</param>
/// <param name="TargetFramework">When set, only the planned target frameworks it names.</param>
/// <param name="RaisesDirect">Whether the rule raises matching direct references; false for a rule about transitive packages only.</param>
/// <param name="Frameworks">When set, only the planned target frameworks it accepts, by short folder name.</param>
public sealed record PackageRule(
    string Pattern,
    PackageVersionSpec Version,
    VersionRange? CurrentVersions = null,
    Func<string, bool>? AppliesTo = null,
    bool CoversTransitive = false,
    string? TargetFramework = null,
    bool RaisesDirect = true,
    Func<string, bool>? Frameworks = null)
{
    public bool Matches(string packageId) => DotNetUpgradePlan.GlobMatches(packageId, Pattern);

    public bool AppliesToFramework(string framework) =>
        (TargetFramework == null || TargetFrameworkMatch.Matches(TargetFramework, framework)) &&
        Frameworks?.Invoke(framework) != false;
}

/// <summary>
/// The desired end state of the .NET projects in a repository, which the recipes of one run amend together.
/// <para>
/// A planning recipe registers itself when its accumulator is created in the scan phase. In the generate phase, which
/// runs once per recipe in list order, each recipe amends the plan so far. The last registered recipe resolves it: the
/// planned build files are evaluated by MSBuild, the package graph is walked and the final direct references are
/// derived, then the final state is restored once. In the edit phase, project files receive only the final edits and
/// markers, and source recipes ask the resolved plan for a project's target frameworks.
/// </para>
/// </summary>
public sealed class DotNetUpgradePlan
{
    internal const string ContextKey = "org.openrewrite.csharp.DotNetUpgradePlan";

    private enum Phase { Scanning, Generating, Resolved, Abandoned }

    private readonly object _lock = new();
    private readonly List<Recipe> _registered = [];
    private readonly List<(PackageRule Rule, Recipe Recipe)> _rules = [];
    private Phase _phase = Phase.Scanning;
    private bool _rejectIncompatible;
    private Dictionary<string, PlannedProject>? _projects;
    private ResolvedUpgradePlan? _resolved;

    /// <summary>The plan of this run, or null when no planning recipe registered.</summary>
    public static DotNetUpgradePlan? Find(ExecutionContext ctx) => ctx.GetMessage<DotNetUpgradePlan>(ContextKey);

    /// <summary>
    /// Registers <paramref name="recipe"/> as a planning recipe of this run. Call it when the recipe's accumulator is
    /// created in the scan phase. A registration after this cycle's generate phase began starts the plan of a new cycle.
    /// </summary>
    public static DotNetUpgradePlan Register(ExecutionContext ctx, Recipe recipe)
    {
        lock (ctx)
        {
            var plan = Find(ctx);
            if (plan == null || plan._phase is Phase.Resolved or Phase.Abandoned)
            {
                plan = new DotNetUpgradePlan();
                ctx.PutMessage(ContextKey, plan);
            }
            lock (plan._lock)
            {
                // A recipe whose scan did not run gets its accumulator in the generate phase: it is too late to plan.
                if (plan._phase == Phase.Scanning && !plan._registered.Contains(recipe, ReferenceEqualityComparer.Instance))
                    plan._registered.Add(recipe);
            }
            return plan;
        }
    }

    /// <summary>
    /// Whether a project whose end state NuGet finds incompatible, such as a package that does not allow a planned
    /// version, is left unchanged. By default it gets its planned changes anyway, with a warning on what conflicts.
    /// </summary>
    public bool RejectsIncompatibleProjects
    {
        get { lock (_lock) return _rejectIncompatible; }
    }

    /// <summary>Leaves projects whose end state NuGet finds incompatible unchanged, for the whole run.</summary>
    public void RejectIncompatibleProjects(Recipe by)
    {
        lock (_lock)
        {
            Amending();
            _rejectIncompatible = true;
        }
    }

    public bool IsRegistered(Recipe recipe)
    {
        lock (_lock) return _registered.Contains(recipe, ReferenceEqualityComparer.Instance);
    }

    internal IReadOnlyList<Recipe> Registered
    {
        get { lock (_lock) return _registered.ToList(); }
    }

    internal IReadOnlyList<(PackageRule Rule, Recipe Recipe)> Rules
    {
        get { lock (_lock) return _rules.ToList(); }
    }

    /// <summary>The projects of the repository, planned as far as the recipes so far amended them.</summary>
    public IReadOnlyList<PlannedProject> Projects(ExecutionContext ctx)
    {
        lock (_lock)
        {
            EnsureProjects(ctx);
            return _projects!.Values.ToList();
        }
    }

    /// <summary>The planned project at <paramref name="sourcePath"/>, or null.</summary>
    public PlannedProject? Project(ExecutionContext ctx, string sourcePath)
    {
        lock (_lock)
        {
            EnsureProjects(ctx);
            return _projects!.GetValueOrDefault(sourcePath);
        }
    }

    private void EnsureProjects(ExecutionContext ctx)
    {
        if (_projects != null)
            return;
        _projects = new Dictionary<string, PlannedProject>(StringComparer.OrdinalIgnoreCase);
        var context = DotNetBuildContext.Get(ctx);
        if (context == null)
            return;
        var evaluations = Evaluate(context).Evaluations;
        foreach (var document in context.Documents.Values.ToArray())
        {
            if (!IsProjectFile(document.SourcePath) || document.Markers.FindFirst<MSBuildProject>() is not { } marker)
                continue;
            var evaluation = evaluations.GetValueOrDefault(document.SourcePath.Replace('\\', '/'));
            // A project whose original restore produced no graph is planned from its evaluation: a project that does
            // not restore today is one an upgrade may have to repair. So is one whose marker names a framework the
            // captured file no longer has, because an earlier recipe of the run rewrote it outside the plan.
            if (marker.TargetFrameworks.Count == 0 || evaluation != null && marker.TargetFrameworks.Any(t =>
                    !evaluation.Frameworks.Any(f => TargetFrameworkMatch.Matches(t.TargetFrameworkMoniker, f.Framework.GetShortFolderName()))))
            {
                if (evaluation == null)
                    continue;
                marker = marker.WithTargetFrameworks(evaluation.Frameworks.Select(f => new TargetFramework(f.Framework.GetShortFolderName(),
                    f.Packages.Values.Select(r => new PackageReference(r.Id, Lowest(r.Version))).ToList())).ToList());
            }
            _projects[document.SourcePath] = new PlannedProject(document.SourcePath, marker,
                evaluation == null ? null : new EvaluatedProject(evaluation));
        }
    }

    private static string? Lowest(string? version) =>
        NuGetVersion.TryParse(version ?? "", out var exact) ? exact.ToNormalizedString()
        : VersionRange.TryParse(version ?? "", out var range) ? range.MinVersion?.ToNormalizedString() : null;

    private (IReadOnlyList<Document> Documents, Dictionary<string, ProjectEvaluation> Evaluations, Dictionary<string, string> Failures)? _evaluated;

    /// <summary>
    /// MSBuild's evaluation of the captured projects, made once and reused while the captured build files are the same
    /// documents.
    /// </summary>
    internal (Dictionary<string, ProjectEvaluation> Evaluations, Dictionary<string, string> Failures) Evaluate(DotNetBuildContext context)
    {
        var documents = context.Documents.Values.ToList();
        lock (_lock)
        {
            if (_evaluated is { } cached && cached.Documents.Count == documents.Count &&
                cached.Documents.Zip(documents).All(d => ReferenceEquals(d.First, d.Second)))
                return (cached.Evaluations, cached.Failures);
        }
        var root = NuGet.NuGetResolver.WithoutSymbolicLinks(Directory.CreateTempSubdirectory("openrewrite-plan-eval-").FullName);
        var failures = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            context.MaterializeAll(root);
            var projects = documents.Where(d => IsProjectFile(d.SourcePath) && d.Markers.FindFirst<MSBuildProject>() != null)
                .Select(d => d.SourcePath.Replace('\\', '/')).ToList();
            var evaluations = ProjectEvaluation.Evaluate(root, projects, failures);
            lock (_lock) _evaluated = (documents, evaluations, failures);
            return (evaluations, failures);
        }
        catch (Exception ex)
        {
            Log.Debug("DotNetUpgradePlan: could not evaluate the captured projects: {Error}", ex.Message);
            failures["*"] = ex.Message;
            return (new Dictionary<string, ProjectEvaluation>(StringComparer.OrdinalIgnoreCase), failures);
        }
        finally
        {
            try { Directory.Delete(root, true); } catch { /* best effort */ }
        }
    }

    internal static bool IsProjectFile(string sourcePath) =>
        Path.GetExtension(sourcePath).ToLowerInvariant() is ".csproj" or ".vbproj" or ".fsproj";

    private void Amending()
    {
        if (_phase is Phase.Resolved or Phase.Abandoned)
            throw new InvalidOperationException("The .NET upgrade plan was already resolved; amend it in the generate phase.");
        _phase = Phase.Generating;
    }

    /// <summary>Replaces <paramref name="framework"/> with <paramref name="newTargetFramework"/>, keeping its references.</summary>
    /// <param name="conditionRewriter">
    /// Rewrites a <c>Condition</c> attribute of the project file that tests the replaced framework: given the
    /// condition, the replaced framework monikers and the new one, it returns the condition to write.
    /// </param>
    public void ReplaceTargetFramework(Recipe by, PlannedFramework framework, string newTargetFramework,
        Func<string, IReadOnlySet<string>, string, string>? conditionRewriter = null)
    {
        lock (_lock)
        {
            Amending();
            if (string.Equals(framework.Name, newTargetFramework, StringComparison.OrdinalIgnoreCase))
                return;
            framework.Name = newTargetFramework;
            framework.ChangedBy = by;
            framework.ConditionRewriter = conditionRewriter ?? framework.ConditionRewriter;
        }
    }

    /// <summary>Removes <paramref name="framework"/> from its project, as when it duplicates another after a replacement.</summary>
    public void RemoveTargetFramework(Recipe by, PlannedFramework framework)
    {
        lock (_lock)
        {
            Amending();
            framework.Removed = true;
            framework.ChangedBy = by;
        }
    }

    /// <summary>Raises <paramref name="id"/> to at least <paramref name="version"/>; a lower spec than the planned one changes nothing.</summary>
    public void RaisePackage(Recipe by, PlannedFramework framework, string id, PackageVersionSpec version) =>
        Amend(by, framework, id, version, PlannedPackageAction.Raise);

    /// <summary>Sets <paramref name="id"/> to exactly <paramref name="version"/>.</summary>
    public void SetPackage(Recipe by, PlannedFramework framework, string id, PackageVersionSpec version) =>
        Amend(by, framework, id, version, PlannedPackageAction.Set);

    /// <summary>Adds a direct reference to <paramref name="id"/>, or raises the one there is.</summary>
    public void AddPackage(Recipe by, PlannedFramework framework, string id, PackageVersionSpec version) =>
        Amend(by, framework, id, version, PlannedPackageAction.Add);

    public void RemovePackage(Recipe by, PlannedFramework framework, string id)
    {
        lock (_lock)
        {
            Amending();
            if (framework.Package(id) is not { } package)
                return;
            if (!package.Declared)
            {
                framework.PackageMap.Remove(id);
                return;
            }
            package.Action = PlannedPackageAction.Remove;
            package.Version = null;
            package.ChangedBy = by;
        }
    }

    private void Amend(Recipe by, PlannedFramework framework, string id, PackageVersionSpec version, PlannedPackageAction action)
    {
        lock (_lock)
        {
            Amending();
            if (framework.Package(id) is not { } package)
            {
                package = framework.PackageMap[id] = new PlannedPackage(id, null) { Action = PlannedPackageAction.Add };
                package.Specs.Add((version, by));
            }
            else if (package.Action == PlannedPackageAction.Remove || action == PlannedPackageAction.Set)
            {
                package.Action = !package.Declared ? PlannedPackageAction.Add : action == PlannedPackageAction.Set
                    ? PlannedPackageAction.Set : PlannedPackageAction.Raise;
                package.Specs.Clear();
                package.Specs.Add((version, by));
            }
            else
            {
                // Specs are compared once they are looked up: 8.x may well pick more than an earlier 8.0.32.
                if (package.Action == PlannedPackageAction.Keep)
                    package.Action = PlannedPackageAction.Raise;
                package.Specs.Add((version, by));
            }
            package.Version = package.Specs.MaxBy(s => s.Spec.MinVersion)!.Spec;
            package.ChangedBy = by;
        }
    }

    /// <summary>
    /// Plans to remove the definitions of <paramref name="name"/> that the project file writes and its evaluation reads.
    /// Definitions in imported files are left alone.
    /// </summary>
    public void RemoveProperty(Recipe by, PlannedProject project, string name)
    {
        lock (_lock)
        {
            Amending();
            // Only a removal that changes the project file makes the project one the plan changes.
            if (project.Evaluated?.ProjectFileProperties.Contains(name) == true)
                project.RemovedPropertyMap[name] = by;
        }
    }

    /// <summary>
    /// Plans to remove the project file's items of <paramref name="itemType"/> whose include matches the glob
    /// <paramref name="includePattern"/>. Only the item types of <c>ProjectEvaluation.ItemTypes</c> are supported.
    /// </summary>
    public void RemoveItems(Recipe by, PlannedProject project, string itemType, string includePattern)
    {
        if (!ProjectEvaluation.ItemTypes.Contains(itemType, StringComparer.OrdinalIgnoreCase))
            throw new ArgumentException($"The plan cannot remove {itemType} items", nameof(itemType));
        lock (_lock)
        {
            Amending();
            if (project.Evaluated?.ProjectFileItems.Any(i => i.ItemType.Equals(itemType, StringComparison.OrdinalIgnoreCase) &&
                                                             GlobMatches(i.Include, includePattern)) == true)
                project.RemovedItemList.Add((itemType, includePattern, by));
        }
    }

    public void AddFrameworkReference(Recipe by, PlannedFramework framework, string name) =>
        SetFrameworkReference(by, framework, name, true);

    public void RemoveFrameworkReference(Recipe by, PlannedFramework framework, string name) =>
        SetFrameworkReference(by, framework, name, false);

    private void SetFrameworkReference(Recipe by, PlannedFramework framework, string name, bool referenced)
    {
        lock (_lock)
        {
            Amending();
            framework.FrameworkReferenceMap[name] = (referenced, by);
        }
    }

    /// <summary>
    /// States <paramref name="rule"/> for the run: raises the matching direct references it applies to now and, when it
    /// covers transitive packages, the matching transitive packages when the plan is resolved. Where several rules cover
    /// a transitive package, the highest version wins.
    /// </summary>
    public void AddPackageRule(Recipe by, PackageRule rule, ExecutionContext ctx)
    {
        lock (_lock)
        {
            Amending();
            EnsureProjects(ctx);
            _rules.Add((rule, by));
        }
        if (!rule.RaisesDirect)
            return;
        foreach (var project in Projects(ctx))
        {
            if (rule.AppliesTo?.Invoke(project.SourcePath) == false)
                continue;
            foreach (var framework in project.Frameworks.Where(f => rule.AppliesToFramework(f.Name)))
            foreach (var package in framework.Packages.ToList())
            {
                if (!package.IsReferenced || !rule.Matches(package.Id))
                    continue;
                if (rule.CurrentVersions != null && (package.PlannedMinVersion is not { } current || !rule.CurrentVersions.Satisfies(current)))
                    continue;
                RaisePackage(by, framework, package.Id, rule.Version);
            }
        }
    }

    /// <summary>
    /// Ends the generate phase of <paramref name="recipe"/>. The last registered recipe resolves the plan here.
    /// </summary>
    public void Generated(Recipe recipe, ExecutionContext ctx)
    {
        List<Recipe> registered;
        lock (_lock)
        {
            if (_phase is Phase.Resolved or Phase.Abandoned)
                return;
            _phase = Phase.Generating;
            registered = _registered.ToList();
        }
        if (registered.Count == 0 || !ReferenceEquals(registered[^1], recipe))
            return;
        ResolvedUpgradePlan resolved;
        try
        {
            resolved = DotNetUpgradePlanResolver.Resolve(this, ctx);
        }
        catch (Exception ex)
        {
            Log.Warning(ex, "DotNetUpgradePlan: the plan could not be resolved");
            resolved = ResolvedUpgradePlan.CheckFailed(this, ctx, "The plan could not be resolved: " + ex.Message);
        }
        resolved.Report(ctx);
        resolved.UpdateBuildContext(ctx);
        lock (_lock)
        {
            _resolved = resolved;
            _phase = Phase.Resolved;
        }
    }

    /// <summary>The resolved plan. Reading it before the last planning recipe's generate phase is an error.</summary>
    public ResolvedUpgradePlan Resolved
    {
        get
        {
            lock (_lock)
            {
                return _phase switch
                {
                    Phase.Resolved => _resolved!,
                    Phase.Abandoned => ResolvedUpgradePlan.Unresolved,
                    _ => throw new InvalidOperationException(
                        "The .NET upgrade plan is read before it was resolved. Only the edit phase may read it.")
                };
            }
        }
    }

    /// <summary>
    /// The resolved plan for the edit phase. When the last planning recipe's generate phase did not run, as when the
    /// scheduler skipped it, the plan stays unresolved and changes no project file.
    /// </summary>
    internal ResolvedUpgradePlan ForEditing()
    {
        lock (_lock)
        {
            if (_phase is Phase.Scanning or Phase.Generating)
            {
                if (_registered.Count > 0)
                    Log.Warning("DotNetUpgradePlan: editing began before the plan was resolved; no project file is changed");
                _phase = Phase.Abandoned;
            }
            return _phase == Phase.Resolved ? _resolved! : ResolvedUpgradePlan.Unresolved;
        }
    }

    /// <summary>
    /// The resolved target frameworks of the project with this source path or name, for a source recipe deciding in
    /// the edit phase whether an API is available. Null when the run has no plan or the plan does not know the project,
    /// as when the plan stayed unresolved.
    /// </summary>
    public static IReadOnlyList<string>? ResolvedTargetFrameworks(ExecutionContext ctx, string projectNameOrPath) =>
        Find(ctx)?.ForEditing().ProjectNamed(projectNameOrPath)?.TargetFrameworks;

    /// <summary>
    /// The project with this source path or name as the resolved plan leaves it, for a source recipe whose edit depends
    /// on the plan's package changes taking effect. Null when the run has no plan or the plan does not know the project.
    /// </summary>
    public static ResolvedProject? ResolvedProject(ExecutionContext ctx, string projectNameOrPath) =>
        Find(ctx)?.ForEditing().ProjectNamed(projectNameOrPath);

    /// <summary>
    /// The edit-phase visitor of a planning recipe: it gives each build file the final edits credited to
    /// <paramref name="recipe"/> and, for a project file, the final marker.
    /// </summary>
    public static XmlVisitor<ExecutionContext> Editor(Recipe recipe) => new PlanEditor(recipe);

    private sealed class PlanEditor(Recipe recipe) : XmlVisitor<ExecutionContext>
    {
        public override Xml.Xml VisitDocument(Document document, ExecutionContext ctx)
        {
            var plan = Find(ctx);
            if (plan == null || !plan.IsRegistered(recipe))
                return document;
            return plan.ForEditing().Apply(document, recipe);
        }
    }

    internal static bool GlobMatches(string value, string pattern)
    {
        if (!pattern.Contains('*'))
            return string.Equals(value, pattern, StringComparison.OrdinalIgnoreCase);
        var regex = "^" + Regex.Escape(pattern).Replace("\\*", ".*") + "$";
        return Regex.IsMatch(value, regex, RegexOptions.IgnoreCase);
    }
}
