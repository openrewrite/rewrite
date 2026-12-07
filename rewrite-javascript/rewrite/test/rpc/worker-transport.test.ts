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
import * as fs from "fs";
import * as path from "path";
import {PassThrough} from "node:stream";
import {MessageChannel, Worker} from "node:worker_threads";
import type {PageBuffers} from "../../src/rpc/worker-transport";

// A worker thread cannot load the TypeScript sources, so both sides come from the build
const transport = path.resolve(__dirname, "../../dist/rpc/worker-transport.js");

if (!fs.existsSync(transport)) {
    console.warn(`Skipping the worker transport tests: ${transport} has not been built.`);
}

interface Response {
    id: number;
    result?: unknown[];
    error?: { message: string };
}

interface Request {
    id: string;
    method: string;
    params: { id: string };
}

const sleep = (ms: number) => new Promise(resolve => setTimeout(resolve, ms));

// Buffers as Node.js releases before 20 make them, without growing in place
function fixedPageBuffers(): PageBuffers {
    return {
        control: new SharedArrayBuffer(4 * Int32Array.BYTES_PER_ELEMENT),
        inbound: new SharedArrayBuffer(1 << 20),
        outbound: new SharedArrayBuffer(1 << 20),
    };
}

describe.skipIf(!fs.existsSync(transport))("the worker transport", () => {
    let worker: Worker | undefined;
    let stdin: PassThrough | undefined;

    afterEach(async () => {
        stdin?.end();
        await worker?.terminate();
        stdin = worker = undefined;
    });

    /**
     * The returned functions play the remote. `serve` is the source of the function the worker
     * thread serves each GetObject with.
     */
    function start(serve: string, buffers?: PageBuffers) {
        return startWorker(`new WorkerPageChannel(workerData.port, workerData.buffers).onServe(${serve});`, buffers);
    }

    /**
     * Runs `script` on the worker thread, where `WorkerPageChannel` and `workerData` are in scope.
     */
    function startWorker(script: string, buffers?: PageBuffers) {
        const {StdioRelay, newPageBuffers} = require(transport) as typeof import("../../src/rpc/worker-transport");
        const {port1, port2} = new MessageChannel();
        buffers ??= newPageBuffers();
        const thread = worker = new Worker(`
            const {parentPort, workerData} = require("node:worker_threads");
            const {WorkerPageChannel} = require(workerData.transport);
            ${script}
        `, {eval: true, workerData: {transport, port: port2, buffers}, transferList: [port2]});
        const input = stdin = new PassThrough();
        const stdout = new PassThrough();
        new StdioRelay(input, stdout, new PassThrough(), port1, buffers);

        const answer = new Map<number, (response: Response) => void>();
        let serveRemote: (request: Request) => unknown = () => {
            throw new Error("The worker pulled a page this test does not serve");
        };
        let received = Buffer.alloc(0);
        stdout.on("data", (chunk: Buffer) => {
            received = Buffer.concat([received, chunk]);
            for (; ;) {
                const end = received.indexOf("\r\n\r\n");
                if (end < 0) {
                    return;
                }
                const length = Number(/Content-Length: *(\d+)/.exec(received.toString("ascii", 0, end))![1]);
                if (received.length < end + 4 + length) {
                    return;
                }
                const message = JSON.parse(received.toString("utf8", end + 4, end + 4 + length));
                received = received.subarray(end + 4 + length);
                if (message.method) {
                    const body = Buffer.from(JSON.stringify({jsonrpc: "2.0", id: message.id, result: serveRemote(message)}));
                    input.write(Buffer.concat([Buffer.from(`Content-Length: ${body.length}\r\n\r\n`), body]));
                } else {
                    answer.get(message.id)!(message);
                }
            }
        });

        let nextId = 0;
        const send = (method: string, params: object): void => {
            const body = Buffer.from(JSON.stringify({jsonrpc: "2.0", id: nextId++, method, params}));
            input.write(Buffer.concat([Buffer.from(`Content-Length: ${body.length}\r\n\r\n`), body]));
        };
        return {
            send,
            /**
             * Answers each page the worker pulls with what `serve` returns for it.
             */
            servePulls(serve: (request: Request) => unknown): void {
                serveRemote = serve;
            },
            /**
             * The next message the worker script posts to its parent.
             */
            posted(): Promise<unknown> {
                return new Promise((resolve, reject) => {
                    const unposted = setTimeout(() => reject(new Error("The worker never posted")), 5000);
                    thread.once("message", m => {
                        clearTimeout(unposted);
                        resolve(m);
                    });
                });
            },
            request(method: string, params: object): Promise<Response> {
                const id = nextId;
                // registered first, since the relay answers within the write when the answer is ready
                const response = new Promise<Response>((resolve, reject) => {
                    const unanswered = setTimeout(() => reject(new Error(`${method} ${id} was never answered`)), 5000);
                    answer.set(id, r => {
                        clearTimeout(unanswered);
                        resolve(r);
                    });
                });
                send(method, params);
                return response;
            }
        };
    }

    test("a GetObject of the object just served starts a new transfer before the serve is over", async () => {
        const remote = start(`async (params, sink) => {
            sink([{state: "END_OF_OBJECT"}]);
            await new Promise(resolve => setTimeout(resolve, 50));
        }`);

        await remote.request("GetObject", {id: "ctx"});

        expect(await remote.request("GetObject", {id: "ctx"})).toMatchObject({result: [{state: "END_OF_OBJECT"}]});
    });

    test("a serve that fails answers the page requested after the failure with the error", async () => {
        const remote = start(`async (params, sink) => {
            sink([{state: "ADD"}]);
            throw new Error("cannot send the rest");
        }`);

        await remote.request("GetObject", {id: "tree"});
        await sleep(50);

        expect(await remote.request("GetObject", {id: "tree"}))
            .toMatchObject({error: {message: "cannot send the rest"}});
    });

    test("an abort after the last page leaves the next transfer alone", async () => {
        const remote = start(`async (params, sink) => sink([{state: "END_OF_OBJECT"}])`);

        await remote.request("GetObject", {id: "tree"});
        // Blocks this thread, so the worker reports the serve over before the relay reads the abort
        Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 50);
        remote.send("AbortGetObject", {id: "tree"});

        expect(await remote.request("GetObject", {id: "other"})).toMatchObject({result: [{state: "END_OF_OBJECT"}]});
    });

    test("an abort while the worker writes a page ends the serve", async () => {
        const remote = start(`async (params, sink) => {
            if (params.id === "tree") {
                sink([{state: "ADD"}]);
                sink([{state: "ADD"}]);
                sink([{
                    toJSON() {
                        Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 100);
                        return {state: "ADD"};
                    }
                }]);
            }
            sink([{state: "END_OF_OBJECT"}]);
        }`);

        await remote.request("GetObject", {id: "tree"});
        await remote.request("GetObject", {id: "tree"});
        // while the worker writes the third page
        remote.send("AbortGetObject", {id: "tree"});

        expect(await remote.request("GetObject", {id: "other"})).toMatchObject({result: [{state: "END_OF_OBJECT"}]});
    });

    test("a serve that fails after its last page lets the next transfer start", async () => {
        const remote = start(`async (params, sink) => {
            sink([{state: "END_OF_OBJECT"}]);
            throw new Error("after the last page");
        }`);

        await remote.request("GetObject", {id: "tree"});

        expect(await remote.request("GetObject", {id: "other"})).toMatchObject({result: [{state: "END_OF_OBJECT"}]});
    });

    test("a last page that cannot be handed over answers the remote with the error", async () => {
        const remote = start(`async (params, sink) => sink([{state: "ADD", value: 1n}, {state: "END_OF_OBJECT"}])`);

        expect(await remote.request("GetObject", {id: "tree"}))
            .toMatchObject({error: {message: expect.stringContaining("BigInt")}});
    });

    test.each([
        ["grow in place", undefined],
        ["cannot grow", fixedPageBuffers],
    ])("a page larger than buffers that %s reaches the remote", async (_, buffers) => {
        const remote = start(`async (params, sink) => {
            sink([{state: "ADD", value: "a".repeat(3 << 20)}]);
            sink([{state: "ADD", value: "b".repeat(5 << 20)}, {state: "END_OF_OBJECT"}]);
        }`, buffers?.());

        const first = await remote.request("GetObject", {id: "tree"});
        const last = await remote.request("GetObject", {id: "tree"});

        expect((first.result![0] as { value: string }).value).toHaveLength(3 << 20);
        expect((last.result![0] as { value: string }).value).toHaveLength(5 << 20);
    });

    test.each([
        ["grow in place", undefined],
        ["cannot grow", fixedPageBuffers],
    ])("a page larger than buffers that %s reaches the worker", async (_, buffers) => {
        const remote = startWorker(`
            const pages = new WorkerPageChannel(workerData.port, workerData.buffers).pages("tree");
            const lengths = [];
            for (let page = pages(); ; page = pages()) {
                lengths.push(page[0].value?.length);
                if (page[page.length - 1].state === "END_OF_OBJECT") {
                    break;
                }
            }
            parentPort.postMessage(lengths);
        `, buffers?.());
        const values = ["a".repeat(3 << 20), "b".repeat(16), "c".repeat(5 << 20)];
        remote.servePulls(() => {
            const value = values.shift()!;
            return values.length > 0 ? [{state: "ADD", value}] : [{state: "ADD", value}, {state: "END_OF_OBJECT"}];
        });

        expect(await remote.posted()).toEqual([3 << 20, 16, 5 << 20]);
    });
});
