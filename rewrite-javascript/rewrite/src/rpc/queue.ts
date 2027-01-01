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
import * as rpc from "vscode-jsonrpc/node";
import {emptyMarkers, Markers} from "../markers";
import {saveTrace, trace} from "./trace";
import {updateIfChanged} from "../util";
import {isRef, ReferenceMap} from "../reference";

const EMPTY_LIST: readonly never[] = Object.freeze([]);

// The queues read and write the stream in call order, so a codec or callback that is still running
// when it returns would have its fields land after its siblings'.
function requireSync<T>(result: T): T {
    if (result instanceof Promise) {
        throw new Error("RPC codecs and onChange callbacks must be synchronous, but one returned a Promise.");
    }
    return result;
}

/**
 * Interface representing an RPC codec that defines methods
 * for sending and receiving objects in an RPC communication.
 */
export interface RpcCodec<T> {
    /**
     * Creates a new instance of the object type with proper constructor defaults.
     * If not provided, a plain object `{kind: type}` will be created.
     *
     * @returns A new instance of the object type.
     */
    rpcNew?(): T;

    /**
     * Serializes and sends an object over an RPC send queue.
     *
     * @param after - The object to be sent.
     * @param q - The RPC send queue where the object will be enqueued.
     */
    rpcSend(after: T, q: RpcSendQueue): void;

    /**
     * Receives and deserializes an object from an RPC receive queue.
     *
     * @param before - The initial object state before deserialization.
     * @param q - The RPC receive queue where the object data is retrieved.
     * @returns The deserialized object.
     */
    rpcReceive(before: T, q: RpcReceiveQueue): T;
}

/**
 * Converts a type that has no {@link RpcCodec} on either side, and so travels as one inline value,
 * between its shape here and the one the peer's serializer gives it.
 */
export interface RpcValueCodec<T> {
    /**
     * @param value The value as the peer serialized it, with its `kind` and without its top-level serializer keys.
     */
    fromValue(value: any): T;

    toValue(after: T): any;
}

/**
 * A registry for managing RPC codecs based on object types.
 */
export class RpcCodecs {
    private static nonTreeCodecs = new Map<string, RpcCodec<any>>();

    private static valueCodecs = new Map<string, RpcValueCodec<any>>();

    /**
     * The first key is on sourceFileType and the second on object type
     */
    private static treeCodecs = new Map<string, Map<string, RpcCodec<any>>>();

    /**
     * Registers an RPC codec for a given type.
     *
     * @param type - The string identifier of the object type.
     * @param codec - The codec implementation to be registered.
     * @param sourceFileType The source file type of the source file containing (or will contain) this element.
     */
    static registerCodec(type: string, codec: RpcCodec<any>, sourceFileType?: string): void {
        if (sourceFileType) {
            let codecsForSourceFile = this.treeCodecs.get(sourceFileType);
            if (!codecsForSourceFile) {
                codecsForSourceFile = new Map<string, RpcCodec<any>>();
                this.treeCodecs.set(sourceFileType, codecsForSourceFile);
            }
            codecsForSourceFile.set(type, codec);
        } else {
            this.nonTreeCodecs.set(type, codec);
        }
    }

    /**
     * Retrieves the registered codec for a given type.
     *
     * @param type - The string identifier of the object type.
     * @param sourceFileType The source file type of the source file containing (or will contain) this element.
     * @returns The corresponding `RpcCodec`, or `undefined` if not found.
     */
    static forType(type: string, sourceFileType?: string): RpcCodec<any> | undefined {
        if (sourceFileType) {
            const treeCodec = this.treeCodecs.get(sourceFileType)?.get(type);
            return treeCodec || this.nonTreeCodecs.get(type);
        }
        return this.nonTreeCodecs.get(type);
    }

    static isSourceFileType(type: string): boolean {
        return this.treeCodecs.has(type);
    }

    static registerValueCodec(type: string, codec: RpcValueCodec<any>): void {
        this.valueCodecs.set(type, codec);
    }

    static valueCodecForType(type: string): RpcValueCodec<any> | undefined {
        return this.valueCodecs.get(type);
    }

