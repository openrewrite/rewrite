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
import {declaredRange, inNodeModules, isPackageJson} from "../../src/javascript";

describe('isPackageJson', () => {
    test.each([
        ['package.json', true],
        ['a/b/package.json', true],
        ['a\\b\\package.json', true],
        ['my_node_modules/package.json', true],
        ['node_modules/x/package.json', false],
        ['a/node_modules/x/package.json', false],
        ['a\\node_modules\\x\\package.json', false],
        ['apackage.json', false],
        ['package.json5', false],
        ['a/package.json/index.js', false]
    ])('%s: %s', (path, expected) => {
        // when
        const answer = isPackageJson(path);

        // then
        expect(answer).toBe(expected);
    });
});

describe('inNodeModules', () => {
    test.each([
        ['node_modules/x/index.js', true],
        ['a/node_modules/x/index.js', true],
        ['a\\node_modules\\x\\index.js', true],
        ['node_modules', true],
        ['a/node_modules', true],
        ['my_node_modules/x/index.js', false],
        ['node_modules_cache/x/index.js', false],
        ['a/b/index.js', false],
        ['', false]
    ])('%s: %s', (path, expected) => {
        // when
        const answer = inNodeModules(path);

        // then
        expect(answer).toBe(expected);
    });
});

describe('declaredRange', () => {
    const manifest = {
        dependencies: {react: '^18.2.0'},
        devDependencies: {react: '^17.0.0', vitest: '^1.0.0'},
        peerDependencies: {express: '^4.18.0', odd: 4},
        optionalDependencies: {fsevents: '^2.3.0'}
    };

    test('the first scope that declares the package wins', () => {
        // when
        const range = declaredRange(manifest, 'react');

        // then
        expect(range).toBe('^18.2.0');
    });

    test.each([
        ['vitest', '^1.0.0'],
        ['express', '^4.18.0'],
        ['fsevents', '^2.3.0']
    ])('every scope is checked by default: %s', (name, expected) => {
        // when
        const range = declaredRange(manifest, name);

        // then
        expect(range).toBe(expected);
    });

    test('only the given scopes are checked, in the given order', () => {
        // when
        const ranges = [
            declaredRange(manifest, 'react', ['devDependencies', 'dependencies']),
            declaredRange(manifest, 'express', ['dependencies', 'devDependencies', 'optionalDependencies'])
        ];

        // then
        expect(ranges).toEqual(['^17.0.0', undefined]);
    });

    test.each([
        ['a missing entry', manifest, 'lodash'],
        ['a non-string value', manifest, 'odd'],
        ['a scope that is not an object', {dependencies: ['react']}, 'react'],
        ['a manifest that is not an object', 'package.json', 'react'],
        ['a null manifest', null, 'react'],
        ['an array manifest', [manifest], 'react']
    ])('%s declares none', (_, value, name) => {
        // when
        const range = declaredRange(value, name);

        // then
        expect(range).toBeUndefined();
    });
});
