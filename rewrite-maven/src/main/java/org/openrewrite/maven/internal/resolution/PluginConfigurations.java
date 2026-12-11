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
package org.openrewrite.maven.internal.resolution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import java.util.Iterator;
import java.util.Map;

/**
 * Converts a plugin's {@code <configuration>} between Maven's {@link Xpp3Dom} and the {@link JsonNode} that
 * {@link org.openrewrite.maven.tree.Plugin#getConfiguration()} holds. The JSON matches what Jackson reads from the
 * XML. Each child element becomes a field, repeated elements become an array, and attributes become plain fields.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class PluginConfigurations {

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    /** Converts a {@code <configuration>} element to an object of its children, or null when it is empty. */
    static @Nullable JsonNode toJson(@Nullable Object configuration) {
        if (!(configuration instanceof Xpp3Dom)) {
            return null;
        }
        Xpp3Dom dom = (Xpp3Dom) configuration;
        if (dom.getChildCount() == 0 && dom.getAttributeNames().length == 0) {
            return null;
        }
        return toObject(dom);
    }

    private static JsonNode toNode(Xpp3Dom element) {
        if (element.getChildCount() == 0 && element.getAttributeNames().length == 0) {
            String value = element.getValue();
            return value == null ? F.nullNode() : TextNode.valueOf(value.trim());
        }
        return toObject(element);
    }

    private static ObjectNode toObject(Xpp3Dom element) {
        ObjectNode object = F.objectNode();
        for (String attribute : element.getAttributeNames()) {
            object.set(attribute, TextNode.valueOf(element.getAttribute(attribute)));
        }
        for (Xpp3Dom child : element.getChildren()) {
            String name = child.getName();
            JsonNode value = toNode(child);
            JsonNode existing = object.get(name);
            if (existing == null) {
                object.set(name, value);
            } else if (existing.isArray()) {
                ((ArrayNode) existing).add(value);
            } else {
                ArrayNode array = F.arrayNode();
                array.add(existing);
                array.add(value);
                object.set(name, array);
            }
        }
        return object;
    }

    /** Converts a configuration {@link JsonNode} back to a {@code <configuration>} element. */
    static @Nullable Xpp3Dom toDom(@Nullable JsonNode configuration) {
        if (configuration == null || !configuration.isObject()) {
            return null;
        }
        Xpp3Dom root = new Xpp3Dom("configuration");
        appendChildren(root, (ObjectNode) configuration);
        return root;
    }

    private static void appendChildren(Xpp3Dom parent, ObjectNode object) {
        Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey().isEmpty()) {
                // Jackson keeps text beside child elements under an empty name. Maven ignores such text.
                continue;
            }
            JsonNode value = field.getValue();
            if (value.isArray()) {
                for (JsonNode element : value) {
                    parent.addChild(toDomElement(field.getKey(), element));
                }
            } else {
                parent.addChild(toDomElement(field.getKey(), value));
            }
        }
    }

    private static Xpp3Dom toDomElement(String name, JsonNode value) {
        Xpp3Dom element = new Xpp3Dom(name);
        if (value.isObject()) {
            appendChildren(element, (ObjectNode) value);
        } else if (!value.isNull()) {
            element.setValue(value.asText());
        }
        return element;
    }
}
