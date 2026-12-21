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
import * as ts from "typescript";
import * as vm from "node:vm";
import * as util from "node:util";
import * as path from "node:path";
import {dedent} from "../util";

/**
 * A program to run: the text of its one module, or the text of each of its modules by path, the
 * first being the entry unless {@link RunProgramOptions.entry} names another.
 */
export type Program = string | Record<string, string>;

export interface RunProgramOptions {
    /** What `require` and `import` of each module id give the program, as `{lodash, 'date-fns': dateFns}`. */
    modules?: Record<string, unknown>;
    /** Globals besides `console`, the timers and `queueMicrotask`, as `{Date: FakeDate}`. */
    globals?: Record<string, unknown>;
    /** The path of the entry module, by default the first of the program's or `index.ts`. */
    entry?: string;
    /** The milliseconds that each turn of the program, the main module or a timer callback, may run. Defaults to 1000. */
    timeout?: number;
    /** The timer callbacks that may run before the program is taken to loop. Defaults to 10,000. */
    maxTimerCallbacks?: number;
    /** How a logged value prints, by default its `util.inspect` to a depth of 4. */
    format?: (value: unknown) => string;
}

/** What a program logged, a line per call of `console`, and the uncaught error it ended on, if any. */
export interface ProgramRun {
    log: string[];
    thrown?: string;
}

const RESOLVED_EXTENSIONS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs', '.json'];
const INVOKE = '__openrewriteInvoke__';

/**
 * Runs a program in a fresh V8 context and records what it logs, so that a test can show that a
 * recipe leaves a program's behavior as it was.
 *
 * Each module is transpiled to CommonJS and gets `exports`, `module` and a `require` that resolves the
 * injected {@link RunProgramOptions.modules} and the program's other modules. An entry that is a script,
 * without `import`, `export` or top-level `await`, runs as a script, sloppy unless it says otherwise and
 * declaring globals. One that is a module is strict and may use top-level `await`. After the entry
 * the microtasks run, and then the timers in the order of a virtual clock,
 * each followed by its microtasks, until none is left. An unhandled rejection ends the program, as it
 * does in Node. A syntax error, also one the TypeScript transpiler would mend, is an uncaught `SyntaxError`.
 */
export async function runProgram(program: Program, options: RunProgramOptions = {}): Promise<ProgramRun> {
    const unsupported = unsupportedRuntime();
    if (unsupported) {
        throw new Error(unsupported);
    }
    return new ProgramRunner(program, options).run();
}

/**
 * Why programs cannot run on this Node, if they cannot. Before Node 24, or with `--no-async-context-frame`,
 * `AsyncLocalStorage` tracks promises with hooks that a timeout inside a microtask leaves unbalanced, and
 * Node then aborts the process.
 */
export function unsupportedRuntime(): string | undefined {
    const major = Number(process.versions.node.split('.')[0]);
    if (major < 24) {
        return `Running programs needs Node 24 or later, where a program that times out cannot abort the process, ` +
            `but this is Node ${process.versions.node}`;
    }
    const flags = [...process.execArgv, ...(process.env.NODE_OPTIONS ?? '').split(/\s+/)];
    if (flags.includes('--no-async-context-frame')) {
        return 'Running programs needs AsyncLocalStorage on async context frames, which --no-async-context-frame turns off';
    }
    return undefined;
}

/**
 * Asserts that both programs run without an uncaught error, log something, and log the same.
 * A program that should end on an error shows it by catching and logging it.
 */
export async function expectSameBehavior(before: Program, after: Program, options: RunProgramOptions = {}): Promise<void> {
    const [expected, actual] = [await observe(before, options), await observe(after, options)];
    if (!sameLog(expected, actual)) {
        throw new Error(`Expected the programs to behave the same.\n${compared(expected, actual)}\n\n` +
            `Program after:\n${programText(after)}`);
    }
}

/** Asserts that both programs run without an uncaught error, log something, and log otherwise. */
export async function expectDifferentBehavior(before: Program, after: Program, options: RunProgramOptions = {}): Promise<void> {
    const [expected, actual] = [await observe(before, options), await observe(after, options)];
    if (sameLog(expected, actual)) {
        throw new Error(`Expected the programs to behave differently, but both logged:\n${indented(expected)}`);
    }
}

