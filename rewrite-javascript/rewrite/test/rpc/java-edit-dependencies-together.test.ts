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
import {writeFileSync} from "node:fs";
import {createServer, Server} from "node:http";
import {AddressInfo} from "node:net";
import {join} from "node:path";
import {withDir} from "tmp-promise";
import {describeJavaRpc, testJavaRpc} from "../../src/test/java-rpc.mjs";
import {AfterRecipeText, RecipeSpec} from "../../src/test";
import {
    addDependency,
    changeDependency,
    editDependenciesTogether,
    packageJson,
    PackageJsonParser,
    packageLockJson,
    removeDependency,
    upgradeDependencyVersion,
    upgradeDependencyVersions,
    upgradeTransitiveDependencyVersion
} from "../../src/javascript";
import {Recipe} from "../../src/recipe";

/** The peer dependencies of each version the test's registry publishes. */
const PUBLISHED: Record<string, Record<string, Record<string, string>>> = {
    "@angular/core": {"7.2.16": {}, "8.2.14": {}},
    "@angular/http": {"7.2.16": {"@angular/core": "7.2.16"}},
    "@angular/localize": {"8.2.14": {"@angular/core": "8.2.14"}},
    "@ngrx/store": {"7.4.0": {"@angular/core": "^7.0.0"}},
    "@fastify/cors": {"7.0.0": {fastify: "^4.0.0"}},
    fastify: {"3.29.5": {}, "4.29.1": {}},
    "fastify-cors": {"6.1.0": {fastify: "^3.0.0"}},
};

describeJavaRpc("editDependenciesTogether via RPC", () => {
    let server: Server;
    let registry: string;

    beforeAll(async () => {
        server = createServer((request, response) => {
            // `<name>` or `<name>/<version>`
            const [, name, version] = /^((?:@[^/]+\/)?[^/]+)(?:\/(.+))?$/.exec(decodeURIComponent(request.url!.slice(1)))!;
            const published = PUBLISHED[name];
            const found = published && (!version || version in published);
            response.writeHead(found ? 200 : 404, {"content-type": "application/json"});
            response.end(JSON.stringify(!found ? {} : version ? release(name, version) : {
                name,
                "dist-tags": {latest: Object.keys(published).at(-1)},
                versions: Object.fromEntries(Object.keys(published).map(v => [v, release(name, v)])),
                time: Object.fromEntries(Object.keys(published).map(v => [v, "2019-01-01T00:00:00.000Z"])),
            }));
        });
        await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
        registry = `http://127.0.0.1:${(server.address() as AddressInfo).port}/`;
    });

    afterAll(() => new Promise<void>(resolve => server.close(() => resolve())));

    function release(name: string, version: string) {
        const base = name.slice(name.lastIndexOf("/") + 1);
        return {
            name,
            version,
            peerDependencies: PUBLISHED[name][version],
            dist: {
                tarball: `${registry}${name}/-/${base}-${version}.tgz`,
                integrity: `sha512-${base.replace(/-/g, "")}${version.replace(/\./g, "")}==`,
            },
        };
    }

    const manifest = (dependencies: Record<string, string>) =>
        JSON.stringify({name: "app", version: "1.0.0", dependencies}, null, 2);

    const lock = (dependencies: Record<string, string>) => {
        // npm sorts what it locks by name, and ends the file with a newline
        const locked = Object.entries(dependencies).sort(([a], [b]) => a < b ? -1 : 1);
        return JSON.stringify({
            name: "app",
            version: "1.0.0",
            lockfileVersion: 3,
            requires: true,
            packages: {
                "": {name: "app", version: "1.0.0", dependencies: Object.fromEntries(locked)},
                ...Object.fromEntries(locked.map(([name, version]) => {
                    const {dist, peerDependencies} = release(name, version);
                    return [`node_modules/${name}`, {
                        version,
                        resolved: dist.tarball,
                        integrity: dist.integrity,
                        ...(Object.keys(peerDependencies).length ? {peerDependencies} : {}),
                    }];
                })),
            },
        }, null, 2) + "\n";
    };

    async function run(recipe: Recipe, before: Record<string, string>,
                       after: (text: (dependencies: Record<string, string>) => string) => AfterRecipeText) {
        const spec = new RecipeSpec();
        spec.recipe = recipe;
        // A prepared Java dependency recipe keeps its accumulator, so a second cycle would read the first one's scan.
        spec.cycles = 1;
        await withDir(async ({path: relativeTo}) => {
            writeFileSync(join(relativeTo, "package.json"), manifest(before));
            writeFileSync(join(relativeTo, "package-lock.json"), lock(before));
            writeFileSync(join(relativeTo, ".npmrc"), `registry=${registry}\n`);
            await spec.rewriteRun(
                {
                    ...packageJson(manifest(before), after(manifest)),
                    parser: () => new PackageJsonParser({relativeTo})
                },
                packageLockJson(lock(before), after(lock))
            );
        }, {unsafeCleanup: true});
    }

    testJavaRpc("applies an upgrade and the removal of the package blocking it", async ({javaRpc: _javaRpc}) => {
        await run(
            await editDependenciesTogether([
                await upgradeDependencyVersions({versions: {"@angular/core": "8.2.14"}}),
                await removeDependency({packageName: "@angular/http"}),
            ], {reconcileNpmPeerDependencies: true, onlyIfDeclaring: ["@angular/core"]}),
            {"@angular/core": "7.2.16", "@angular/http": "7.2.16"},
            text => text({"@angular/core": "8.2.14"})
        );
    });

    testJavaRpc("applies an addition, a rename and an upgrade", async ({javaRpc: _javaRpc}) => {
        await run(
            await editDependenciesTogether([
                await addDependency({packageName: "@angular/localize", version: "8.2.14"}),
                await upgradeDependencyVersion({packagePattern: "@angular/cor?", newVersion: "8.2.14"}),
                await changeDependency({
                    oldPackageName: "fastify-cors",
                    newPackageName: "@fastify/cors",
                    newVersion: "7.0.0"
                }),
                await upgradeDependencyVersion({packageName: "fastify", newVersion: "4.29.1"}),
            ]),
            {"@angular/core": "7.2.16", fastify: "3.29.5", "fastify-cors": "6.1.0"},
            text => text({
                "@angular/core": "8.2.14",
                "@angular/localize": "8.2.14",
                fastify: "4.29.1",
                "@fastify/cors": "7.0.0"
            })
        );
    });

    testJavaRpc("applies nothing when another package blocks the upgrade", async ({javaRpc: _javaRpc}) => {
        const before = {"@angular/core": "7.2.16", "@angular/http": "7.2.16", "@ngrx/store": "7.4.0"};
        await run(
            await editDependenciesTogether([
                await upgradeDependencyVersions({versions: {"@angular/core": "8.2.14"}}),
                await removeDependency({packageName: "@angular/http"}),
            ], {reconcileNpmPeerDependencies: true}),
            before,
            text => actual => {
                expect(actual).toContain("dependency edits were not made");
                expect(actual.replace(/\/\*~~\([\s\S]*?\)~~>\*\//g, "")).toEqual(text(before));
                return actual;
            }
        );
    });

    testJavaRpc("refuses a recipe that cannot share an edit", async ({javaRpc: _javaRpc}) => {
        await expect(run(
            await editDependenciesTogether([
                await upgradeTransitiveDependencyVersion({packageName: "fastify", newVersion: "4.29.1"}),
            ]),
            {"@angular/core": "7.2.16"},
            text => text({"@angular/core": "7.2.16"})
        )).rejects.toThrow("cannot be edited together");
    });
});