    /**
     * Determines the appropriate codec for an instance based on its `kind` property.
     *
     * @param before - The object instance to find a codec for.
     * @param sourceFileType The source file type of the source file containing (or will contain) this element.
     * @returns The corresponding `RpcCodec`, or `undefined` if no matching codec is found.
     */
    static forInstance(before: any, sourceFileType?: string): RpcCodec<any> | undefined {
        if (before !== undefined && before !== null && typeof before === "object" && "kind" in before) {
            return RpcCodecs.forType(before["kind"] as string, sourceFileType);
        }
    }
}

export class RpcSendQueue {
    private q: RpcObjectData[] = [];

    private before?: any;

    constructor(private readonly refs: ReferenceMap,
                private sourceFileType: string | undefined,
                private readonly trace: boolean) {
    }

    generate(after: any, before: any): RpcObjectData[] {
        // A recipe may change the source file type
        const afterType = after?.kind;
        if (typeof afterType === "string" && RpcCodecs.isSourceFileType(afterType)) {
            this.sourceFileType = afterType;
        }
        this.send(after, before);

        const result = this.q;
        result.push({state: RpcObjectState.END_OF_OBJECT});

        this.q = [];
        if (this.drain) {
            this.drain.sink(result);
            return [];
        }
        return result;
    }

    /**
     * Send a bare list (no enclosing object) and return the complete batch terminated by
     * END_OF_OBJECT. Used by self-contained responses like DependencyTypes, where the peer
     * drains one list of ref-deduplicated elements rather than a tree.
     */
    generateList<T>(after: T[] | undefined,
                          id: (value: T) => any,
                          onChange: (value: T) => any): RpcObjectData[] {
        this.sendList(after, undefined, id, onChange);
        return this.finish();
    }

    /**
     * Terminate a hand-composed batch: append END_OF_OBJECT and return the accumulated data,
     * resetting the queue. Lets a caller emit several {@link sendList}s into one stream that the
     * peer drains as consecutive lists (e.g. DependencyTypes sends its FQN list then its type list).
     */
    finish(): RpcObjectData[] {
        const result = this.q;
        result.push({state: RpcObjectState.END_OF_OBJECT});
        this.q = [];
        return result;
    }

    private drain?: { batchSize: number, sink: (page: RpcObjectData[]) => void };

    /**
     * Hands each full page to `sink` while the object is still being traversed, so the sender holds
     * one page at a time. {@link generate} then hands over the final page and returns an empty batch.
     */
    drainEvery(batchSize: number, sink: (page: RpcObjectData[]) => void): this {
        this.drain = {batchSize, sink};
        return this;
    }

    private put(d: RpcObjectData): void {
        if (this.trace) {
            d.trace = trace("Sender");
        }
        this.q.push(d);
        if (this.drain && this.q.length >= this.drain.batchSize) {
            const page = this.q;
            this.q = [];
            this.drain.sink(page);
        }
    }

    getAndSend<T, U>(parent: T,
                     value: (parent: T) => U | undefined,
                     onChange?: (value: U) => any): void {
        const after = value(parent);
        const before = this.before === undefined ? undefined : value(this.before as T);
        return this.send(after, before, onChange && (() => onChange(after!)));
    }

    getAndSendList<T, U>(parent: T,
                         values: (parent: T) => U[] | undefined,
                         id: (value: U) => any,
                         onChange?: (value: U) => any): void {
        const after = values(parent);
        const before = this.before === undefined ? undefined : values(this.before as T);
        return this.sendList(after, before, id, onChange);
    }

