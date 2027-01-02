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
import {Marker} from "../markers";
import {J} from "./tree";
import {RpcCodecs, RpcReceiveQueue, RpcSendQueue} from "../rpc";
import {updateIfChanged} from "../util";
// The `RpcCodec` for `J.Space` is registered in the `rpc` module.
import {spaceRef} from "./rpc";

declare module "./tree" {
    namespace J {
        export const Markers: {
            readonly Semicolon: "org.openrewrite.java.marker.Semicolon";
            readonly TrailingComma: "org.openrewrite.java.marker.TrailingComma";
            readonly OmitParentheses: "org.openrewrite.java.marker.OmitParentheses";
            readonly DimensionAnnotations: "org.openrewrite.java.marker.DimensionAnnotations";
        };
    }
}

// At runtime actually attach it to J
(J as any).Markers = {
    Semicolon: "org.openrewrite.java.marker.Semicolon",
    TrailingComma: "org.openrewrite.java.marker.TrailingComma",
    OmitParentheses: "org.openrewrite.java.marker.OmitParentheses",
    DimensionAnnotations: "org.openrewrite.java.marker.DimensionAnnotations"
} as const;

export interface Semicolon extends Marker {
    readonly kind: typeof J.Markers.Semicolon;
}

export interface TrailingComma extends Marker {
    readonly kind: typeof J.Markers.TrailingComma;
    readonly suffix: J.Space;
}

export interface OmitParentheses extends Marker {
    readonly kind: typeof J.Markers.OmitParentheses;
}

/**
 * The annotations in front of an array's brackets that aren't part of a type, as in `new int @A [2]` in Java.
 */
export interface DimensionAnnotations extends Marker {
    readonly kind: typeof J.Markers.DimensionAnnotations;
    readonly annotations: J.Annotation[];
}

// Register codecs for all Java markers with additional properties
RpcCodecs.registerCodec(J.Markers.TrailingComma, {
    rpcReceive(before: TrailingComma, q: RpcReceiveQueue): TrailingComma {
        return updateIfChanged(before, {
            id: q.receive(before.id),
            suffix: q.receive(before.suffix),
        });
    },

    rpcSend(after: TrailingComma, q: RpcSendQueue): void {
        q.getAndSend(after, a => a.id);
        q.getAndSend(after, a => spaceRef(a.suffix));
    }
});

RpcCodecs.registerCodec(J.Markers.DimensionAnnotations, {
    rpcReceive(before: DimensionAnnotations, q: RpcReceiveQueue): DimensionAnnotations {
        return updateIfChanged(before, {
            id: q.receive(before.id),
            annotations: q.receiveListDefined(before.annotations),
        });
    },

    rpcSend(after: DimensionAnnotations, q: RpcSendQueue): void {
        q.getAndSend(after, a => a.id);
        q.getAndSendList(after, a => a.annotations, a => a.id);
    }
});

/**
 * Registers an RPC codec for any marker without additional properties.
 */
export function registerMarkerCodec<M extends Marker>(
    kind: M["kind"]
) {
    RpcCodecs.registerCodec(kind, {
        rpcReceive(before: M, q: RpcReceiveQueue): M {
            return updateIfChanged(before, {
                id: q.receive(before.id),
            } as Partial<M>);
        },

        rpcSend(after: M, q: RpcSendQueue): void {
            q.getAndSend(after, a => a.id);
        }
    });
}

registerMarkerCodec(J.Markers.Semicolon);
registerMarkerCodec(J.Markers.OmitParentheses);
