/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.rpc;

import lombok.Value;
import lombok.With;
import org.junit.jupiter.api.Test;
import org.openrewrite.marker.Marker;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;

/**
 * Two languages registered in {@code META-INF/services}: one has a codec for a marker both use,
 * which also has a codec of its own. The other has codecs only for its own trees.
 */
class DynamicDispatchRpcCodecTest {
    private static final String WITH_SHARED_CODEC = "test.WithSharedCodec$SourceFile";
    private static final String WITHOUT_SHARED_CODEC = "test.WithoutSharedCodec$SourceFile";

    @Test
    void aLanguageUsesItsOwnCodecForASharedMarker() {
        SharedMarker marker = new SharedMarker(randomId());
        assertThat(RpcCodec.forInstance(marker, WITH_SHARED_CODEC)).isInstanceOf(SharedMarkerCodec.class);
    }

    @Test
    void aLanguageWithNoCodecForASharedMarkerUsesTheMarkersOwn() {
        SharedMarker marker = new SharedMarker(randomId());
        assertThat(DynamicDispatchRpcCodec.<SharedMarker>getCodec(marker, WITHOUT_SHARED_CODEC)).isNull();
        assertThat(RpcCodec.forInstance(marker, WITHOUT_SHARED_CODEC)).isSameAs(marker);
    }

    @Test
    void aTreeOfAnotherLanguageFindsThatLanguagesCodec() {
        // such as a source a recipe converted to plain text
        OwnTree tree = new OwnTree() {
        };
        assertThat(RpcCodec.forInstance(tree, WITH_SHARED_CODEC)).isInstanceOf(OwnTreeCodec.class);
    }

    @Test
    void aNameNoCodecIsRegisteredUnderSearchesEveryLanguage() {
        // such as the class name of a proxy, which can arrive from a remote
        SharedMarker marker = new SharedMarker(randomId());
        assertThat(RpcCodec.forInstance(marker, "test.Lazy_SourceFile")).isInstanceOf(SharedMarkerCodec.class);
    }

    @Value
    @With
    public static class SharedMarker implements Marker, RpcCodec<SharedMarker> {
        UUID id;

        @Override
        public void rpcSend(SharedMarker after, RpcSendQueue q) {
            q.getAndSend(after, Marker::getId);
        }

        @Override
        public SharedMarker rpcReceive(SharedMarker before, RpcReceiveQueue q) {
            return before.withId(q.receiveAndGet(before.getId(), UUID::fromString));
        }
    }

    public interface OwnTree {
    }

    public static class SharedMarkerCodec extends DynamicDispatchRpcCodec<SharedMarker> {
        @Override
        public String getSourceFileType() {
            return WITH_SHARED_CODEC;
        }

        @Override
        public Class<? extends SharedMarker> getType() {
            return SharedMarker.class;
        }

        @Override
        public void rpcSend(SharedMarker after, RpcSendQueue q) {
            after.rpcSend(after, q);
        }

        @Override
        public SharedMarker rpcReceive(SharedMarker before, RpcReceiveQueue q) {
            return before.rpcReceive(before, q);
        }
    }

    public static class OwnTreeCodec extends DynamicDispatchRpcCodec<OwnTree> {
        @Override
        public String getSourceFileType() {
            return WITHOUT_SHARED_CODEC;
        }

        @Override
        public Class<? extends OwnTree> getType() {
            return OwnTree.class;
        }

        @Override
        public void rpcSend(OwnTree after, RpcSendQueue q) {
        }

        @Override
        public OwnTree rpcReceive(OwnTree before, RpcReceiveQueue q) {
            return before;
        }
    }
}