    send<T>(after: T | undefined, before: T | undefined, onChange?: (() => any)): void {
        return saveTrace(this.trace, () => {
            // The peer has a single absent value, and an ADD that carries nothing is not one it can decode.
            if (after === null) {
                after = undefined;
            }
            if (before === null) {
                before = undefined;
            }
            if (before === after) {
                this.put({state: RpcObjectState.NO_CHANGE});
            } else if (before === undefined || (after !== undefined && this.typesAreDifferent(after, before))) {
                // Treat as ADD when before is undefined OR types differ (it's a new object, not a change)
                this.add(after, onChange);
            } else if (after === undefined) {
                this.put({state: RpcObjectState.DELETE});
            } else if (isRef(after)) {
                // A ref-deduplicated slot is resolved by the receiver against a persistent cache whose
                // instance may be aliased by any number of other slots and source files. A CHANGE would
                // be applied to that shared instance in place, corrupting every alias, so the new value
                // is re-added instead; the refs map collapses repeats of it into ref-only ADDs.
                this.add(after, onChange);
            } else {
                let afterCodec = onChange ? undefined : RpcCodecs.forInstance(after, this.sourceFileType);
                this.put(this.valueMessage(RpcObjectState.CHANGE, after, !onChange && !afterCodec));
                this.doChange(after, before, onChange, afterCodec);
            }
        });
    }

    sendList<T>(after: T[] | undefined,
                before: T[] | undefined,
                id: (value: T) => any,
                onChange?: (value: T) => any): void {
        return this.send(after, before, () => {
            if (!after) {
                throw new Error("A DELETE event should have been sent.");
            }

            const positions = this.putListPositions(after, before, id);

            for (let i = 0; i < after.length; i++) {
                const anAfter = after[i];
                const beforePos = positions === undefined ? -1 : positions[i];
                const onChangeRun = onChange ? () => onChange(anAfter) : undefined;
                if (beforePos !== -1 && before![beforePos] === anAfter) {
                    this.put({state: RpcObjectState.NO_CHANGE});
                } else if (anAfter === undefined || anAfter === null) {
                    this.put({state: RpcObjectState.DELETE});
                } else if (beforePos === -1) {
                    this.add(anAfter, onChangeRun);
                } else {
                    const aBefore = before![beforePos];
                    if (isRef(anAfter) || this.typesAreDifferent(anAfter, aBefore)) {
                        // Type changed - treat as ADD. Ref-deduplicated items are also always
                        // re-added rather than CHANGEd (see send()).
                        this.add(anAfter, onChangeRun);
                    } else {
                        const afterCodec = onChangeRun ? undefined : RpcCodecs.forInstance(anAfter, this.sourceFileType);
                        // Without an onChange callback or codec, no property messages follow, so the
                        // value must travel inline (as in send()) or the receiver keeps the stale element
                        this.put(this.valueMessage(RpcObjectState.CHANGE, anAfter, !onChangeRun && !afterCodec));
                        this.doChange(anAfter, aBefore, onChangeRun, afterCodec);
                    }
                }
            }
        });
    }

    /**
     * Emits the positions message and returns the same positions for the caller to walk,
     * or undefined when every element is new.
     */
    private putListPositions<T>(after: T[],
                                before: T[] | undefined,
                                id: (value: T) => any): number[] | undefined {
        if (!before || before.length === 0) {
            // Every element is an addition, so the positions are a constant that needs
            // neither an index map nor a key computed per element.
            this.put({state: RpcObjectState.CHANGE, value: new Array(after.length).fill(-1)});
            return undefined;
        }
        const beforeIdx = new Map<any, number>();
        for (let i = 0; i < before.length; i++) {
            beforeIdx.set(id(before[i]), i);
        }
        const positions: number[] = [];
        for (const t of after) {
            const beforePos = beforeIdx.get(id(t));
            positions.push(beforePos === undefined ? -1 : beforePos);
        }
        this.put({state: RpcObjectState.CHANGE, value: positions});
        return positions;
    }

    private add(after: any, onChange: (() => any) | undefined): void {
        let ref: number | undefined;
        if (isRef(after)) {
            ref = this.refs.get(after);
            if (ref !== undefined) {
                this.put({
                    state: RpcObjectState.ADD,
                    ref
                });
                return;
            }
            ref = this.refs.create(after);
        }
        let afterCodec = onChange ? undefined : RpcCodecs.forInstance(after, this.sourceFileType);
        this.put({
            ...this.valueMessage(RpcObjectState.ADD, after, !onChange && !afterCodec),
            valueType: this.getValueType(after),
            ref: ref
        });
        this.doChange(after, undefined, onChange, afterCodec);
    }

