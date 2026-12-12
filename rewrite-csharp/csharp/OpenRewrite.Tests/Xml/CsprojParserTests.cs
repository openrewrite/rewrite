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
using NuGet.ProjectModel;
using OpenRewrite.CSharp;
using OpenRewrite.Xml;

namespace OpenRewrite.Tests.Xml;

public class CsprojParserTests
{
    [Fact]
    public void CsprojParserRunsInProcessRestoreAndAttachesFullMarker()
    {
        var parser = new CsprojParser();
        var doc = parser.Parse(
            """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net8.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
              </ItemGroup>
            </Project>
            """);

        var marker = doc.Markers.FindFirst<MSBuildProject>();
        Assert.NotNull(marker);
        Assert.Equal("Microsoft.NET.Sdk", marker.Sdk);
        // The in-process restore (PackageSpec/RestoreRunner -> LockFile) yields full metadata
        Assert.Single(marker.TargetFrameworks);
        Assert.Equal("net8.0", marker.TargetFrameworks[0].TargetFrameworkMoniker);
        Assert.Single(marker.TargetFrameworks[0].PackageReferences);
        var pkgRef = marker.TargetFrameworks[0].PackageReferences[0];
        Assert.Equal("Newtonsoft.Json", pkgRef.Include);
        Assert.Equal("13.0.3", pkgRef.RequestedVersion);
        Assert.Equal("13.0.3", pkgRef.ResolvedVersion);

        // Extended asset data from the lock file
        var resolved = marker.TargetFrameworks[0].ResolvedPackages
            .Single(p => p.Name == "Newtonsoft.Json");
        Assert.Equal("package", resolved.Type);
        Assert.Contains(resolved.CompileAssemblies, p => p.EndsWith("Newtonsoft.Json.dll"));
        Assert.Contains(resolved.RuntimeAssemblies, p => p.EndsWith("Newtonsoft.Json.dll"));
        Assert.Equal(0, resolved.Depth);
    }

    [Fact]
    public void PackagesConfigProjectGetsFullMarker()
    {
        var parser = new CsprojParser();
        var docs = parser.ParseAll(
        [
            (
                """
                <?xml version="1.0" encoding="utf-8"?>
                <Project ToolsVersion="15.0" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
                  <PropertyGroup>
                    <TargetFrameworkVersion>v4.8</TargetFrameworkVersion>
                    <OutputType>Library</OutputType>
                  </PropertyGroup>
                  <ItemGroup>
                    <Reference Include="Newtonsoft.Json, Version=13.0.0.0, Culture=neutral, PublicKeyToken=30ad4fe6b2a6aeed">
                      <HintPath>..\packages\Newtonsoft.Json.13.0.3\lib\net45\Newtonsoft.Json.dll</HintPath>
                    </Reference>
                  </ItemGroup>
                </Project>
                """,
                "Legacy/Legacy.csproj"
            ),
            (
                """
                <?xml version="1.0" encoding="utf-8"?>
                <packages>
                  <package id="Newtonsoft.Json" version="13.0.3" targetFramework="net48" />
                </packages>
                """,
                "Legacy/packages.config"
            )
        ]);

        var csprojDoc = docs[0];
        var marker = csprojDoc.Markers.FindFirst<MSBuildProject>();
        Assert.NotNull(marker);
        // Legacy packages.config projects get a full dependency graph from the
        // synthesized PackageSpec restore.
        Assert.Single(marker.TargetFrameworks);
        Assert.Equal("net48", marker.TargetFrameworks[0].TargetFrameworkMoniker);
        // PackageReferences stays 1:1 with csproj <PackageReference> items (none here);
        // the packages.config directs appear as depth-0 entries in the resolved graph.
        Assert.Empty(marker.TargetFrameworks[0].PackageReferences);
        var resolved = marker.TargetFrameworks[0].ResolvedPackages
            .Single(p => p.Name == "Newtonsoft.Json");
        Assert.Equal("13.0.3", resolved.ResolvedVersion);
        Assert.Equal(0, resolved.Depth);
        Assert.Contains(resolved.CompileAssemblies, p => p.EndsWith("Newtonsoft.Json.dll"));

        // packages.config itself parses as plain XML without a project marker
        Assert.Null(docs[1].Markers.FindFirst<MSBuildProject>());
    }