/** Whether a source of this path is JavaScript or TypeScript, and so a module of a program. */
export function isProgramPath(sourcePath: string): boolean {
    return /\.[cm]?[jt]sx?$/.test(sourcePath);
}

async function observe(program: Program, options: RunProgramOptions): Promise<string[]> {
    const run = await runProgram(program, options);
    if (run.thrown !== undefined) {
        throw new Error(`Uncaught ${run.thrown}, after logging:\n${indented(run.log)}\n\nProgram:\n${programText(program)}`);
    }
    if (run.log.length === 0) {
        throw new Error(`The program logged nothing to compare:\n${programText(program)}`);
    }
    return run.log;
}

function sameLog(a: string[], b: string[]): boolean {
    return a.length === b.length && a.every((line, i) => line === b[i]);
}

function compared(expected: string[], actual: string[]): string {
    return `Before logged:\n${indented(expected)}\n\nAfter logged:\n${indented(actual)}`;
}

function indented(log: string[]): string {
    return log.length === 0 ? '  (nothing)' : log.map(line => `  ${line}`).join('\n');
}

function programText(program: Program): string {
    return typeof program === 'string' ? program :
        Object.entries(program).map(([p, text]) => `// ${p}\n${text}`).join('\n');
}

interface Module {
    exports: unknown;
}

interface Timer {
    id: number;
    at: number;
    seq: number;
    repeat?: number;
    callback: () => void;
}

class ProgramRunner {
    private readonly log: string[] = [];
    private thrown?: string;
    private readonly files: Map<string, string>;
    private readonly entry: string;
    private readonly timeout: number;
    private readonly format: (value: unknown) => string;
    private readonly context: vm.Context;
    private readonly cache = new Map<string, Module>();
    private readonly timers = new Map<number, Timer>();
    private now = 0;
    private seq = 0;

    constructor(program: Program, private readonly options: RunProgramOptions) {
        const files = typeof program === 'string' ? {[options.entry ?? 'index.ts']: program} : program;
        this.files = new Map(Object.entries(files).map(([p, text]) => [normalize(p), text]));
        this.entry = normalize(options.entry ?? Object.keys(files)[0] ?? 'index.ts');
        if (!this.files.has(this.entry)) {
            throw new Error(`The program has no entry module ${this.entry}`);
        }
        this.timeout = options.timeout ?? 1000;
        this.format = options.format ?? (value => util.inspect(value, {depth: 4}));
        this.context = vm.createContext({
            console: this.console(),
            setTimeout: (callback: Function, ms?: number, ...args: unknown[]) => this.schedule(callback, ms, args),
            setInterval: (callback: Function, ms?: number, ...args: unknown[]) => this.schedule(callback, ms, args, true),
            setImmediate: (callback: Function, ...args: unknown[]) => this.schedule(callback, 0, args, false, true),
            clearTimeout: (id: number) => this.timers.delete(id),
            clearInterval: (id: number) => this.timers.delete(id),
            clearImmediate: (id: number) => this.timers.delete(id),
            ...options.globals
        }, {microtaskMode: 'afterEvaluate'});
        vm.runInContext('globalThis.queueMicrotask = callback => { Promise.resolve().then(() => callback()); };', this.context);
    }

    async run(): Promise<ProgramRun> {
        const rejections = interceptRejections(vm.runInContext('Promise', this.context), reason => {
            this.thrown ??= describeThrown(reason);
        });
        try {
            this.runEntry();
            await this.settle();
        } finally {
            await nextTurn();
            rejections.release();
        }
        return this.thrown === undefined ? {log: this.log} : {log: this.log, thrown: this.thrown};
    }

    private runEntry(): void {
        const module = this.newModule(this.entry);
        const freeVariables = [module.exports, this.requireFrom(this.entry), module, this.entry, path.posix.dirname(this.entry)];
        let compiled: { js: string, module: boolean };
        let script: vm.Script;
        try {
            compiled = transpile(this.entry, this.files.get(this.entry)!);
            script = new vm.Script(compiled.module ? asyncWrapper(compiled.js) : compiled.js, {filename: this.entry});
        } catch (e) {
            this.thrown = describeThrown(e);
            return;
        }
        if (!compiled.module) {
            // A script runs as one, so that its top-level declarations are properties of the global object.
            const [exports, require, , __filename, __dirname] = freeVariables;
            Object.assign(this.context, {exports, require, module, __filename, __dirname});
            this.turn(() => script.runInContext(this.context, {timeout: this.timeout}));
            return;
        }
        const main = script.runInContext(this.context) as (...args: unknown[]) => Promise<unknown>;
        this.invoke(() => {
            main.call(module.exports, ...freeVariables).then(undefined, e => {
                this.thrown ??= describeThrown(e);
            });
        });
    }