    // An inline value carries its type even in a CHANGE, as the peer needs it to decode the value
    private valueMessage(state: RpcObjectState, after: any, inline: boolean): RpcObjectData {
        if (!inline) {
            return {state};
        }
        const valueType = this.getValueType(after);
        const valueCodec = valueType === undefined ? undefined : RpcCodecs.valueCodecForType(valueType);
        return {state, valueType, value: valueCodec ? valueCodec.toValue(after) : after};
    }

    private doChange(after: any, before: any, onChange?: () => void, afterCodec?: RpcCodec<any>): void {
        const lastBefore = this.before;
        this.before = before;
        try {
            if (onChange) {
                if (after !== undefined) {
                    requireSync(onChange());
                }
            } else if (afterCodec) {
                requireSync(afterCodec.rpcSend(after, this));
            }
        } finally {
            this.before = lastBefore;
        }
    }

    private typesAreDifferent(after: any, before: any): boolean {
        const afterKind = after !== undefined && after !== null && typeof after === "object" ? after["kind"] : undefined;
        const beforeKind = before !== undefined && before !== null && typeof before === "object" ? before["kind"] : undefined;
        return afterKind !== undefined && beforeKind !== undefined && afterKind !== beforeKind;
    }

    private getValueType(after?: any): string | undefined {
        if (after !== undefined && after !== null && typeof after === "object" && "kind" in after) {
            return after["kind"];
        }
    }
}

/**
 * Collapses repeated strings decoded from RPC messages to a single instance. Shared across every
 * {@link RpcReceiveQueue} of a connection so the same discriminators, enum values and whitespace
 * are deduplicated across the whole run rather than only within one received object.
 */
export class StringInternTable {
    private readonly strings = new Map<string, string>();

    constructor(private readonly maxEntries = 1 << 16,
                private readonly maxValueLength = 200) {
    }

    /**
     * Interns a `kind`/`valueType` discriminator. This set is bounded by the number of LST node
     * types, so it is always interned and never subject to the cap.
     */
    internType(value: string): string {
        const existing = this.strings.get(value);
        if (existing !== undefined) {
            return existing;
        }
        this.strings.set(value, value);
        return value;
    }

    /**
     * Interns a scalar string value, which is unbounded in principle. Only short strings are
     * interned (whitespace and short tokens dominate the duplication), and the table stops growing
     * at a cap so it can never turn into a leak; past either limit the original is returned as-is.
     */
    internValue(value: string): string {
        if (value.length > this.maxValueLength) {
            return value;
        }
        const existing = this.strings.get(value);
        if (existing !== undefined) {
            return existing;
        }
        if (this.strings.size >= this.maxEntries) {
            return value;
        }
        this.strings.set(value, value);
        return value;
    }

    clear(): void {
        this.strings.clear();
    }

    get size(): number {
        return this.strings.size;
    }
}

// Java's serializer names the class and numbers the object inside the value; the kind already says the first.
function withoutSerializerKeys(value: any): any {
    if (value === null || typeof value !== "object") {
        return value;
    }
    const {"@c": _class, "@ref": _ref, ...fields} = value;
    return fields;
}

export class RpcReceiveQueue {
    private batch: readonly RpcObjectData[] = EMPTY_LIST;
    private batchIndex = 0;
    private recorded: number[] = [];
    private rootReceived = false;

    /**
     * @param pages every page of the transfer, in order
     */
    constructor(private readonly refs: Map<number, any>,
                private sourceFileType: string | undefined,
                pages: (readonly RpcObjectData[] | undefined)[] | (() => readonly RpcObjectData[]),
                private readonly logger: rpc.Logger | undefined,
                private readonly trace: boolean,
                private readonly internedStrings: StringInternTable = new StringInternTable()) {
        if (typeof pages === "function") {
            this.nextPage = pages;
        } else {
            let pageIndex = 0;
            this.nextPage = () => {
                if (pageIndex >= pages.length) {
                    throw new Error("Unexpected end of RPC data");
                }
                const page = pages[pageIndex]!;
                // A consumed page is released so a transfer holds the tree it has built plus one page
                pages[pageIndex++] = undefined;
                return page;
            };
        }
    }