    [Fact]
    public void MarkerCreatedFromLockFile()
    {
        // Hand-crafted lock file (same JSON shape as project.assets.json) parsed with
        // LockFileFormat, verifying the LockFile -> marker mapping without any restore.
        var lockFileJson = """
            {
              "version": 3,
              "targets": {
                "net8.0": {
                  "Newtonsoft.Json/13.0.3": {
                    "type": "package",
                    "compile": {
                      "lib/net6.0/Newtonsoft.Json.dll": {}
                    },
                    "runtime": {
                      "lib/net6.0/Newtonsoft.Json.dll": {}
                    },
                    "build": {
                      "build/Newtonsoft.Json.targets": {}
                    }
                  },
                  "Placeholder.Pkg/1.0.0": {
                    "type": "package",
                    "dependencies": {
                      "Newtonsoft.Json": "13.0.1"
                    },
                    "compile": {
                      "lib/net8.0/_._": {}
                    }
                  }
                }
              },
              "libraries": {
                "Newtonsoft.Json/13.0.3": {
                  "type": "package",
                  "path": "newtonsoft.json/13.0.3",
                  "files": [
                    "analyzers/dotnet/cs/Newtonsoft.Json.Analyzer.dll",
                    "tools/install.ps1",
                    "content/web.config.transform",
                    "content/scripts/app.js",
                    "lib/net6.0/Newtonsoft.Json.dll"
                  ]
                },
                "Placeholder.Pkg/1.0.0": {
                  "type": "package",
                  "path": "placeholder.pkg/1.0.0",
                  "files": [ "lib/net8.0/_._" ]
                }
              },
              "projectFileDependencyGroups": {
                "net8.0": ["Placeholder.Pkg >= 1.0.0"]
              },
              "packageFolders": {},
              "project": {
                "version": "1.0.0",
                "restore": {
                  "projectName": "TestProject",
                  "projectStyle": "PackageReference",
                  "originalTargetFrameworks": ["net8.0"],
                  "frameworks": {
                    "net8.0": { "targetAlias": "net8.0" }
                  }
                },
                "frameworks": {
                  "net8.0": {
                    "targetAlias": "net8.0",
                    "dependencies": {
                      "Placeholder.Pkg": {
                        "target": "Package",
                        "version": "[1.0.0, )"
                      }
                    }
                  }
                }
              }
            }
            """;
        var lockFile = new LockFileFormat().Parse(lockFileJson, "in-memory");

        var marker = MSBuildProjectHelper.CreateFromLockFile(
            "Microsoft.NET.Sdk", lockFile, Path.GetTempPath());

        Assert.Single(marker.TargetFrameworks);
        var tf = marker.TargetFrameworks[0];
        Assert.Equal("net8.0", tf.TargetFrameworkMoniker);

        // Declared reference resolves via the graph
        var pkgRef = Assert.Single(tf.PackageReferences);
        Assert.Equal("Placeholder.Pkg", pkgRef.Include);
        Assert.Equal("1.0.0", pkgRef.RequestedVersion);
        Assert.Equal("1.0.0", pkgRef.ResolvedVersion);

        Assert.Equal(2, tf.ResolvedPackages.Count);

        var placeholder = tf.ResolvedPackages.Single(p => p.Name == "Placeholder.Pkg");
        Assert.Equal(0, placeholder.Depth); // direct
        Assert.Empty(placeholder.CompileAssemblies); // _._ placeholder stripped
        var edge = Assert.Single(placeholder.Dependencies);
        Assert.Equal("Newtonsoft.Json", edge.Name);
        Assert.Equal("13.0.3", edge.ResolvedVersion); // edge links to the RESOLVED node
        // The DECLARED range from the lock file is preserved alongside the resolved edge
        var declaredRange = Assert.Single(placeholder.DependencyRanges);
        Assert.Equal("Newtonsoft.Json", declaredRange.Key);
        Assert.Equal("[13.0.1, )", declaredRange.Value);

        var newtonsoft = tf.ResolvedPackages.Single(p => p.Name == "Newtonsoft.Json");
        Assert.Equal(1, newtonsoft.Depth); // transitive
        Assert.Contains("lib/net6.0/Newtonsoft.Json.dll", newtonsoft.CompileAssemblies);
        Assert.Contains("lib/net6.0/Newtonsoft.Json.dll", newtonsoft.RuntimeAssemblies);
        Assert.Contains("build/Newtonsoft.Json.targets", newtonsoft.BuildFiles);
        Assert.Contains("analyzers/dotnet/cs/Newtonsoft.Json.Analyzer.dll", newtonsoft.AnalyzerAssemblies);
        Assert.True(newtonsoft.HasInstallScripts);
        Assert.True(newtonsoft.HasXdtTransforms);
        Assert.True(newtonsoft.HasLegacyContentFolder);
        Assert.Empty(newtonsoft.DependencyRanges);
    }

