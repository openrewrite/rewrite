/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.maven.search;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.internal.MavenXmlMapper;
import org.openrewrite.maven.table.EffectiveMavenSettings;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.xml.tree.Xml;

import java.io.UncheckedIOException;
import java.util.regex.Pattern;

@Value
@EqualsAndHashCode(callSuper = false)
public class FindMavenSettings extends Recipe {
    private static final ObjectMapper SECRET_FREE_MAPPER = MavenXmlMapper.writeMapper().copy()
            .addMixIn(MavenSettings.Server.class, OmitPassword.class)
            .addMixIn(MavenSettings.Proxy.class, OmitPassword.class)
            .addMixIn(MavenSettings.HttpHeader.class, OmitValue.class);

    private static final Pattern URL_PASSWORD = Pattern.compile("(://[^/?#@:\\s<]*):[^/?#\\s<]*@");

    @Option(displayName = "Existence check only",
            description = "Only record that a maven settings file exists; do not include its contents.",
            required = false)
    @Nullable
    Boolean existenceCheckOnly;

    transient EffectiveMavenSettings settings = new EffectiveMavenSettings(this);

    String displayName = "Find effective maven settings";

    String description = "List the effective maven settings file for the current project. " +
            "Passwords and HTTP header values are left out.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                MavenResolutionResult mrr = getResolutionResult();
                MavenSettings effectiveSettings = MavenExecutionContextView.view(ctx).effectiveSettings(mrr);
                if (effectiveSettings != null) {
                    try {
                        settings.insertRow(ctx, new EffectiveMavenSettings.Row(
                                document.getSourcePath().toString(),
                                Boolean.TRUE.equals(existenceCheckOnly) ?
                                        "exists" :
                                        withoutSecrets(effectiveSettings)
                        ));
                    } catch (JsonProcessingException e) {
                        throw new UncheckedIOException(e);
                    }
                }
                return document;
            }
        };
    }

    private static String withoutSecrets(MavenSettings settings) throws JsonProcessingException {
        String xml = SECRET_FREE_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(settings);
        return URL_PASSWORD.matcher(xml).replaceAll("$1@");
    }

    private interface OmitPassword {
        @JsonIgnore
        String getPassword();
    }

    private interface OmitValue {
        @JsonIgnore
        String getValue();
    }
}