    private readonly nextPage: () => readonly RpcObjectData[];

    private record(ref: number, value: any): void {
        this.refs.set(ref, value);
        this.recorded.push(ref);
    }

    /**
     * Drops the refs this transfer defined, for when it could not be read to its end and the
     * sender is about to forget them too.
     * @internal
     */
    forgetRefs(): void {
        for (const ref of this.recorded) {
            this.refs.delete(ref);
        }
        this.recorded = [];
    }

    /**
     * @internal
     */
    take(): RpcObjectData {
        while (this.batchIndex >= this.batch.length) {
            // Every object the sender emits is terminated by END_OF_OBJECT, so reading on
            // after one means the receiver asked for a field the sender never sent.
            if (this.batch[this.batchIndex - 1]?.state === RpcObjectState.END_OF_OBJECT) {
                throw new Error("Read past END_OF_OBJECT: the sender and receiver disagree on this object's shape.");
            }
            // A batch is read through an index, which keeps draining it linear in its length.
            // Array.shift() copies the remaining elements on every call.
            this.batch = this.nextPage();
            this.batchIndex = 0;
        }
        return this.batch[this.batchIndex++]!;
    }

    receiveMarkers(markers?: Markers): Markers {
        if (markers === undefined) {
            markers = emptyMarkers;
        }
        return this.receive(markers, m => {
            return saveTrace(this.trace, () => {
                const id = this.receive(m.id);
                const markerList = (this.receiveList(m.markers))!;
                if (markerList.length === 0) {
                    return emptyMarkers;
                }
                return updateIfChanged(markers!, {id, markers: markerList});
            })
        })
    }

    receive<T extends any | undefined>(
        before: T | undefined,
        onChange?: (before: T) => T | undefined
    ): T {
        // Tracing is a debugging feature, and the closure is allocated on every
        // call to decide not to use it; this runs once per field of every tree.
        if (this.trace) {
            return saveTrace(true, () => this.receiveImpl(before, onChange));
        }
        return this.receiveImpl(before, onChange);
    }

    private receiveImpl<T extends any | undefined>(
        before: T | undefined,
        onChange?: (before: T) => T | undefined
    ): T {
        const message = this.take();
        RpcObjectData.logTrace(message, this.trace, this.logger);
        if (!this.rootReceived) {
            this.rootReceived = true;
            // A recipe may change the source file type
            const rootType = message.state === RpcObjectState.ADD ? message.valueType : (before as any)?.kind;
            if (typeof rootType === "string" && RpcCodecs.isSourceFileType(rootType)) {
                this.sourceFileType = rootType;
            }
        }
        let ref: number | undefined;
        switch (message.state) {
            case RpcObjectState.NO_CHANGE:
                return before!;
            case RpcObjectState.DELETE:
                return undefined as T;
            case RpcObjectState.ADD:
                ref = message.ref;
                if (ref !== undefined && message.valueType === undefined && message.value === undefined) {
                    // This is a pure reference to an existing object
                    if (this.refs.has(ref)) {
                        return this.refs.get(ref);
                    } else {
                        throw new Error(`Received a reference to an object that was not previously sent: ${ref}`);
                    }
                } else {
                    // This is either a new object or a forward declaration with ref
                    before = message.valueType === undefined ?
                        message.value :
                        this.newObj(message.valueType);
                    if (ref !== undefined) {
                        // For an object like JavaType that we will mutate in place rather than using
                        // immutable updates because of its cyclic nature, the before instance will ultimately
                        // be the same as the after instance below.
                        this.record(ref, before);
                    }
                }
            // Intentional fall-through...
            case RpcObjectState.CHANGE:
                let after;
                let codec;
                if (onChange) {
                    after = requireSync(onChange(before!));
                } else if ((codec = RpcCodecs.forInstance(before, this.sourceFileType))) {
                    after = requireSync(codec.rpcReceive(before, this));
                } else if (message.value !== undefined) {
                    after = message.valueType ?
                        this.inlineValue(message.valueType, message.value) :
                        typeof message.value === "string" ? this.internedStrings.internValue(message.value) : message.value;
                } else if (message.state === RpcObjectState.ADD && message.valueType) {
                    throw new Error(
                        `No RPC codec registered on the TypeScript side for '${message.valueType}'. ` +
                        `The Java side has a codec and sent property messages that will not be consumed, ` +
                        `causing RPC queue desynchronization.`
                    );
                } else {
                    after = before;
                }
                if (ref !== undefined) {
                    this.record(ref, after);
                }
                return after;
            default:
                throw new Error(`Unknown state type ${message.state}`);
        }
    }

