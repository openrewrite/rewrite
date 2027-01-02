/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.java.marker;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Value;
import lombok.With;
import org.openrewrite.Incubating;
import org.openrewrite.java.internal.rpc.JavaReceiver;
import org.openrewrite.java.internal.rpc.JavaSender;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.Marker;
import org.openrewrite.rpc.RpcCodec;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.UUID;

import static org.openrewrite.rpc.Reference.asRef;
import static org.openrewrite.rpc.Reference.getValueNonNull;

/**
 * On a {@link org.openrewrite.java.tree.J.Package}, the package's annotations as its {@code package-info} declares
 * them, so every source file of the package can see a default such as JSpecify's {@code @NullMarked}. Present only
 * when the package declares annotations.
 */
@Incubating(since = "8.134.0")
@Value
@With
public class PackageType implements Marker, RpcCodec<PackageType> {
    UUID id;

    JavaType.Package type;

    /**
     * @return The annotated package of this declaration, or null when its package declares no annotations. Prefer it
     * to reading the marker, since it ignores a marker left behind when a recipe such as {@code ChangePackage}
     * renamed the declaration.
     */
    public static JavaType.@Nullable Package find(J.@Nullable Package declaration) {
        if (declaration == null) {
            return null;
        }
        String name = declaration.getPackageName();
        return declaration.getMarkers().findFirst(PackageType.class)
                .map(PackageType::getType)
                .filter(type -> name.equals(type.getFullyQualifiedName()))
                .orElse(null);
    }

    @JsonCreator
    public PackageType(@JsonProperty("id") UUID id, @JsonProperty("type") JavaType.Package type) {
        this.id = id;
        this.type = type;
    }

    @Override
    public void rpcSend(PackageType after, RpcSendQueue q) {
        q.getAndSend(after, Marker::getId);
        q.getAndSend(after, m -> asRef(m.getType()), type -> new JavaSender().visitType(getValueNonNull(type), q));
    }

    @Override
    public PackageType rpcReceive(PackageType before, RpcReceiveQueue q) {
        return before
                .withId(q.receiveAndGet(before.getId(), UUID::fromString))
                .withType(q.receive(before.getType(), type -> (JavaType.Package) new JavaReceiver().visitType(type, q)));
    }
}