    [Fact]
    public void ReferencedProjectsAreProjectReferencesNotPackages()
    {
        var lockFileJson = """
            {
              "version": 3,
              "targets": {
                "net8.0": {
                  "Lib/1.0.0": {
                    "type": "project",
                    "dependencies": {
                      "Newtonsoft.Json": "13.0.3"
                    }
                  },
                  "Newtonsoft.Json/13.0.3": {
                    "type": "package",
                    "compile": {
                      "lib/net6.0/Newtonsoft.Json.dll": {}
                    }
                  }
                }
              },
              "libraries": {
                "Lib/1.0.0": {
                  "type": "project",
                  "path": "../Lib/Lib.csproj",
                  "msbuildProject": "../Lib/Lib.csproj"
                },
                "Newtonsoft.Json/13.0.3": {
                  "type": "package",
                  "path": "newtonsoft.json/13.0.3",
                  "files": [ "lib/net6.0/Newtonsoft.Json.dll" ]
                }
              },
              "projectFileDependencyGroups": {
                "net8.0": []
              },
              "packageFolders": {},
              "project": {
                "version": "1.0.0",
                "restore": {
                  "projectName": "App",
                  "projectStyle": "PackageReference",
                  "originalTargetFrameworks": ["net8.0"],
                  "frameworks": {
                    "net8.0": {
                      "targetAlias": "net8.0",
                      "projectReferences": {
                        "../Lib/Lib.csproj": {
                          "projectPath": "../Lib/Lib.csproj"
                        }
                      }
                    }
                  }
                },
                "frameworks": {
                  "net8.0": {
                    "targetAlias": "net8.0",
                    "dependencies": {}
                  }
                }
              }
            }
            """;
        var lockFile = new LockFileFormat().Parse(lockFileJson, "in-memory");

        var marker = MSBuildProjectHelper.CreateFromLockFile(
            "Microsoft.NET.Sdk", lockFile, Path.GetTempPath());

        var tf = Assert.Single(marker.TargetFrameworks);

        Assert.Equal("Newtonsoft.Json", Assert.Single(tf.ResolvedPackages).Name);

        var lib = Assert.Single(tf.ProjectReferences);
        Assert.Equal("Lib", lib.Name);
        Assert.Equal("../Lib/Lib.csproj", lib.Include.Replace('\\', '/'));
        Assert.Equal(0, lib.Depth);
        Assert.Empty(lib.ProjectReferences);

        var newtonsoft = Assert.Single(lib.ResolvedPackages);
        Assert.Same(tf.ResolvedPackages[0], newtonsoft);
        // Reached only through the project reference — depth 1, not a root.
        Assert.Equal(1, newtonsoft.Depth);
    }