    private async settle(): Promise<void> {
        const maxCallbacks = this.options.maxTimerCallbacks ?? 10_000;
        let callbacks = 0;
        while (this.thrown === undefined) {
            await nextTurn();
            this.turn(() => vm.runInContext('undefined', this.context, {timeout: this.timeout}));
            await nextTurn();
            if (this.thrown !== undefined) {
                return;
            }
            const timer = this.nextTimer();
            if (!timer) {
                return;
            }
            if (++callbacks > maxCallbacks) {
                this.thrown = `Error: Timers still pending after ${maxCallbacks} callbacks`;
                return;
            }
            this.now = timer.at;
            if (timer.repeat === undefined) {
                this.timers.delete(timer.id);
            } else {
                timer.at += timer.repeat;
                timer.seq = this.seq++;
            }
            this.invoke(timer.callback);
        }
    }

    private nextTimer(): Timer | undefined {
        let next: Timer | undefined;
        for (const timer of this.timers.values()) {
            if (!next || timer.at < next.at || (timer.at === next.at && timer.seq < next.seq)) {
                next = timer;
            }
        }
        return next;
    }

    private schedule(callback: Function, ms: number | undefined, args: unknown[], repeat = false, immediate = false): number {
        if (typeof callback !== 'function') {
            throw new TypeError('The "callback" argument must be of type function');
        }
        const delay = immediate ? 0 : Math.max(1, Math.trunc(Number(ms)) || 1);
        const id = this.seq + 1;
        this.timers.set(id, {
            id,
            at: this.now + delay,
            seq: this.seq++,
            repeat: repeat ? delay : undefined,
            callback: () => callback(...args)
        });
        return id;
    }

    private invoke(callback: () => void): void {
        Object.defineProperty(this.context, INVOKE, {value: callback, configurable: true, enumerable: false});
        try {
            this.turn(() => vm.runInContext(`globalThis.${INVOKE}()`, this.context, {timeout: this.timeout}));
        } finally {
            delete this.context[INVOKE];
        }
    }

    private turn(run: () => void): void {
        if (this.thrown !== undefined) {
            return;
        }
        try {
            run();
        } catch (e) {
            this.thrown ??= describeThrown(e);
        }
    }

    private console(): Record<string, (...args: unknown[]) => void> {
        const record = (prefix: string) => (...args: unknown[]) => {
            this.log.push(prefix + args.map(arg => this.format(arg)).join(' '));
        };
        return {
            log: record(''),
            info: record(''),
            debug: record(''),
            warn: record('warn: '),
            error: record('error: ')
        };
    }

    private newModule(id: string): Module {
        const module = vm.runInContext('({exports: {}})', this.context) as Module;
        this.cache.set(id, module);
        return module;
    }

    private requireFrom(from: string): (id: string) => unknown {
        return (id: string) => {
            const modules = this.options.modules;
            if (modules && Object.prototype.hasOwnProperty.call(modules, id)) {
                return modules[id];
            }
            const resolved = this.resolve(from, id);
            if (resolved === undefined) {
                const error = new Error(`Cannot find module '${id}' from '${from}'`);
                (error as any).code = 'MODULE_NOT_FOUND';
                throw error;
            }
            const cached = this.cache.get(resolved);
            if (cached) {
                return cached.exports;
            }
            const module = this.newModule(resolved);
            if (resolved.endsWith('.json')) {
                module.exports = vm.runInContext('JSON', this.context).parse(this.files.get(resolved));
                return module.exports;
            }
            const load = this.compile(resolved);
            load.call(module.exports, module.exports, this.requireFrom(resolved), module,
                resolved, path.posix.dirname(resolved));
            return module.exports;
        };
    }

    private resolve(from: string, id: string): string | undefined {
        if (!id.startsWith('./') && !id.startsWith('../') && !id.startsWith('/')) {
            return undefined;
        }
        const base = normalize(path.posix.join(path.posix.dirname(from), id));
        const stem = base.replace(/\.[cm]?jsx?$/, '');
        const candidates = [base, ...RESOLVED_EXTENSIONS.map(ext => stem + ext),
            ...RESOLVED_EXTENSIONS.map(ext => `${base}/index${ext}`)];
        return candidates.find(candidate => this.files.has(candidate));
    }

