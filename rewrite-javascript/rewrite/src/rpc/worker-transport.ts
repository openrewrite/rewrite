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
import * as rpc from "vscode-jsonrpc/node";
import {MessagePort} from "node:worker_threads";
import {Readable, Writable} from "node:stream";
import {encodeFragmented} from "./message-encoder";
import {RpcObjectData, RpcObjectState} from "./queue";

// The RPC server runs on a worker thread whose codecs read and write object pages synchronously.
// The main thread owns stdio. It relays ordinary JSON-RPC messages and moves object pages through
// shared memory, one at a time, and the worker blocks until the page it needs has moved.

const IN_STATE = 0;
const IN_LEN = 1;
const OUT_STATE = 2;
const OUT_LEN = 3;

const EMPTY = 0;
const FULL = 1;
const ABORTED = 2;
// The inbound page does not fit, and the main thread waits for the worker to hand it a larger buffer
const TOO_SMALL = 3;

const MAX_PAGE_BYTES = 1 << 30;

// Growable shared buffers are ES2024, newer than the lib this project compiles against
type GrowableSharedArrayBuffer = SharedArrayBuffer & { readonly growable?: boolean, grow(length: number): void };
const GrowableSharedArrayBuffer = SharedArrayBuffer as unknown as
    new (length: number, options: { maxByteLength: number }) => GrowableSharedArrayBuffer;

// Node.js 20 is the first release whose shared buffers grow in place
const CAN_GROW = typeof (SharedArrayBuffer.prototype as Partial<GrowableSharedArrayBuffer>).grow === "function";

export interface PageBuffers {
    control: SharedArrayBuffer;
    inbound: SharedArrayBuffer;
    outbound: SharedArrayBuffer;
}

export function newPageBuffers(): PageBuffers {
    return {
        control: new SharedArrayBuffer(4 * Int32Array.BYTES_PER_ELEMENT),
        inbound: newPageBuffer(),
        outbound: newPageBuffer(),
    };
}

function newPageBuffer(): SharedArrayBuffer {
    return CAN_GROW ?
        new GrowableSharedArrayBuffer(1 << 20, {maxByteLength: MAX_PAGE_BYTES}) :
        new SharedArrayBuffer(1 << 20);
}

function checkPageLength(length: number): void {
    if (length > MAX_PAGE_BYTES) {
        throw new Error(`A page of ${length} bytes exceeds the limit of ${MAX_PAGE_BYTES} bytes`);
    }
}

function capacityFor(buffer: SharedArrayBuffer, length: number): number {
    return Math.min(MAX_PAGE_BYTES, Math.max(length, buffer.byteLength * 2));
}

/**
 * Grows `buffer` in place to hold `length` bytes and returns false when it cannot grow.
 */
function growToFit(buffer: SharedArrayBuffer, length: number): boolean {
    checkPageLength(length);
    if (buffer.byteLength >= length) {
        return true;
    }
    const growable = buffer as GrowableSharedArrayBuffer;
    if (!growable.growable) {
        return false;
    }
    growable.grow(capacityFor(buffer, length));
    return true;
}

export class PageAbortedError extends Error {
}

// The outbound buffer holds the JSON of a GetObject response's result or error
type Answer = { t: "answer", member: "result" | "error", last: boolean };

type ToMain =
    { t: "frame", bytes: Uint8Array } |
    { t: "pull", id: string, sourceFileType?: string } |
    Answer |
    { t: "served" } |
    { t: "buffer", member: "inbound" | "outbound", buffer: SharedArrayBuffer };

type ToWorker = { t: "serve", params: { id: string, sourceFileType?: string } };

function frame(body: Uint8Array): Buffer {
    const header = Buffer.from(`Content-Length: ${body.byteLength}\r\n\r\n`, "ascii");
    return Buffer.concat([header, body]);
}

// No page follows one ending in END_OF_OBJECT. The remote drops its transfer state when it sends
// that page, so asking again would start the transfer over.
export function endsTransfer(page: readonly RpcObjectData[]): boolean {
    return page.length === 0 || page[page.length - 1].state === RpcObjectState.END_OF_OBJECT;
}

/**
 * Hands each JSON-RPC message from the worker to the main thread as one whole frame, so a frame the
 * main thread writes for a page never lands between another frame's header and body.
 */
export class PortMessageWriter extends rpc.AbstractMessageWriter implements rpc.MessageWriter {
    constructor(private readonly port: MessagePort) {
        super();
    }

