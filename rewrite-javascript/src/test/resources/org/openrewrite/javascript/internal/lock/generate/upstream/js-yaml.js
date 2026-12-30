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
// js-yaml 3.13.1, 3.14.1 and @zkochan/js-yaml 0.0.11 (js-yaml 4.1.0's tests, JS_YAML_ENTRY its index.js) for
// upstream-calls.js: load, safeLoad, loadAll, dump; a schema by name, a Date by its time, bytes as hex. Of js-yaml
// 4.3.2 and 5.5.0, from their npm packages (JS_YAML_ENTRY the package's main), only the documents below: the rest the
// two read as the fork, 5.5.0 under the schema pnpm's yamlLoad.ts gives it.
const SCHEMAS = ['FAILSAFE_SCHEMA', 'JSON_SCHEMA', 'CORE_SCHEMA', 'DEFAULT_SAFE_SCHEMA', 'DEFAULT_FULL_SCHEMA',
  'DEFAULT_SCHEMA']
let real
const v3 = process.argv[4].startsWith('3.')
const v5 = process.argv[4].startsWith('5.')
const upstream = v5 || process.argv[4] === '4.3.2'

// where 3.13.1, 3.14.1 and 4.1.0's loader differ: 3.x as yarn and Berry ask it (FAILSAFE_SCHEMA, with and without
// json), the fork as pnpm does
const DIFFERENCES = ['a: 1\0b', '!<?> [a]', 'a: &hasOwnProperty x\nb: *hasOwnProperty', 'a:\n\t- b', '[a, , b]',
  '__proto__: x\nb: y', 'a: &__proto__ x\nb: *__proto__', 'a: {x: 1} b: 2', '!<tag:yaml.org,2002:%73tr> a',
  '%TAG !e! tag:yaml.org,2002:%73\n---\n!e!tr a', 'a: 1\na: 2', '{a: 1, a: 2}', 'key: [a, b]', '', '# comment',
  'a\n---\nb', 'a: !!str 1', 'a: !!int 1', 'a: 1\nb: true\nc: null\nd: 2001-12-14', '<<: {a: 1}\nb: 2',
  '? a\n: b\n? c', 'a: |\n  x\n\n  y\n', '"\\x41\\u00e9"', "'it''s'", '[a, {b: c}]: d']

// where 4.3.2's and 5.5.0's load differ from the fork's, and documents near those
const scalars = ['1_000', '0b1_1', '0x1_f', '1_0.5', '.5_0', '1_', '_1', '1e999', '-1e999', '0x' + 'f'.repeat(300),
  '9'.repeat(400), '+.5', '-.5', '+.5e3', '.5', '1.', '1e3', '-0x1f', '+0o7', '0b11', '-0b1', '0o7', '0x1f', '010', '+1',
  '.inf', '-.INF', '.nan', '+.nan', '2024-01-02', '2024-01-02T03:04:05Z', '1:30', '~', 'True', '1.0.0', '9.0']
const UPSTREAM_DIFFERENCES = [...scalars.map(s => 'a: ' + s), ...['1_000', '2024_01', '1e999', '0b11']
  .concat(v5 ? '2024-01-02' : []).map(s => s + ': a'), 'a: !!int 1_0', 'a: !!float 1_0.5', 'a: !!int 0b11', 'a: !!float 1', 'a: !!int "7"',
'a: !!timestamp 2024-01-02', 'a: !!binary aGk=', 'a: !!set {b}', 'a: !!omap [b: 1]', 'a: !!pairs [b: 1]', 'a: !x 1',
'? [a]\n: b', '? {a: 1}\n: b', '[a]: b', '{[a]: b}', '[[a]: b]', 'a: "x\ny"', "a: 'x\ny'", 'a: "x\n y"', 'a: "x\\\ny"',
'"x\ny"', 'a:\n  b: {c: d\n  }', 'a:\n  b: {c: d\n   }', 'a:\n  b: {\n    c: d\n    }', 'a:\n  b: [c,\n  d]', 'a: {\n}',
'a: {b: c,\n\n  d: e}', 'a:\n- {c: d\n}', 'a:\n- {c: d\n }', 'a:\n  - {c: d\n  }', '{\n}', '{a:\n1}', 'a: {x: {y: z}\n}',
'a: {b\n  c: d}', '{a\n b: c}', '[a\n b: c]', ': a', 'a: 1\n: b', 'a:\n  : b\n  c: d', ': a: b', '<<: {a: 1}\nb: 2',
'a: &x {b: 1}\nc:\n  <<: *x\n  b: 2', 'a: 1\na: 2', 'a: 1\n b: 2', 'a: [1, , 2]', 'a: [1', 'a: b: c', '# c', '', '- a\n- b',
'a: b\n<<<<<<< HEAD\nc: d\n=======\nc: e\n>>>>>>> x']

module.exports = {
  library: 'js-yaml',
  entry: () => process.env.JS_YAML_ENTRY || 'index.js',
  alsoEntries: () => process.env.JS_YAML_ENTRY && !upstream ? ['index.js'] : [],
  functions: ['load', 'loadAll', 'safeLoad', 'safeLoadAll', 'dump', 'safeDump'],
  tests: () => upstream ? [] : ['test/00-units.js', 'test/10-loader.js', 'test/11-load-errors.js', 'test/20-dumper.js',
    'test/30-issues.js'],
  wrap(module, {wrapFunctions}) {
    real = module
    const schema = v5 && module.CORE_SCHEMA.withTags(module.mergeTag)
    return wrapFunctions(v5 ? Object.assign({}, module, {load: input => module.load(input, {schema})}) : module)
  },
  differences: upstream ? UPSTREAM_DIFFERENCES.map(input => yaml => yaml.load(input)) : DIFFERENCES.flatMap(input => v3 ?
    [yaml => yaml.safeLoad(input, {schema: yaml.FAILSAFE_SCHEMA}),
      yaml => yaml.safeLoad(input, {schema: yaml.FAILSAFE_SCHEMA, json: true})] : [yaml => yaml.load(input)]),
  encode(v) {
    if (v instanceof Date) {
      return {$: 'date', time: v.getTime()}
    }
    if (v instanceof Uint8Array) {
      return {$: 'bytes', hex: Buffer.from(v).toString('hex')}
    }
    if (real && real.Schema && v instanceof real.Schema) {
      const name = SCHEMAS.find(n => real[n] === v)
      return {$: 'schema', name: name || 'custom'}
    }
    return undefined
  }
}