    [Fact]
    public void ProjectReferencesNestAndShareInstances()
    {
        var lockFileJson = """
            {
              "version": 3,
              "targets": {
                "net8.0": {
                  "Mid/1.0.0": {
                    "type": "project",
                    "dependencies": {
                      "Leaf": "1.0.0"
                    }
                  },
                  "Leaf/1.0.0": {
                    "type": "project",
                    "dependencies": {
                      "Newtonsoft.Json": "13.0.3"
                    }
                  },
                  "Newtonsoft.Json/13.0.3": {
                    "type": "package",
                    "compile": {
                      "lib/net6.0/Newtonsoft.Json.dll": {}
                    }
                  }
                }
              },
              "libraries": {
                "Mid/1.0.0": {
                  "type": "project",
                  "path": "../Mid/Mid.csproj",
                  "msbuildProject": "../Mid/Mid.csproj"
                },
                "Leaf/1.0.0": {
                  "type": "project",
                  "path": "../Leaf/Leaf.csproj",
                  "msbuildProject": "../Leaf/Leaf.csproj"
                },
                "Newtonsoft.Json/13.0.3": {
                  "type": "package",
                  "path": "newtonsoft.json/13.0.3",
                  "files": [ "lib/net6.0/Newtonsoft.Json.dll" ]
                }
              },
              "projectFileDependencyGroups": {
                "net8.0": []
              },
              "packageFolders": {},
              "project": {
                "version": "1.0.0",
                "restore": {
                  "projectName": "App",
                  "projectStyle": "PackageReference",
                  "originalTargetFrameworks": ["net8.0"],
                  "frameworks": {
                    "net8.0": {
                      "targetAlias": "net8.0",
                      "projectReferences": {
                        "../Mid/Mid.csproj": {
                          "projectPath": "../Mid/Mid.csproj"
                        }
                      }
                    }
                  }
                },
                "frameworks": {
                  "net8.0": {
                    "targetAlias": "net8.0",
                    "dependencies": {}
                  }
                }
              }
            }
            """;
        var lockFile = new LockFileFormat().Parse(lockFileJson, "in-memory");

        var marker = MSBuildProjectHelper.CreateFromLockFile(
            "Microsoft.NET.Sdk", lockFile, Path.GetTempPath());

        var tf = Assert.Single(marker.TargetFrameworks);
        Assert.Equal(2, tf.ProjectReferences.Count);

        var mid = tf.ProjectReferences.Single(p => p.Name == "Mid");
        var leaf = tf.ProjectReferences.Single(p => p.Name == "Leaf");
        Assert.Equal(0, mid.Depth);
        Assert.Equal(1, leaf.Depth);
        Assert.Same(leaf, Assert.Single(mid.ProjectReferences));
        Assert.Empty(mid.ResolvedPackages);
        Assert.Equal(2, Assert.Single(leaf.ResolvedPackages).Depth);
    }