    write(msg: rpc.Message): Promise<void> {
        // A message longer than V8's ~512 MB string limit (a deep PrepareRecipe tree) is encoded in fragments
        let body: Buffer;
        try {
            body = Buffer.from(JSON.stringify(msg), "utf8");
        } catch (err) {
            if (!(err instanceof RangeError)) {
                return Promise.reject(err);
            }
            body = encodeFragmented(msg, "utf8");
        }
        const bytes = new Uint8Array(frame(body));
        this.port.postMessage({t: "frame", bytes} satisfies ToMain, [bytes.buffer]);
        return Promise.resolve();
    }

    end(): void {
    }
}

/**
 * The worker's side of the page exchange. It pulls the remote's pages and hands over its own,
 * blocking while the main thread moves them.
 */
export class WorkerPageChannel {
    private readonly control: Int32Array;
    private pullInFlight = false;

    constructor(private readonly port: MessagePort, private readonly buffers: PageBuffers) {
        this.control = new Int32Array(buffers.control);
    }

    /**
     * Pages of one transfer of `id`, each requested while the previous one is decoded.
     */
    pages(id: string, sourceFileType?: string): () => readonly RpcObjectData[] {
        let started = false;
        return () => {
            if (!started) {
                started = true;
                this.requestPage(id, sourceFileType);
            }
            const page = this.awaitPage();
            if (!endsTransfer(page)) {
                this.requestPage(id, sourceFileType);
            }
            return page;
        };
    }

    /**
     * Waits out a page requested ahead of a transfer that failed, so it cannot be taken for the
     * first page of the next one.
     */
    settle(): void {
        if (this.pullInFlight) {
            try {
                this.awaitPage();
            } catch {
                // the transfer already failed
            }
        }
    }

    private requestPage(id: string, sourceFileType?: string): void {
        this.pullInFlight = true;
        this.port.postMessage({t: "pull", id, sourceFileType} satisfies ToMain);
    }

    private awaitPage(): RpcObjectData[] {
        for (; ;) {
            Atomics.wait(this.control, IN_STATE, EMPTY);
            if (Atomics.load(this.control, IN_STATE) !== TOO_SMALL) {
                break;
            }
            const buffer = new SharedArrayBuffer(capacityFor(this.buffers.inbound, this.control[IN_LEN]));
            this.buffers.inbound = buffer;
            Atomics.store(this.control, IN_STATE, EMPTY);
            this.port.postMessage({t: "buffer", member: "inbound", buffer} satisfies ToMain);
        }
        const text = Buffer.from(this.buffers.inbound, 0, this.control[IN_LEN]).toString("utf8");
        Atomics.store(this.control, IN_STATE, EMPTY);
        this.pullInFlight = false;
        const response = JSON.parse(text);
        if (response.error) {
            throw new Error(response.error.message);
        }
        return response.result;
    }

    /**
     * Runs `serve` for each object the remote asks for. Its sink blocks until the main thread has
     * taken the previous page, and throws {@link PageAbortedError} once the remote aborts. An error
     * `serve` throws before its last page answers the remote's next request for the object.
     */
    onServe(serve: (params: { id: string, sourceFileType?: string },
                    sink: (page: RpcObjectData[]) => void) => Promise<void>): void {
        this.port.on("message", (m: ToWorker) => {
            if (m.t !== "serve") {
                return;
            }
            let ended = false;
            serve(m.params, page => {
                const last = endsTransfer(page);
                this.handOver("result", page, last);
                // A last page that could not be handed over leaves the remote waiting for the error
                ended = last;
            })
                .catch(e => {
                    // No request follows the last page, so an error after it has nothing to answer
                    if (!(e instanceof PageAbortedError) && !ended) {
                        this.handOver("error", {code: -32603, message: String(e?.message ?? e)}, true);
                    }
                })
                // The main thread forgets the serve on "served", so this waits until the remote has the last answer
                .then(() => this.awaitTaken())
                .catch(e => {
                    if (!(e instanceof PageAbortedError)) {
                        throw e;
                    }
                })
                .finally(() => this.port.postMessage({t: "served"} satisfies ToMain));
        });
    }

    private handOver(member: Answer["member"], value: unknown, last: boolean): void {
        this.awaitTaken();
        let text: string | Buffer;
        try {
            text = JSON.stringify(value);
        } catch (err) {
            if (!(err instanceof RangeError)) {
                throw err;
            }
            text = encodeFragmented(value, "utf8");
        }
        const length = typeof text === "string" ? Buffer.byteLength(text, "utf8") : text.byteLength;
        if (!growToFit(this.buffers.outbound, length)) {
            // Posted ahead of the answer, so the main thread reads the answer from this buffer
            const buffer = new SharedArrayBuffer(capacityFor(this.buffers.outbound, length));
            this.buffers.outbound = buffer;
            this.port.postMessage({t: "buffer", member: "outbound", buffer} satisfies ToMain);
        }
        const view = Buffer.from(this.buffers.outbound, 0, length);
        if (typeof text === "string") {
            view.write(text, 0, "utf8");
        } else {
            text.copy(view);
        }
        this.control[OUT_LEN] = length;
        // the remote may have aborted while the answer was written
        this.throwIfAborted(Atomics.compareExchange(this.control, OUT_STATE, EMPTY, FULL));
        this.port.postMessage({t: "answer", member, last} satisfies ToMain);
    }