    /**
     * Receives a list slot the model declares non-optional, reading an absent list as empty. A peer
     * holds null for such a slot in an LST deserialized before the slot existed.
     */
    receiveListDefined<T>(
        before: T[] | undefined,
        onChange?: (before: T) => T | undefined
    ): T[] {
        return (this.receiveList(before, onChange)) ?? (EMPTY_LIST as unknown as T[]);
    }

    receiveList<T>(
        before: T[] | undefined,
        onChange?: (before: T) => T | undefined
    ): T[] | undefined {
        // Tracing is a debugging feature, and the closure is allocated on every
        // call to decide not to use it; this runs once per field of every tree.
        if (this.trace) {
            return saveTrace(true, () => this.receiveListImpl(before, onChange));
        }
        return this.receiveListImpl(before, onChange);
    }

    private receiveListImpl<T>(
        before: T[] | undefined,
        onChange?: (before: T) => T | undefined
    ): T[] | undefined {
        const message = this.take();
        RpcObjectData.logTrace(message, this.trace, this.logger);
        switch (message.state) {
            case RpcObjectState.NO_CHANGE:
                return before;
            case RpcObjectState.DELETE:
                return undefined;
            case RpcObjectState.ADD:
                before = [];
            // Intentional fall-through...
            case RpcObjectState.CHANGE:
                // The next message should be a CHANGE with a list of positions
                const d = this.take();
                const positions = d.value as number[];
                if (!positions) {
                    throw new Error(`Expected positions array but got: ${JSON.stringify(d)}`);
                }
                if (positions.length === 0) {
                    return EMPTY_LIST as unknown as T[];
                }
                const after: T[] = new Array(positions.length);
                for (let i = 0; i < positions.length; i++) {
                    const beforeIdx = positions[i];
                    const b: T = (beforeIdx >= 0 ? before![beforeIdx] as T : undefined) as T;
                    after[i] = this.receive<T>(b, onChange);
                }
                return after;
            default:
                throw new Error(`${message.state} is not supported for lists.`);
        }
    }

    private inlineValue(valueType: string, value: any): any {
        const kind = this.internedStrings.internType(valueType);
        const valueCodec = RpcCodecs.valueCodecForType(kind);
        const typed = {kind, ...withoutSerializerKeys(value)};
        return valueCodec ? valueCodec.fromValue(typed) : typed;
    }

    private newObj<T>(type: string): T {
        const codec = RpcCodecs.forType(type, this.sourceFileType);
        if (codec?.rpcNew) {
            return codec.rpcNew();
        }
        return {kind: this.internedStrings.internType(type)} as T;
    }
}

/**
 * Refer to RpcObjectData.java for a description of these fields.
 */
export interface RpcObjectData {
    state: RpcObjectState
    valueType?: string
    value?: any
    ref?: number
    trace?: string
}

export namespace RpcObjectData {
    export function logTrace(message: RpcObjectData, enabled: boolean, logger: rpc.Logger | undefined): void {
        if (enabled && logger && message.trace) {
            const sendTrace = message.trace;
            delete message.trace;
            logger.info(`${JSON.stringify(message)}`);
            logger.info(`  ${sendTrace || 'No sender trace'}`);
            logger.info(`  ${trace("Receiver") || 'No receiver trace'}`);
        }
    }
}

export enum RpcObjectState {
    NO_CHANGE = "NO_CHANGE",
    ADD = "ADD",
    DELETE = "DELETE",
    CHANGE = "CHANGE",
    END_OF_OBJECT = "END_OF_OBJECT"
}