    [Fact]
    public void VersionPropertiesSetByTheProjectAreRecorded()
    {
        var docs = new CsprojParser().ParseAll(
        [
            (
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net8.0</TargetFramework>
                    <Version>1.2.0</Version>
                  </PropertyGroup>
                </Project>
                """,
                "src/App/App.csproj"
            )
        ]);

        var properties = docs[0].Markers.FindFirst<MSBuildProject>()!.Properties;
        Assert.Equal("1.2.0", properties["Version"].Value);
        Assert.Equal("src/App/App.csproj", properties["Version"].DefinedIn);
        Assert.Equal("1.2.0", properties["PackageVersion"].Value);
        Assert.Null(properties["PackageVersion"].DefinedIn);
    }

    [Fact]
    public void VersionDerivedFromImportedVersionPrefixIsRecorded()
    {
        var docs = new CsprojParser().ParseAll(
        [
            (
                """
                <Project>
                  <PropertyGroup>
                    <VersionPrefix>2.1.0</VersionPrefix>
                  </PropertyGroup>
                </Project>
                """,
                "Directory.Build.props"
            ),
            (
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net8.0</TargetFramework>
                    <VersionSuffix>beta</VersionSuffix>
                  </PropertyGroup>
                </Project>
                """,
                "src/App/App.csproj"
            )
        ]);

        var properties = docs[1].Markers.FindFirst<MSBuildProject>()!.Properties;
        Assert.Equal("Directory.Build.props", properties["VersionPrefix"].DefinedIn);
        Assert.Equal("src/App/App.csproj", properties["VersionSuffix"].DefinedIn);
        Assert.Equal("2.1.0-beta", properties["Version"].Value);
        Assert.Null(properties["Version"].DefinedIn);
        Assert.Equal("2.1.0-beta", properties["PackageVersion"].Value);
    }