    private awaitTaken(): void {
        Atomics.wait(this.control, OUT_STATE, FULL);
        this.throwIfAborted(Atomics.load(this.control, OUT_STATE));
    }

    private throwIfAborted(state: number): void {
        if (state === ABORTED) {
            Atomics.store(this.control, OUT_STATE, EMPTY);
            throw new PageAbortedError("The remote aborted the transfer");
        }
    }
}

const HEADER_END = Buffer.from("\r\n\r\n", "ascii");
// How a response to one of the main thread's own page requests starts when the peer writes its id first
const PAGE_RESPONSE_PREFIX = Buffer.from(`{"jsonrpc":"2.0","id":"p`, "ascii");
// Requests and small responses are parsed whole to route them. Above this only the prefix is read.
const SMALL_MESSAGE = 4096;

interface Serving {
    objectId: string;
    // JSON of the ids of GetObject requests not yet answered
    waiting: string[];
    // the answer in the outbound buffer, until a request takes it
    ready?: Answer;
    // The remote has the transfer's last answer, so its next GetObject of the object starts another transfer
    complete: boolean;
}

/**
 * The main thread's side. It frames stdin, forwards ordinary messages to the worker, answers the
 * remote's GetObject requests with the worker's pages and delivers the remote's pages to it.
 */
export class StdioRelay {
    private readonly control: Int32Array;
    private readonly pulls = new Set<string>();
    private nextPull = 0;
    private serving?: Serving;
    // a page waiting for the larger inbound buffer the worker allocates for it
    private tooLarge?: Buffer;
    private readonly queuedServes: { id: string, params: { id: string, sourceFileType?: string } }[] = [];

    private pending: Buffer[] = [];
    private pendingLength = 0;
    private bodyLength = -1;

    constructor(input: Readable,
                private readonly output: Writable,
                private readonly worker: Writable,
                private readonly port: MessagePort,
                private readonly buffers: PageBuffers) {
        this.control = new Int32Array(buffers.control);
        input.on("data", (chunk: Buffer) => this.onData(chunk));
        input.on("end", () => worker.end());
        port.on("message", (m: ToMain) => this.onWorkerMessage(m));
    }

    private onData(chunk: Buffer): void {
        this.pending.push(chunk);
        this.pendingLength += chunk.byteLength;
        for (; ;) {
            if (this.bodyLength < 0) {
                const buffered = this.takeBuffered();
                const end = buffered.indexOf(HEADER_END);
                if (end < 0) {
                    this.keep(buffered);
                    return;
                }
                const header = buffered.toString("ascii", 0, end);
                const match = /Content-Length: *(\d+)/i.exec(header);
                if (!match) {
                    throw new Error(`No Content-Length in header: ${header}`);
                }
                this.bodyLength = parseInt(match[1]);
                this.keep(buffered.subarray(end + HEADER_END.byteLength));
            }
            if (this.pendingLength < this.bodyLength) {
                return;
            }
            const buffered = this.takeBuffered();
            const body = buffered.subarray(0, this.bodyLength);
            this.keep(buffered.subarray(this.bodyLength));
            this.bodyLength = -1;
            this.onMessage(body);
        }
    }

    private takeBuffered(): Buffer {
        return this.pending.length === 1 ? this.pending[0] : Buffer.concat(this.pending, this.pendingLength);
    }

    private keep(rest: Buffer): void {
        this.pending = rest.byteLength > 0 ? [rest] : [];
        this.pendingLength = rest.byteLength;
    }

    private onMessage(body: Buffer): void {
        if (body.byteLength <= SMALL_MESSAGE) {
            const message = JSON.parse(body.toString("utf8"));
            if (message.method === "GetObject") {
                this.onGetObject(JSON.stringify(message.id), message.params);
                return;
            }
            if (message.method === "AbortGetObject" && this.transferring(message.params?.id)) {
                // the worker's traversal stops at its next page, then the abort reaches its handler
                Atomics.store(this.control, OUT_STATE, ABORTED);
                Atomics.notify(this.control, OUT_STATE);
            } else if (message.method === undefined && typeof message.id === "string" && this.pulls.delete(message.id)) {
                this.deliverPage(body);
                return;
            }
        } else if (this.pulls.size > 0) {
            const id = this.pageResponseId(body);
            if (id !== undefined && this.pulls.delete(id)) {
                this.deliverPage(body);
                return;
            }
        }
        this.worker.write(frame(body));
    }

