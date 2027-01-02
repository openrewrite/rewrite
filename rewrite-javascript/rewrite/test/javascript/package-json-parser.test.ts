/*
 * Copyright 2025 the original author or authors.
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
import {
    findNodeResolutionResult,
    npm,
    Npmrc,
    NpmrcScope,
    packageJson,
    PackageJsonParser,
    PackageManager,
    packageLockJson,
    readNpmrcConfigs,
    typescript
} from "../../src/javascript";
import {Json} from "../../src/json";
import {RecipeSpec} from "../../src/test";
import {withDir} from "tmp-promise";
import * as fs from "fs";
import * as path from "path";

describe("PackageJsonParser", () => {

    test("npm workspace dependencies resolve from their owning member", async () => {
        await withDir(async (repo) => {
            const write = (file: string, value: object) => {
                fs.mkdirSync(path.dirname(path.join(repo.path, file)), {recursive: true});
                fs.writeFileSync(path.join(repo.path, file), JSON.stringify(value));
            };
            write("package.json", {name: "root", workspaces: ["packages/*"]});
            write("packages/appium/package.json", {name: "appium", dependencies: {semver: "7.8.6"}});
            write("package-lock.json", {lockfileVersion: 3, packages: {
                "": {name: "root"},
                "packages/appium": {name: "appium", version: "1.0.0", dependencies: {semver: "7.8.6"}},
                "node_modules/appium": {resolved: "packages/appium", link: true},
                "node_modules/semver": {version: "7.8.5"},
                "packages/appium/node_modules/semver": {version: "7.8.6"}
            }});
            const parser = new PackageJsonParser({relativeTo: repo.path});
            for await (const result of parser.parse(path.join(repo.path, "packages/appium/package.json"))) {
                const marker = findNodeResolutionResult(result as Json.Document)!;
                expect(marker.dependencies[0].resolved?.version).toBe("7.8.6");
            }
        }, {unsafeCleanup: true});
    });

    test("members of a workspace share the packages of its lock file", async () => {
        await withDir(async (repo) => {
            const write = (file: string, value: object) => {
                fs.mkdirSync(path.dirname(path.join(repo.path, file)), {recursive: true});
                fs.writeFileSync(path.join(repo.path, file), JSON.stringify(value));
            };
            const lock = (hoisted: string) => ({lockfileVersion: 3, packages: {
                "node_modules/semver": {version: hoisted},
                "packages/b/node_modules/semver": {version: "7.8.6"}
            }});
            write("package.json", {name: "root", workspaces: ["packages/*"]});
            write("packages/a/package.json", {name: "a", dependencies: {semver: "*"}});
            write("packages/b/package.json", {name: "b", dependencies: {semver: "*"}});
            write("package-lock.json", lock("7.8.4"));
            const parser = new PackageJsonParser({relativeTo: repo.path});
            const parse = async () => {
                const markers = [];
                for await (const doc of parser.parse(
                    path.join(repo.path, "packages/a/package.json"), path.join(repo.path, "packages/b/package.json"))) {
                    markers.push(findNodeResolutionResult(doc as Json.Document)!);
                }
                return markers;
            };

            const [a, b] = await parse();
            expect(a.resolvedDependencies).toHaveLength(2);
            a.resolvedDependencies.forEach((resolved, i) => expect(b.resolvedDependencies[i]).toBe(resolved));
            expect([a, b].map(m => m.dependencies[0].resolved?.version)).toEqual(["7.8.4", "7.8.6"]);

            write("package-lock.json", lock("7.8.5"));
            expect((await parse()).map(m => m.dependencies[0].resolved?.version)).toEqual(["7.8.5", "7.8.6"]);
        }, {unsafeCleanup: true});
    });

    test.each(["app", "nested/app"])("independent lock root %s is separate from marker path", async (project) => {
        await withDir(async (repo) => {
            const write = (file: string, value: object) => {
                fs.mkdirSync(path.dirname(path.join(repo.path, file)), {recursive: true});
                fs.writeFileSync(path.join(repo.path, file), JSON.stringify(value));
            };
            write("package.json", {name: "outer"});
            write("package-lock.json", {lockfileVersion: 3, packages: {"node_modules/semver": {version: "6.0.0"}}});
            write(`${project}/package.json`, {name: "independent", dependencies: {semver: "*"}});
            write(`${project}/package-lock.json`, {lockfileVersion: 3, packages: {
                "node_modules/semver": {version: "7.8.5"},
                // This is a different nested directory inside the independent project.
                [`${project}/node_modules/semver`]: {version: "7.8.6"}
            }});
            const parser = new PackageJsonParser({relativeTo: repo.path});
            const docs: Json.Document[] = [];
            for await (const result of parser.parse(path.join(repo.path, `${project}/package.json`))) {
                docs.push(result as Json.Document);
            }
            expect(docs).toHaveLength(1);
            const marker = findNodeResolutionResult(docs[0])!;
            expect(marker.path).toBe(`${project}/package.json`);
            expect(marker.dependencies[0].resolved?.version).toBe("7.8.5");
        }, {unsafeCleanup: true});
    });

    test("npm nearest workspace ancestor, scoped dependencies and links retain target context", async () => {
        await withDir(async (repo) => {
            const write = (file: string, value: object) => {
                fs.mkdirSync(path.dirname(path.join(repo.path, file)), {recursive: true});
                fs.writeFileSync(path.join(repo.path, file), JSON.stringify(value));
            };
            write("package.json", {name: "root", workspaces: ["packages/**"], dependencies: {"@local/member": "*"}});
            write("packages/group/member/package.json", {name: "@local/member", version: "1.0.0",
                dependencies: {"@scope/dep": "*", child: "*"}, devDependencies: {"@scope/dep": "*"},
                peerDependencies: {"@scope/dep": "*"}, optionalDependencies: {"@scope/dep": "*"},
                bundledDependencies: ["@scope/dep"]});
            write("package-lock.json", {lockfileVersion: 3, packages: {
                "node_modules/@scope/dep": {version: "1.0.0"},
                "packages/group/node_modules/@scope/dep": {version: "2.0.0"},
                "packages/group/member": {version: "1.0.0",
                    dependencies: {"@scope/dep": "*", child: "*"}},
                "node_modules/@local/member": {link: true, resolved: "packages/group/member"},
                "packages/group/member/node_modules/child": {version: "1.0.0", dependencies: {"@scope/dep": "*", "@local/member": "*"}},
                "packages/group/member/node_modules/child/node_modules/@scope/dep": {version: "3.0.0"}
            }});
            const parser = new PackageJsonParser({relativeTo: repo.path});
            const docs: Json.Document[] = [];
            for await (const result of parser.parse(path.join(repo.path, "package.json"),
                path.join(repo.path, "packages/group/member/package.json"))) {
                docs.push(result as Json.Document);
            }
            expect(docs).toHaveLength(2);
            const root = findNodeResolutionResult(docs[0])!;
            const member = findNodeResolutionResult(docs[1])!;
            expect(root.dependencies[0].resolved?.name).toBe("@local/member");
            expect(root.dependencies[0].resolved?.dependencies?.find(d => d.name === "@scope/dep")?.resolved?.version).toBe("2.0.0");
            for (const deps of [member.dependencies, member.devDependencies, member.peerDependencies,
                member.optionalDependencies, member.bundledDependencies]) {
                expect(deps.find(d => d.name === "@scope/dep")?.resolved?.version).toBe("2.0.0");
            }
            const child = member.dependencies.find(d => d.name === "child")!.resolved!;
            expect(child.dependencies?.find(d => d.name === "@scope/dep")?.resolved?.version).toBe("3.0.0");
            expect(child.dependencies?.find(d => d.name === "@local/member")?.resolved?.name).toBe("@local/member");
        }, {unsafeCleanup: true});
    });

    test("should parse package.json and create NodeResolutionResult marker", async () => {
        const spec = new RecipeSpec();
        await withDir(async (repo) => {
            await spec.rewriteRun(
                npm(
                    repo.path,
                    typescript(`const x = 1;`),
                    {
                        ...packageJson(`
                        {
                            "name": "test-project",
                            "version": "1.0.0",
                            "description": "A test project",
                            "dependencies": {
                                "lodash": "^4.17.21"
                            },
                            "devDependencies": {
                                "typescript": "^5.0.0"
                            }
                        }
                    `), afterRecipe: async (doc: Json.Document) => {
                            const marker = findNodeResolutionResult(doc);
                            expect(marker).toBeDefined();
                            expect(marker!.name).toBe("test-project");
                            expect(marker!.version).toBe("1.0.0");
                            expect(marker!.description).toBe("A test project");

                            // Check dependencies
                            expect(marker!.dependencies).toHaveLength(1);
                            expect(marker!.dependencies[0].name).toBe("lodash");
                            expect(marker!.devDependencies).toHaveLength(1);
                            expect(marker!.devDependencies[0].name).toBe("typescript");
                        }
                    }
                )
            );
        }, {unsafeCleanup: true});
    });

    test("should read package-lock.json for resolved dependencies", async () => {
        const spec = new RecipeSpec();
        await withDir(async (repo) => {
            await spec.rewriteRun(
                npm(
                    repo.path,
                    typescript(`const x = 1;`),
                    {
                        ...packageJson(`
                        {
                            "name": "test-project",
                            "version": "1.0.0",
                            "dependencies": {
                                "lodash": "^4.17.0"
                            }
                        }
                    `), afterRecipe: async (doc: Json.Document) => {
                            const marker = findNodeResolutionResult(doc);
                            expect(marker).toBeDefined();
                            expect(marker!.resolvedDependencies.length).toBeGreaterThan(0);

                            // Check resolved dependency using the resolved property
                            const lodashDep = marker!.dependencies.find(d => d.name === "lodash");
                            expect(lodashDep?.resolved).toBeDefined();
                            expect(lodashDep!.resolved!.version).toBe("4.17.21");
                            expect(lodashDep!.resolved!.license).toBe("MIT");
                        }
                    },
                    packageLockJson(`
                        {
                            "name": "test-project",
                            "version": "1.0.0",
                            "lockfileVersion": 3,
                            "packages": {
                                "": {
                                    "name": "test-project",
                                    "version": "1.0.0",
                                    "dependencies": {
                                        "lodash": "^4.17.0"
                                    }
                                },
                                "node_modules/lodash": {
                                    "version": "4.17.21",
                                    "resolved": "https://registry.npmjs.org/lodash/-/lodash-4.17.21.tgz",
                                    "license": "MIT"
                                }
                            }
                        }
                    `)
                )
            );
        }, {unsafeCleanup: true});
    });

    test("should skip dependency resolution when option is set", async () => {
        // This test uses PackageJsonParser directly to test the skipDependencyResolution option
        await withDir(async (dir) => {
            // Write package.json
            const packageJsonContent = {
                name: "test-project",
                version: "1.0.0",
                dependencies: {
                    "lodash": "^4.17.0"
                }
            };
            fs.writeFileSync(
                path.join(dir.path, 'package.json'),
                JSON.stringify(packageJsonContent, null, 2)
            );

            // Write package-lock.json
            const packageLock = {
                name: "test-project",
                version: "1.0.0",
                lockfileVersion: 3,
                packages: {
                    "": {
                        name: "test-project",
                        version: "1.0.0",
                        dependencies: {
                            "lodash": "^4.17.0"
                        }
                    },
                    "node_modules/lodash": {
                        version: "4.17.21",
                        license: "MIT"
                    }
                }
            };
            fs.writeFileSync(
                path.join(dir.path, 'package-lock.json'),
                JSON.stringify(packageLock, null, 2)
            );

            // Parse with skipDependencyResolution
            const parser = new PackageJsonParser({
                relativeTo: dir.path,
                skipDependencyResolution: true
            });
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(dir.path, 'package.json'))) {
                results.push(result as Json.Document);
            }

            expect(results).toHaveLength(1);
            const marker = findNodeResolutionResult(results[0]);
            expect(marker).toBeDefined();
            // Should not have resolved dependencies since we skipped resolution
            expect(marker!.resolvedDependencies).toHaveLength(0);
        }, {unsafeCleanup: true});
    });

    test("should accept only package.json files", () => {
        const parser = new PackageJsonParser();

        expect(parser.accept("package.json")).toBe(true);
        expect(parser.accept("/some/path/package.json")).toBe(true);
        expect(parser.accept(path.normalize("/some/path/package.json"))).toBe(true);
        expect(parser.accept("package-lock.json")).toBe(false);
        expect(parser.accept("tsconfig.json")).toBe(false);
        expect(parser.accept("index.ts")).toBe(false);
    });

    test("should work without lock file", async () => {
        // This test specifically checks behavior when no lock file exists
        // Using PackageJsonParser directly to avoid npm() creating a workspace with lock file
        await withDir(async (dir) => {
            // Write only package.json (no lock file)
            const packageJsonContent = {
                name: "test-project",
                version: "1.0.0",
                dependencies: {
                    "react": "^18.2.0"
                }
            };
            fs.writeFileSync(
                path.join(dir.path, 'package.json'),
                JSON.stringify(packageJsonContent, null, 2)
            );

            // Parse
            const parser = new PackageJsonParser({relativeTo: dir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(dir.path, 'package.json'))) {
                results.push(result as Json.Document);
            }

            expect(results).toHaveLength(1);
            const marker = findNodeResolutionResult(results[0]);
            expect(marker).toBeDefined();
            expect(marker!.name).toBe("test-project");
            expect(marker!.dependencies).toHaveLength(1);
            expect(marker!.dependencies[0].name).toBe("react");
            // No lock file = no resolved dependencies
            expect(marker!.resolvedDependencies).toHaveLength(0);
        }, {unsafeCleanup: true});
    });

    test("should parse from text input", async () => {
        const packageJsonText = JSON.stringify({
            name: "inline-project",
            version: "2.0.0",
            dependencies: {
                "express": "^4.18.0"
            }
        }, null, 2);

        const parser = new PackageJsonParser();
        const results: Json.Document[] = [];
        for await (const result of parser.parse({text: packageJsonText, sourcePath: "package.json"})) {
            results.push(result as Json.Document);
        }

        expect(results).toHaveLength(1);
        const marker = findNodeResolutionResult(results[0]);
        expect(marker).toBeDefined();
        expect(marker!.name).toBe("inline-project");
        expect(marker!.version).toBe("2.0.0");
    });

    test("should handle all dependency scopes", async () => {
        const spec = new RecipeSpec();
        await withDir(async (repo) => {
            await spec.rewriteRun(
                npm(
                    repo.path,
                    typescript(`const x = 1;`),
                    {
                        ...packageJson(`
                        {
                            "name": "full-deps-project",
                            "version": "1.0.0",
                            "dependencies": {"react": "^18.2.0"},
                            "devDependencies": {"jest": "^29.0.0"},
                            "peerDependencies": {"react-dom": "^18.2.0"},
                            "optionalDependencies": {"fsevents": "^2.3.0"},
                            "bundledDependencies": ["bundled-pkg"]
                        }
                    `), afterRecipe: async (doc: Json.Document) => {
                            const marker = findNodeResolutionResult(doc);
                            expect(marker).toBeDefined();
                            expect(marker!.dependencies).toHaveLength(1);
                            expect(marker!.devDependencies).toHaveLength(1);
                            expect(marker!.peerDependencies).toHaveLength(1);
                            expect(marker!.optionalDependencies).toHaveLength(1);
                            expect(marker!.bundledDependencies).toHaveLength(1);
                        }
                    }
                )
            );
        }, {unsafeCleanup: true});
    });

    test("should read project .npmrc configuration", async () => {
        await withDir(async (dir) => {
            // Write package.json
            const packageJsonContent = {
                name: "test-project",
                version: "1.0.0"
            };
            fs.writeFileSync(
                path.join(dir.path, 'package.json'),
                JSON.stringify(packageJsonContent, null, 2)
            );

            // Write project .npmrc
            fs.writeFileSync(
                path.join(dir.path, '.npmrc'),
                `# Project npm config
registry=https://registry.example.com/
@myorg:registry=https://myorg.registry.com/
save-exact=true
`
            );

            // Parse
            const parser = new PackageJsonParser({relativeTo: dir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(dir.path, 'package.json'))) {
                results.push(result as Json.Document);
            }

            expect(results).toHaveLength(1);
            const marker = findNodeResolutionResult(results[0]);
            expect(marker).toBeDefined();

            // Should have npmrcConfigs with at least the project config
            expect(marker!.npmrcConfigs).toBeDefined();
            const projectConfig = marker!.npmrcConfigs!.find(c => c.scope === NpmrcScope.Project);
            expect(projectConfig).toBeDefined();
            expect(projectConfig!.properties['registry']).toBe('https://registry.example.com/');
            expect(projectConfig!.properties['@myorg:registry']).toBe('https://myorg.registry.com/');
            expect(projectConfig!.properties['save-exact']).toBe('true');
        }, {unsafeCleanup: true});
    });

    test("should parse .npmrc with comments and empty lines", async () => {
        await withDir(async (dir) => {
            // Write package.json
            fs.writeFileSync(
                path.join(dir.path, 'package.json'),
                JSON.stringify({name: "test", version: "1.0.0"}, null, 2)
            );

            // Write .npmrc with various formats
            fs.writeFileSync(
                path.join(dir.path, '.npmrc'),
                `# This is a comment
; This is also a comment

registry=https://example.com/
  key-with-spaces = value-with-spaces
empty-value=
//registry.npmjs.org/:_authToken=\${NPM_TOKEN}
`
            );

            // Parse
            const parser = new PackageJsonParser({relativeTo: dir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(dir.path, 'package.json'))) {
                results.push(result as Json.Document);
            }

            const marker = findNodeResolutionResult(results[0]);
            expect(marker).toBeDefined();

            const projectConfig = marker!.npmrcConfigs!.find(c => c.scope === NpmrcScope.Project);
            expect(projectConfig).toBeDefined();
            expect(projectConfig!.properties['registry']).toBe('https://example.com/');
            expect(projectConfig!.properties['key-with-spaces']).toBe('value-with-spaces');
            expect(projectConfig!.properties['empty-value']).toBe('');
            expect(projectConfig!.properties['//registry.npmjs.org/:_authToken']).toBe('${NPM_TOKEN}');
        }, {unsafeCleanup: true});
    });

    test("readNpmrcConfigs should read from project directory", async () => {
        await withDir(async (dir) => {
            // Write .npmrc
            fs.writeFileSync(
                path.join(dir.path, '.npmrc'),
                'registry=https://test.registry.com/'
            );

            const configs = await readNpmrcConfigs(dir.path);
            const projectConfig = configs.find((c: Npmrc) => c.scope === NpmrcScope.Project);
            expect(projectConfig).toBeDefined();
            expect(projectConfig!.properties['registry']).toBe('https://test.registry.com/');
        }, {unsafeCleanup: true});
    });

    test("should correctly parse pnpm .pnpm directory with peer dependency context", async () => {
        // Tests that pnpm directory names with peer dependency context (e.g., name@version_peer@version)
        // are correctly parsed by stripping the peer dependency suffix
        await withDir(async (dir) => {
            // Write package.json
            const packageJsonContent = {
                name: "pnpm-project",
                version: "1.0.0",
                dependencies: {
                    "@babel/helper-module-transforms": "^7.28.3"
                }
            };
            fs.writeFileSync(
                path.join(dir.path, 'package.json'),
                JSON.stringify(packageJsonContent, null, 2)
            );

            // Create pnpm-style node_modules structure
            // pnpm stores packages in node_modules/.pnpm/<name>@<version>_<peer-context>/node_modules/<name>/
            const pnpmDir = path.join(dir.path, 'node_modules', '.pnpm');
            fs.mkdirSync(pnpmDir, {recursive: true});

            // Create directory with peer dependency context
            const pkgWithPeerDeps = '@babel+helper-module-transforms@7.28.3_@babel+core@7.28.5';
            const pkgInternalDir = path.join(pnpmDir, pkgWithPeerDeps, 'node_modules', '@babel', 'helper-module-transforms');
            fs.mkdirSync(pkgInternalDir, {recursive: true});
            fs.writeFileSync(
                path.join(pkgInternalDir, 'package.json'),
                JSON.stringify({
                    name: "@babel/helper-module-transforms",
                    version: "7.28.3",
                    license: "MIT"
                }, null, 2)
            );

            // Also create a simple package without peer context
            const simplePkg = 'lodash@4.17.21';
            const simplePkgDir = path.join(pnpmDir, simplePkg, 'node_modules', 'lodash');
            fs.mkdirSync(simplePkgDir, {recursive: true});
            fs.writeFileSync(
                path.join(simplePkgDir, 'package.json'),
                JSON.stringify({
                    name: "lodash",
                    version: "4.17.21",
                    license: "MIT"
                }, null, 2)
            );

            // Write pnpm-lock.yaml (empty but valid)
            fs.writeFileSync(
                path.join(dir.path, 'pnpm-lock.yaml'),
                'lockfileVersion: 9.0\n'
            );

            // Parse
            const parser = new PackageJsonParser({relativeTo: dir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(dir.path, 'package.json'))) {
                results.push(result as Json.Document);
            }

            expect(results).toHaveLength(1);
            const marker = findNodeResolutionResult(results[0]);
            expect(marker).toBeDefined();
            expect(marker!.resolvedDependencies.length).toBeGreaterThanOrEqual(2);

            // Check that the package with peer deps was parsed correctly
            const babelTransforms = marker!.resolvedDependencies.find(
                r => r.name === "@babel/helper-module-transforms"
            );
            expect(babelTransforms).toBeDefined();
            expect(babelTransforms!.version).toBe("7.28.3");  // Should be 7.28.3, not 7.28.5

            // Check simple package too
            const lodash = marker!.resolvedDependencies.find(r => r.name === "lodash");
            expect(lodash).toBeDefined();
            expect(lodash!.version).toBe("4.17.21");
        }, {unsafeCleanup: true});
    });

    test("pnpm packages whose names contain an underscore are read from the .pnpm directory", async () => {
        await withDir(async (dir) => {
            fs.writeFileSync(path.join(dir.path, 'package.json'), JSON.stringify({
                name: "pnpm-project",
                version: "1.0.0",
                dependencies: {
                    "string_decoder": "^1.1.1",
                    "@types/babel__core": "^7.20.5"
                }
            }, null, 2));
            const pnpmDir = path.join(dir.path, 'node_modules', '.pnpm');
            const installed: [string, string, string][] = [
                ['string_decoder@1.1.1', 'string_decoder', '1.1.1'],
                ['@types+babel__core@7.20.5', '@types/babel__core', '7.20.5'],
                ['lodash._reinterpolate@3.0.0_lodash@4.17.21', 'lodash._reinterpolate', '3.0.0']
            ];
            for (const [dirName, name, version] of installed) {
                const pkgDir = path.join(pnpmDir, dirName, 'node_modules', ...name.split('/'));
                fs.mkdirSync(pkgDir, {recursive: true});
                fs.writeFileSync(path.join(pkgDir, 'package.json'), JSON.stringify({name, version}, null, 2));
            }
            fs.writeFileSync(path.join(dir.path, 'pnpm-lock.yaml'), 'lockfileVersion: 9.0\n');

            const parser = new PackageJsonParser({relativeTo: dir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(dir.path, 'package.json'))) {
                results.push(result as Json.Document);
            }

            const marker = findNodeResolutionResult(results[0]);
            expect(marker!.resolvedDependencies.map(r => `${r.name}@${r.version}`).sort()).toEqual([
                "@types/babel__core@7.20.5",
                "lodash._reinterpolate@3.0.0",
                "string_decoder@1.1.1"
            ]);
        }, {unsafeCleanup: true});
    });

    test("should find lock file in subdirectory when relativeTo is parent directory", async () => {
        // This tests the scenario where relativeTo is the Git root but package.json
        // and its lock file are in a subdirectory (e.g., a workspace member)
        await withDir(async (rootDir) => {
            // Create a subdirectory structure: rootDir/subproject/
            const subprojectDir = path.join(rootDir.path, 'subproject');
            fs.mkdirSync(subprojectDir);
            const subprojectPackageJson = path.join(subprojectDir, 'package.json');

            // Write package.json in subdirectory
            const packageJsonContent = {
                name: "subproject",
                version: "1.0.0",
                dependencies: {
                    "lodash": "^4.17.0"
                }
            };
            fs.writeFileSync(
                subprojectPackageJson,
                JSON.stringify(packageJsonContent, null, 2)
            );

            // Write package-lock.json in subdirectory (not at root)
            const packageLock = {
                name: "subproject",
                version: "1.0.0",
                lockfileVersion: 3,
                packages: {
                    "": {
                        name: "subproject",
                        version: "1.0.0",
                        dependencies: {
                            "lodash": "^4.17.0"
                        }
                    },
                    "node_modules/lodash": {
                        version: "4.17.21",
                        license: "MIT"
                    }
                }
            };
            fs.writeFileSync(
                path.join(subprojectDir, 'package-lock.json'),
                JSON.stringify(packageLock, null, 2)
            );

            // Parse with relativeTo set to root directory (simulating Git root)
            const parser = new PackageJsonParser({relativeTo: rootDir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(subprojectPackageJson)) {
                results.push(result as Json.Document);
            }

            expect(results).toHaveLength(1);
            const marker = findNodeResolutionResult(results[0]);
            expect(marker).toBeDefined();
            expect(marker!.name).toBe("subproject");
            // Path should be relative to relativeTo
            expect(marker!.path).toBe(path.normalize("subproject/package.json"));
            // Should have found the lock file in the subdirectory
            expect(marker!.resolvedDependencies.length).toBeGreaterThan(0);
            // Check that dependency is resolved
            const lodashDep = marker!.dependencies.find(d => d.name === "lodash");
            expect(lodashDep?.resolved).toBeDefined();
            expect(lodashDep!.resolved!.version).toBe("4.17.21");
        }, {unsafeCleanup: true});
    });

    test("a workspace listed by its path is a member, as one a glob matches is", async () => {
        await withDir(async (rootDir) => {
            const write = (rel: string, content: object) => {
                fs.mkdirSync(path.join(rootDir.path, path.dirname(rel)), {recursive: true});
                fs.writeFileSync(path.join(rootDir.path, rel), JSON.stringify(content));
            };
            write("package.json", {name: "root", workspaces: ["packages/ui", "apps/*", "apps/web"]});
            write("packages/ui/package.json", {name: "ui"});
            write("packages/ui/src/package.json", {name: "not-a-member"});
            write("apps/web/package.json", {name: "web"});

            const parser = new PackageJsonParser({relativeTo: rootDir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(rootDir.path, "package.json"))) {
                results.push(result as Json.Document);
            }

            const marker = findNodeResolutionResult(results[0]);
            expect([...marker!.workspacePackagePaths!].sort()).toEqual([
                path.normalize("apps/web/package.json"),
                path.normalize("packages/ui/package.json")
            ]);
        }, {unsafeCleanup: true});
    });

    test("a workspace member with installed node_modules takes its workspace's package manager", async () => {
        await withDir(async (rootDir) => {
            const write = (rel: string, content: object | string) => {
                fs.mkdirSync(path.join(rootDir.path, path.dirname(rel)), {recursive: true});
                fs.writeFileSync(path.join(rootDir.path, rel),
                    typeof content === "string" ? content : JSON.stringify(content));
            };
            write("package.json", {name: "root", private: true, workspaces: ["packages/*"]});
            write("yarn.lock", "# THIS IS AN AUTOGENERATED FILE. DO NOT EDIT THIS FILE DIRECTLY.\n" +
                "# yarn lockfile v1\n\n\nms@2.1.3:\n  version \"2.1.3\"\n" +
                "  resolved \"https://registry.yarnpkg.com/ms/-/ms-2.1.3.tgz#574c8138ce1d2b5861f0b44579dbadd60c6615b2\"\n");
            write("packages/core/package.json", {name: "core", version: "1.0.0", dependencies: {ms: "2.1.3"}});
            // what an install leaves beside a member, which has no lock of its own
            write("packages/core/node_modules/ms/package.json", {name: "ms", version: "2.1.3"});
            write("packages/bare/package.json", {name: "bare", version: "1.0.0"});

            const parser = new PackageJsonParser({relativeTo: rootDir.path});
            const markers = [];
            for await (const result of parser.parse(
                path.join(rootDir.path, "packages/core/package.json"),
                path.join(rootDir.path, "packages/bare/package.json"))) {
                markers.push(findNodeResolutionResult(result as Json.Document));
            }

            expect(markers.map(marker => marker!.packageManager))
                .toEqual([PackageManager.YarnClassic, PackageManager.YarnClassic]);
        }, {unsafeCleanup: true});
    });

    test("node_modules without a lock file anywhere above are npm's", async () => {
        await withDir(async (rootDir) => {
            const write = (rel: string, content: object) => {
                fs.mkdirSync(path.join(rootDir.path, path.dirname(rel)), {recursive: true});
                fs.writeFileSync(path.join(rootDir.path, rel), JSON.stringify(content));
            };
            write("app/package.json", {name: "app", version: "1.0.0", dependencies: {ms: "2.1.3"}});
            write("app/node_modules/ms/package.json", {name: "ms", version: "2.1.3"});

            const parser = new PackageJsonParser({relativeTo: rootDir.path});
            const results: Json.Document[] = [];
            for await (const result of parser.parse(path.join(rootDir.path, "app/package.json"))) {
                results.push(result as Json.Document);
            }

            const marker = findNodeResolutionResult(results[0]);
            expect(marker!.packageManager).toBe(PackageManager.Npm);
            expect(marker!.dependencies.find(d => d.name === "ms")?.resolved?.version).toBe("2.1.3");
        }, {unsafeCleanup: true});
    });

});
