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
import {directoryOf, directoryPrefixOf, isRecord, normalizePath, posixPath, sourcePathOf, Tree} from "../src";

describe('posixPath', () => {
    test.each([
        ['a\\b\\c.json', 'a/b/c.json'],
        ['a/b\\c.json', 'a/b/c.json'],
        ['./a\\..\\b', './a/../b'],
        ['c.json', 'c.json']
    ])('%s becomes %s', (path, expected) => {
        // when
        const posix = posixPath(path);

        // then
        expect(posix).toBe(expected);
    });
});

describe('normalizePath', () => {
    test.each([
        ['./a//b/../c/', 'a/c'],
        ['a\\b\\..\\c', 'a/c'],
        ['a/./b', 'a/b'],
        ['a/..', ''],
        ['../a/b', '../a/b'],
        ['a/../../b', '../b'],
        ['/a/b', 'a/b']
    ])('%s becomes %s', (path, expected) => {
        // when
        const normalized = normalizePath(path);

        // then
        expect(normalized).toBe(expected);
    });
});

describe('directoryOf and directoryPrefixOf', () => {
    test.each([
        ['a/b/c.json', 'a/b', 'a/b/'],
        ['a/c.json', 'a', 'a/'],
        ['c.json', '', ''],
        ['a/b/', 'a/b', 'a/b/']
    ])('%s is in %s', (path, directory, prefix) => {
        // when
        const answers = [directoryOf(path), directoryPrefixOf(path)];

        // then
        expect(answers).toEqual([directory, prefix]);
    });

    test('the prefix of a root file joins to a relative path without a special case', () => {
        // given
        const prefix = directoryPrefixOf('package.json');

        // when
        const joined = prefix + 'tsconfig.json';

        // then
        expect(joined).toBe('tsconfig.json');
        expect('tsconfig.json'.startsWith(prefix)).toBe(true);
    });

    test('a backslash is not taken for a separator', () => {
        // when
        const answers = [directoryOf('a\\b\\c.json'), directoryPrefixOf('a\\b\\c.json')];

        // then
        expect(answers).toEqual(['', '']);
    });
});

describe('sourcePathOf', () => {
    test('a Windows source path comes back in POSIX form', () => {
        // given
        const tree = {kind: 'test', id: 'x', sourcePath: 'src\\app\\main.ts'} as unknown as Tree;

        // when
        const sourcePath = sourcePathOf(tree);

        // then
        expect(sourcePath).toBe('src/app/main.ts');
    });

    test.each([
        ['no tree', undefined],
        ['a tree without a source path', {kind: 'test', id: 'x'}],
        ['a source path that is not a string', {kind: 'test', id: 'x', sourcePath: 42}]
    ])('%s has none', (_, tree) => {
        // when
        const sourcePath = sourcePathOf(tree as unknown as Tree | undefined);

        // then
        expect(sourcePath).toBeUndefined();
    });
});

describe('isRecord', () => {
    test.each([
        [{}, true],
        [{a: 1}, true],
        [[], false],
        [null, false],
        [undefined, false],
        ['text', false],
        [1, false]
    ])('%j is a record: %s', (value, expected) => {
        // when
        const answer = isRecord(value);

        // then
        expect(answer).toBe(expected);
    });
});