    [Fact]
    public void SdkDefaultsAreNotRecorded()
    {
        var doc = new CsprojParser().Parse(
            """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net8.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);

        Assert.Empty(doc.Markers.FindFirst<MSBuildProject>()!.Properties);
    }

    [Fact]
    public void PackageIdSetByTheProjectIsRecordedWithoutTheDefaultVersion()
    {
        var doc = new CsprojParser().Parse(
            """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net8.0</TargetFramework>
                <PackageId>Contoso.App</PackageId>
              </PropertyGroup>
            </Project>
            """);

        var property = Assert.Single(doc.Markers.FindFirst<MSBuildProject>()!.Properties);
        Assert.Equal("PackageId", property.Key);
        Assert.Equal("Contoso.App", property.Value.Value);
        Assert.Equal("project.csproj", property.Value.DefinedIn);
    }

    [Fact]
    public void IsPackableSetByTheProjectIsRecorded()
    {
        var doc = new CsprojParser().Parse(
            """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net8.0</TargetFramework>
                <IsPackable>false</IsPackable>
              </PropertyGroup>
            </Project>
            """);

        var property = Assert.Single(doc.Markers.FindFirst<MSBuildProject>()!.Properties);
        Assert.Equal("IsPackable", property.Key);
        Assert.Equal("false", property.Value.Value);
    }

    [Fact]
    public void MarkerFromRestoredLockFileRecordsVersionPropertiesRelativeToRoot()
    {
        var root = Path.Combine(Path.GetTempPath(), "openrewrite-version-" + Guid.NewGuid().ToString("N")[..8]);
        var projectDir = Path.Combine(root, "src", "App");
        Directory.CreateDirectory(projectDir);
        try
        {
            const string csproj = """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net8.0</TargetFramework>
                    <PackageVersion>3.0.0</PackageVersion>
                  </PropertyGroup>
                </Project>
                """;
            File.WriteAllText(Path.Combine(projectDir, "App.csproj"), csproj);
            var doc = new XmlParser().Parse(csproj, "src/App/App.csproj");

            var marker = MSBuildProjectHelper.CreateMarker(doc, new LockFile(), projectDir);

            Assert.Equal("3.0.0", marker.Properties["PackageVersion"].Value);
            Assert.Equal("src/App/App.csproj", marker.Properties["PackageVersion"].DefinedIn);
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    private const string NewtonsoftNuspec = """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://schemas.microsoft.com/packaging/2013/05/nuspec.xsd">
          <metadata>
            <id>Newtonsoft.Json</id>
            <version>13.0.3</version>
            <projectUrl>https://www.newtonsoft.com/json</projectUrl>
            <repository type="git" url="https://github.com/JamesNK/Newtonsoft.Json" commit="0a2e291c0d9c0c7675d445703e51750363a549ef" />
          </metadata>
        </package>
        """;

    /// <summary>A lock file resolving Newtonsoft.Json 13.0.3 and Legacy.Pkg 2.0.0 from <paramref name="packageFolder"/>.</summary>
    private static LockFile LockFileRestoredTo(string packageFolder)
    {
        var lockFileJson = $$"""
            {
              "version": 3,
              "targets": {
                "net8.0": {
                  "Newtonsoft.Json/13.0.3": { "type": "package" },
                  "Legacy.Pkg/2.0.0": { "type": "package" }
                }
              },
              "libraries": {
                "Newtonsoft.Json/13.0.3": { "type": "package", "path": "newtonsoft.json/13.0.3", "files": [] },
                "Legacy.Pkg/2.0.0": { "type": "package", "path": "legacy.pkg/2.0.0", "files": [] }
              },
              "projectFileDependencyGroups": {
                "net8.0": ["Newtonsoft.Json >= 13.0.3", "Legacy.Pkg >= 2.0.0"]
              },
              "packageFolders": {
                {{System.Text.Json.JsonSerializer.Serialize(packageFolder)}}: {}
              },
              "project": {
                "version": "1.0.0",
                "restore": {
                  "projectName": "TestProject",
                  "projectStyle": "PackageReference",
                  "originalTargetFrameworks": ["net8.0"],
                  "frameworks": {
                    "net8.0": { "targetAlias": "net8.0" }
                  }
                },
                "frameworks": {
                  "net8.0": {
                    "targetAlias": "net8.0",
                    "dependencies": {
                      "Newtonsoft.Json": { "target": "Package", "version": "[13.0.3, )" },
                      "Legacy.Pkg": { "target": "Package", "version": "[2.0.0, )" }
                    }
                  }
                }
              }
            }
            """;
        return new LockFileFormat().Parse(lockFileJson, "in-memory");
    }

    private static void WriteNuspec(string packageFolder, string id, string version, string content)
    {
        var directory = Path.Combine(packageFolder, id.ToLowerInvariant(), version);
        Directory.CreateDirectory(directory);
        File.WriteAllText(Path.Combine(directory, id.ToLowerInvariant() + ".nuspec"), content);
    }

    [Fact]
    public void ResolvedPackageRecordsTheRepositoryAndProjectUrlOfItsNuspec()
    {
        var packageFolder = Path.Combine(Path.GetTempPath(), "openrewrite-nuspec-" + Guid.NewGuid().ToString("N")[..8]);
        try
        {
            WriteNuspec(packageFolder, "Newtonsoft.Json", "13.0.3", NewtonsoftNuspec);
            // Older packages name a home page and no repository.
            WriteNuspec(packageFolder, "Legacy.Pkg", "2.0.0", """
                <?xml version="1.0"?>
                <package xmlns="http://schemas.microsoft.com/packaging/2011/08/nuspec.xsd">
                  <metadata>
                    <id>Legacy.Pkg</id>
                    <version>2.0.0</version>
                    <projectUrl>https://example.org/legacy</projectUrl>
                  </metadata>
                </package>
                """);

            var marker = MSBuildProjectHelper.CreateFromLockFile(
                "Microsoft.NET.Sdk", LockFileRestoredTo(packageFolder), Path.GetTempPath());

            var packages = Assert.Single(marker.TargetFrameworks).ResolvedPackages;
            var newtonsoft = packages.Single(p => p.Name == "Newtonsoft.Json");
            Assert.Equal("https://github.com/JamesNK/Newtonsoft.Json", newtonsoft.RepositoryUrl);
            Assert.Equal("git", newtonsoft.RepositoryType);
            Assert.Equal("0a2e291c0d9c0c7675d445703e51750363a549ef", newtonsoft.RepositoryCommit);
            Assert.Equal("https://www.newtonsoft.com/json", newtonsoft.ProjectUrl);

            var legacy = packages.Single(p => p.Name == "Legacy.Pkg");
            Assert.Null(legacy.RepositoryUrl);
            Assert.Null(legacy.RepositoryType);
            Assert.Null(legacy.RepositoryCommit);
            Assert.Equal("https://example.org/legacy", legacy.ProjectUrl);
        }
        finally
        {
            Directory.Delete(packageFolder, true);
        }
    }

    [Fact]
    public void ResolvedPackageHasNoRepositoryWhenItsNuspecIsNotOnDisk()
    {
        var packageFolder = Path.Combine(Path.GetTempPath(), "openrewrite-nuspec-" + Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(packageFolder);
        try
        {
            var marker = MSBuildProjectHelper.CreateFromLockFile(
                "Microsoft.NET.Sdk", LockFileRestoredTo(packageFolder), Path.GetTempPath());

            Assert.All(Assert.Single(marker.TargetFrameworks).ResolvedPackages, package =>
            {
                Assert.Null(package.RepositoryUrl);
                Assert.Null(package.RepositoryType);
                Assert.Null(package.RepositoryCommit);
                Assert.Null(package.ProjectUrl);
            });
        }
        finally
        {
            Directory.Delete(packageFolder, true);
        }
    }

    [Fact]
    public void NuspecIsReadOnceHoweverManyProjectsResolveThePackage()
    {
        var packageFolder = Path.Combine(Path.GetTempPath(), "openrewrite-nuspec-" + Guid.NewGuid().ToString("N")[..8]);
        try
        {
            WriteNuspec(packageFolder, "Newtonsoft.Json", "13.0.3", NewtonsoftNuspec);

            for (var project = 0; project < 3; project++)
            {
                var marker = MSBuildProjectHelper.CreateFromLockFile(
                    "Microsoft.NET.Sdk", LockFileRestoredTo(packageFolder), Path.GetTempPath());
                Assert.Equal("https://github.com/JamesNK/Newtonsoft.Json",
                    Assert.Single(marker.TargetFrameworks).ResolvedPackages.Single(p => p.Name == "Newtonsoft.Json").RepositoryUrl);
            }

            Assert.Equal(1, OpenRewrite.CSharp.NuGet.NuspecMetadata.ReadsUnder(packageFolder));
        }
        finally
        {
            Directory.Delete(packageFolder, true);
        }
    }

    [Fact]
    public void PackagingPropertiesSetByTheRepositoryAreRecorded()
    {
        var docs = new CsprojParser().ParseAll(
        [
            (
                """
                <Project>
                  <PropertyGroup>
                    <RepositoryUrl>https://github.com/contoso/app</RepositoryUrl>
                    <RepositoryType>git</RepositoryType>
                    <PackageProjectUrl>https://contoso.example/app</PackageProjectUrl>
                  </PropertyGroup>
                </Project>
                """,
                "Directory.Build.props"
            ),
            (
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net8.0</TargetFramework>
                    <IsPackable>false</IsPackable>
                  </PropertyGroup>
                </Project>
                """,
                "src/App/App.csproj"
            )
        ]);

        var properties = docs[1].Markers.FindFirst<MSBuildProject>()!.Properties;
        Assert.Equal("false", properties["IsPackable"].Value);
        Assert.Equal("src/App/App.csproj", properties["IsPackable"].DefinedIn);
        Assert.Equal("https://github.com/contoso/app", properties["RepositoryUrl"].Value);
        Assert.Equal("Directory.Build.props", properties["RepositoryUrl"].DefinedIn);
        Assert.Equal("git", properties["RepositoryType"].Value);
        Assert.Equal("https://contoso.example/app", properties["PackageProjectUrl"].Value);
        // Still only what the repository sets: no PackageId, AssemblyName or Version from the SDK.
        Assert.Equal(4, properties.Count);
    }
}