    private pageResponseId(body: Buffer): string | undefined {
        if (body.compare(PAGE_RESPONSE_PREFIX, 0, PAGE_RESPONSE_PREFIX.byteLength, 0, PAGE_RESPONSE_PREFIX.byteLength) === 0) {
            const end = body.indexOf(0x22, PAGE_RESPONSE_PREFIX.byteLength);
            return "p" + body.toString("ascii", PAGE_RESPONSE_PREFIX.byteLength, end);
        }
        // A peer that writes the id after the result is read the slow way
        const id = JSON.parse(body.toString("utf8")).id;
        return typeof id === "string" ? id : undefined;
    }

    private deliverPage(body: Buffer): void {
        if (this.tooLarge || Atomics.load(this.control, IN_STATE) !== EMPTY) {
            throw new Error("A page arrived before the worker took the previous one");
        }
        let fits: boolean;
        try {
            fits = growToFit(this.buffers.inbound, body.byteLength);
        } catch (e: any) {
            // the worker's pull fails with this rather than the main thread
            this.deliverPage(Buffer.from(JSON.stringify({error: {message: String(e?.message ?? e)}}), "utf8"));
            return;
        }
        if (!fits) {
            // The worker blocks while it waits for this page, so it allocates the larger buffer
            this.tooLarge = body;
            this.control[IN_LEN] = body.byteLength;
            Atomics.store(this.control, IN_STATE, TOO_SMALL);
            Atomics.notify(this.control, IN_STATE);
            return;
        }
        this.fill(body);
    }

    private fill(body: Buffer): void {
        body.copy(Buffer.from(this.buffers.inbound, 0, body.byteLength));
        this.control[IN_LEN] = body.byteLength;
        Atomics.store(this.control, IN_STATE, FULL);
        Atomics.notify(this.control, IN_STATE);
    }

    private transferring(objectId: string): boolean {
        return this.serving?.objectId === objectId && !this.serving.complete;
    }

    private onGetObject(id: string, params: { id: string, sourceFileType?: string }): void {
        if (this.transferring(params.id)) {
            this.serving!.waiting.push(id);
            this.respond();
        } else if (this.serving) {
            this.queuedServes.push({id, params});
        } else {
            this.startServe(id, params);
        }
    }

    private startServe(id: string, params: { id: string, sourceFileType?: string }): void {
        this.serving = {objectId: params.id, waiting: [id], complete: false};
        this.port.postMessage({t: "serve", params} satisfies ToWorker);
    }

    private respond(): void {
        const serving = this.serving!;
        if (!serving.ready || serving.waiting.length === 0) {
            return;
        }
        const id = serving.waiting.shift();
        const prefix = Buffer.from(`{"jsonrpc":"2.0","id":${id},"${serving.ready.member}":`, "utf8");
        const answer = Buffer.from(this.buffers.outbound, 0, this.control[OUT_LEN]);
        // copied out before the worker may overwrite the buffer with its next page
        const body = Buffer.concat([prefix, answer, Buffer.from("}")]);
        serving.complete = serving.ready.last;
        serving.ready = undefined;
        Atomics.store(this.control, OUT_STATE, EMPTY);
        Atomics.notify(this.control, OUT_STATE);
        this.output.write(frame(body));
    }

    private onWorkerMessage(m: ToMain): void {
        switch (m.t) {
            case "frame":
                this.output.write(m.bytes);
                break;
            case "pull": {
                const id = `p${this.nextPull++}`;
                this.pulls.add(id);
                this.output.write(frame(Buffer.from(JSON.stringify({
                    jsonrpc: "2.0",
                    id,
                    method: "GetObject",
                    params: {id: m.id, sourceFileType: m.sourceFileType}
                }), "utf8")));
                break;
            }
            case "answer":
                this.serving!.ready = m;
                this.respond();
                break;
            case "buffer":
                this.buffers[m.member] = m.buffer;
                if (m.member === "inbound" && this.tooLarge) {
                    const body = this.tooLarge;
                    this.tooLarge = undefined;
                    this.fill(body);
                }
                break;
            case "served": {
                this.serving = undefined;
                const next = this.queuedServes.shift();
                if (next) {
                    this.startServe(next.id, next.params);
                }
                break;
            }
        }
    }
}