    private compile(file: string): Function {
        const wrapper = `(function (exports, require, module, __filename, __dirname) {${transpile(file, this.files.get(file)!).js}\n})`;
        return new vm.Script(wrapper, {filename: file}).runInContext(this.context);
    }
}

function asyncWrapper(js: string): string {
    return `(async function (exports, require, module, __filename, __dirname) {${js}\n})`;
}

function transpile(fileName: string, text: string): { js: string, module: boolean } {
    const output = ts.transpileModule(text, {
        fileName,
        reportDiagnostics: true,
        compilerOptions: {
            module: ts.ModuleKind.CommonJS,
            target: ts.ScriptTarget.ES2022,
            esModuleInterop: true,
            jsx: ts.JsxEmit.React
        }
    });
    const error = output.diagnostics?.find(d => d.category === ts.DiagnosticCategory.Error);
    if (error) {
        throw new SyntaxError(`${ts.flattenDiagnosticMessageText(error.messageText, '\n')} (${fileName})`);
    }
    const source = ts.createSourceFile(fileName, text, ts.ScriptTarget.ES2022);
    const module = ts.isExternalModule(source) || hasTopLevelAwait(source);
    // TypeScript 6 makes every output strict, which would change how a script runs.
    const js = module || hasUseStrictDirective(source) ? output.outputText : output.outputText.replace(/^"use strict";\r?\n/, '');
    return {js, module};
}

/** Whether the source awaits outside any function, which, as for Node, makes it a module. */
function hasTopLevelAwait(source: ts.SourceFile): boolean {
    const visit = (node: ts.Node): boolean => {
        if (ts.isFunctionLike(node) || ts.isClassStaticBlockDeclaration(node)) {
            return false;
        }
        if (ts.isAwaitExpression(node) || (ts.isForOfStatement(node) && node.awaitModifier !== undefined)) {
            return true;
        }
        return ts.forEachChild(node, visit) ?? false;
    };
    return visit(source);
}

function hasUseStrictDirective(source: ts.SourceFile): boolean {
    for (const statement of source.statements) {
        if (!ts.isExpressionStatement(statement) || !ts.isStringLiteral(statement.expression)) {
            return false;
        }
        if (statement.expression.text === 'use strict') {
            return true;
        }
    }
    return false;
}

function normalize(p: string): string {
    return path.posix.normalize(p.replace(/\\/g, '/'));
}

function describeThrown(e: unknown): string {
    if (e !== null && typeof e === 'object' && 'name' in e && 'message' in e) {
        return `${(e as Error).name}: ${(e as Error).message}`;
    }
    return util.inspect(e);
}

function nextTurn(): Promise<void> {
    return new Promise(resolve => setImmediate(resolve));
}

type RejectionListener = (reason: unknown, promise: Promise<unknown>) => void;

const programRealms = new Map<Function, (reason: unknown) => void>();
let hostListeners: RejectionListener[] | undefined;

const routeRejection: RejectionListener = (reason, promise) => {
    for (const [ProgramPromise, onRejection] of programRealms) {
        if (promise instanceof ProgramPromise) {
            onRejection(reason);
            return;
        }
    }
    if (hostListeners!.length === 0) {
        throw reason;
    }
    for (const listener of hostListeners!) {
        listener.call(process, reason, promise);
    }
};

/**
 * Takes the unhandled rejections of promises of a program's realm away from the host's listeners, which
 * would report them as the test's own, until released.
 */
function interceptRejections(ProgramPromise: Function, onRejection: (reason: unknown) => void): { release(): void } {
    if (programRealms.size === 0) {
        hostListeners = process.listeners('unhandledRejection') as RejectionListener[];
        process.removeAllListeners('unhandledRejection');
        process.on('unhandledRejection', routeRejection);
    }
    programRealms.set(ProgramPromise, onRejection);
    return {
        release() {
            programRealms.delete(ProgramPromise);
            if (programRealms.size === 0) {
                process.removeListener('unhandledRejection', routeRejection);
                for (const listener of hostListeners!) {
                    process.on('unhandledRejection', listener);
                }
                hostListeners = undefined;
            }
        }
    };
}
