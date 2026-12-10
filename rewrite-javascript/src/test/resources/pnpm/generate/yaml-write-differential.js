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
// Writes pnpm/differential/yaml-write.tsv.gz (seed 20261130, count 400), the rows JsYamlDifferentialTest checks the
// dumps of pnpm 10's write-yaml-file writes of pnpm-workspace.yaml against, each answered by @zkochan/js-yaml 0.0.7
// (pnpm 10 below 10.14.0):
//   defaults <tagged value> <text>   yaml.dump without options (10.5.1 to 10.7.x)
//   options <tagged value> <text>    lineWidth -1, noCompatMode, noRefs, unsorted (10.10.0 to 10.11.x)
//   blank <tagged value> <text>      those and blankLines (10.8.0 to 10.9.x, 10.12.0 to 10.13.x)
// The values are those of the dump rows of pnpm/differential/yaml.tsv.gz, then seeded ones whose strings run past the
// 80 columns js-yaml folds at (words, long words, more-indented lines, line breaks), at several depths, and objects
// met more than once. A tagged value is yaml-differential.js's, and {"r":[id,value]} for the first time an object is
// met, {"r":[id]} for each time after.
//
// Usage: NODE_PATH=<dir holding @zkochan/js-yaml@0.0.7> node yaml-write-differential.js <yaml.tsv.gz> <out-file> \
//   <seed> <count>
'use strict';

const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const dir = path.dirname(require.resolve('@zkochan/js-yaml/package.json', {paths: [process.env.NODE_PATH]}));
const version = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')).version;
if (version !== '0.0.7') {
  throw new Error(`@zkochan/js-yaml ${version}, not 0.0.7`);
}
const yaml = require(dir);
const OPTIONS = {lineWidth: -1, noCompatMode: true, noRefs: true, sortKeys: false};
const KINDS = [['defaults', {}], ['options', OPTIONS], ['blank', {...OPTIONS, blankLines: true}]];

let seed = Number(process.argv[4]);
const random = () => {
  seed = (seed + 0x6D2B79F5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};
const pick = list => list[Math.floor(random() * list.length)];

function untag(t) {
  const [k, v] = Object.entries(t)[0];
  switch (k) {
    case 'u': return undefined;
    case 'z': return null;
    case 's': return v;
    case 'n': return v === '-0' ? -0 : Number(v);
    case 'b': return v;
    case 'd': return new Date(v === null ? NaN : v);
    case 'y': return new Uint8Array(v);
    case 'a': return v.map(untag);
    case 'o': {
      const out = {};
      for (const [key, value] of v) {
        Object.defineProperty(out, key, {value: untag(value), enumerable: true, writable: true, configurable: true});
      }
      return out;
    }
    default: throw new Error(k);
  }
}

function tag(v, seen) {
  if (v === undefined) return {u: 1};
  if (v === null) return {z: 1};
  if (typeof v === 'string') return {s: v};
  if (typeof v === 'number') return {n: Object.is(v, -0) ? '-0' : String(v)};
  if (typeof v === 'boolean') return {b: v};
  if (v instanceof Date) return {d: isNaN(v.getTime()) ? null : v.getTime()};
  if (v instanceof Uint8Array) return {y: Array.from(v)};
  if (seen.has(v)) return {r: [seen.get(v)]};
  if (shared.has(v)) {
    seen.set(v, seen.size);
    return {r: [seen.get(v), Array.isArray(v) ? {a: v.map(e => tag(e, seen))} :
      {o: Object.keys(v).map(k => [k, tag(v[k], seen)])}]};
  }
  if (Array.isArray(v)) return {a: v.map(e => tag(e, seen))};
  return {o: Object.keys(v).map(k => [k, tag(v[k], seen)])};
}

const WORDS = ['a', 'pnpm', 'workspace', 'catalog', 'override', '^1.0.0', 'react', 'b', 'node_modules', 'x'];
const LONG = 'supercalifragilisticexpialidocious-package-name-that-does-not-break-anywhere-at-all-ok';
function longString() {
  const lines = [];
  const n = random() < 0.6 ? 1 : 2 + Math.floor(random() * 3);
  for (let i = 0; i < n; i++) {
    let line = random() < 0.15 ? ' ' : '';
    const words = Math.floor(random() * 30);
    for (let w = 0; w < words; w++) {
      line += (w ? pick([' ', ' ', ' ', '  ']) : '') + (random() < 0.05 ? LONG : pick(WORDS));
    }
    lines.push(line);
  }
  return lines.join(pick(['\n', '\n', '\n\n'])) + pick(['', '', '\n', '\n\n']);
}
const shared = new Set();
function value(depth) {
  const r = random();
  if (depth > 4 || r < 0.4) {
    return random() < 0.8 ? longString() : pick(['yes', 'No', 'on', 'OFF', 'y', '1:30', '-1:2:3.5', '_1:1', 'true']);
  }
  if (r < 0.6) {
    const out = [];
    const n = 1 + Math.floor(random() * 3);
    for (let i = 0; i < n; i++) out.push(value(depth + 1));
    return out;
  }
  const out = {};
  const n = 1 + Math.floor(random() * 4);
  for (let i = 0; i < n; i++) {
    out[pick(['catalog', 'overrides', 'packages', 'yes', 'a', longString().slice(0, 40)])] = value(depth + 1);
  }
  return out;
}
function withShared(v) {
  const objects = [];
  (function collect(x) {
    if (x !== null && typeof x === 'object') {
      objects.push(x);
      for (const k of Object.keys(x)) collect(x[k]);
    }
  })(v);
  if (objects.length < 2 || random() < 0.5) return v;
  const reused = pick(objects.slice(1));
  shared.add(reused);
  return {first: v, again: reused, list: [reused, 'x']};
}

const values = [];
for (const line of zlib.gunzipSync(fs.readFileSync(process.argv[2])).toString('utf8').split('\n')) {
  const fields = line.split('\t');
  if (fields[0] === 'dump') values.push(untag(JSON.parse(fields[1])));
}
const count = Number(process.argv[5]);
for (let i = 0; i < count; i++) values.push(withShared(value(0)));

const out = [];
for (const v of values) {
  const tagged = JSON.stringify(tag(v, new Map()));
  for (const [kind, options] of KINDS) {
    let text;
    try {
      text = JSON.stringify(yaml.dump(v, options));
    } catch (e) {
      text = '!' + JSON.stringify(e.message);
    }
    out.push([kind, tagged, text].join('\t'));
  }
}
fs.writeFileSync(process.argv[3], zlib.gzipSync(Buffer.from(out.join('\n') + '\n', 'utf8'), {level: 9}));
console.log(`${out.length} rows`);
