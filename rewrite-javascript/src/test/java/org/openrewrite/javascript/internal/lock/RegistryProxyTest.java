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
package org.openrewrite.javascript.internal.lock;

import com.sun.net.httpserver.HttpServer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.javascript.NodeRegistry;
import org.openrewrite.javascript.internal.LockFileRegeneration.Request;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.npm.NpmOptions;
import org.openrewrite.javascript.internal.lock.npm.NpmReleases;
import org.openrewrite.javascript.internal.registry.Environment;
import org.openrewrite.javascript.internal.registry.NodeRegistries;
import org.openrewrite.javascript.internal.registry.NodeRegistryException;
import org.openrewrite.javascript.internal.registry.NpmRegistryClient;
import org.openrewrite.javascript.marker.NodeResolutionResult.Npmrc;
import org.openrewrite.javascript.marker.NodeResolutionResult.NpmrcScope;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryProxyTest {
    private static final Map<String, String> WORKER = Map.of(
            "HTTP_PROXY", "http://127.0.0.1:3128", "HTTPS_PROXY", "http://127.0.0.1:3128",
            "http_proxy", "http://127.0.0.1:3128", "https_proxy", "http://127.0.0.1:3128");

    @ParameterizedTest
    @ValueSource(strings = {"npm", "pnpm", "yarn1", "bun"})
    void theEnvironmentProxyIsBound(String manager) {
        BindableSender sender = new BindableSender();
        regenerate(manager, sender, WORKER, "https://registry.invalid/");
        sender.assertRoutedTo(3128);
    }

    @ParameterizedTest
    @ValueSource(strings = {"npm", "pnpm", "yarn1", "yarn4", "bun"})
    void aSenderThatCannotBindIsRefusedBeforeAnyRequest(String manager) {
        AtomicInteger sent = new AtomicInteger();
        Result result = regenerate(manager, r -> {
            sent.incrementAndGet();
            throw new IllegalStateException("a direct request escaped the proxy");
        }, "yarn4".equals(manager) ? Map.of("YARN_HTTPS_PROXY", "http://127.0.0.1:3128") : WORKER, "https://registry.invalid/");
        assertThat(sent).hasValue(0);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("withProxySelector").doesNotContain("3128");
    }

    @Test
    void yarnBerryBindsItsOwnVariable() {
        BindableSender sender = new BindableSender();
        regenerate("yarn4", sender, Map.of("YARN_HTTPS_PROXY", "http://127.0.0.1:3128", "NO_PROXY", "registry.invalid"),
                "https://registry.invalid/");
        sender.assertRoutedTo(3128);
    }

    @Test
    void yarnBerryIgnoresTheStandardVariables() {
        BindableSender sender = new BindableSender();
        regenerate("yarn4", sender, WORKER, "https://registry.invalid/");
        assertThat(sender.urls).isNotEmpty();
        assertThat(sender.routes).isEmpty();
    }

    @Test
    void yarnBerryStillRefusesPerHostNetworkSettings() {
        BindableSender sender = new BindableSender();
        Result result = regenerate("yarn4", null, new NpmRegistryClient(sender), Map.of(), "https://registry.invalid/",
                Map.of(".yarnrc.yml", "npmRegistryServer: https://registry.invalid/\n" +
                                      "networkSettings:\n  \"registry.invalid\":\n    httpsProxy: \"http://127.0.0.1:3128\"\n"));
        assertThat(sender.urls).isEmpty();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("network policy").doesNotContain("3128");
    }

    @Test
    void aProjectCannotExpandTheHostsProxyVariables() {
        BindableSender sender = new BindableSender();
        // Releases from 11.5.3 leave such a registry out whatever the environment holds, which would hide an expansion.
        Result result = regenerate("pnpm", "11.5.2", new NpmRegistryClient(sender), WORKER,
                "https://registry.invalid/${HTTPS_PROXY}/");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("${HTTPS_PROXY} in the configuration").doesNotContain("3128");
        assertThat(sender.urls).isEmpty();
    }

    private static Result regenerate(String manager, HttpSender sender, Map<String, String> system, String registry) {
        return regenerate(manager, null, new NpmRegistryClient(sender), system, registry);
    }

    private static Result regenerate(String manager, @Nullable String managerVersion, NpmRegistryClient client,
                                     Map<String, String> system, String registry) {
        return regenerate(manager, managerVersion, client, system, registry, Map.of());
    }

    /** {@code extraFiles} are added beside the manifest, replacing a generated file of the same name. */
    private static Result regenerate(String manager, @Nullable String managerVersion, NpmRegistryClient client,
                                     Map<String, String> system, String registry, Map<String, String> extraFiles) {
        Request.RequestBuilder request = Request.builder()
                .packageJson("{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"dependencies\":{\"@proxy-control/synthetic\":\"1.0.0\"}}")
                .packageJsonPath(Paths.get("package.json"));
        PackageManager packageManager;
        String version;
        Port port;
        switch (manager) {
            case "npm":
                packageManager = PackageManager.Npm;
                version = "11.19.1";
                port = NpmInputs.PORT;
                request.packageManagerFile(Paths.get(".npmrc"), "registry=" + registry + "\n")
                        .lock("{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"proxy-control\",\"version\":\"1.0.0\"}}}");
                break;
            case "pnpm":
                packageManager = PackageManager.Pnpm;
                version = "11.10.0";
                port = PnpmInputs.PORT;
                request.packageManagerFile(Paths.get(".npmrc"), "registry=" + registry + "\n")
                        .packageManagerFile(Paths.get("pnpm-workspace.yaml"), "packages:\n  - .\nminimumReleaseAge: 0\n")
                        .lock("lockfileVersion: '9.0'\nsettings:\n  autoInstallPeers: true\n  excludeLinksFromLockfile: false\nimporters:\n  .: {}\n");
                break;
            case "yarn1":
                packageManager = PackageManager.YarnClassic;
                version = "1.22.22";
                port = YarnClassicInputs.PORT;
                request.packageManagerFile(Paths.get(".npmrc"), "registry=" + registry + "\n")
                        .lock("# yarn lockfile v1\n");
                break;
            case "yarn4":
                packageManager = PackageManager.YarnBerry;
                version = "4.17.0";
                port = YarnBerryInputs.PORT;
                request.packageManagerFile(Paths.get(".yarnrc.yml"), "npmRegistryServer: " + registry + "\nunsafeHttpWhitelist: [registry.invalid]\n")
                        .lock("__metadata:\n  version: 8\n  cacheKey: 10c0\n");
                break;
            case "bun":
                packageManager = PackageManager.Bun;
                version = "1.3.14";
                port = BunInputs.PORT;
                request.packageManagerFile(Paths.get(".npmrc"), "registry=" + registry + "\n")
                        .lock("{\"lockfileVersion\":1,\"workspaces\":{\"\":{\"name\":\"proxy-control\"}},\"packages\":{}}");
                break;
            default:
                throw new IllegalArgumentException(manager);
        }
        if (managerVersion != null) {
            version = managerVersion;
        }
        extraFiles.forEach((name, contents) -> request.packageManagerFile(Paths.get(name), contents));
        Environment environment = new Environment() {
            public String getenv(String name) { return system.get(name); }
            public Path userHome() { return Paths.get("/nonexistent-registry-proxy-test"); }
            public String osName() { return "Linux"; }
        };
        HostInputs host = HostInputs.builder().now(Instant.EPOCH).system(environment)
                .packageManager(packageManager).packageManagerVersion(version).build();
        try {
            return port.regenerate(LockDirectory.of(request.build()), host, client);
        } catch (NodeRegistryException e) {
            return Result.failure(LockOnlyInstall.failure(e));
        }
    }

    private static final class BindableSender implements HttpSender {
        final List<Proxy> routes = new ArrayList<>();
        final List<String> urls = new ArrayList<>();
        private ProxySelector selector;

        @Override
        public HttpSender withProxySelector(ProxySelector selector) {
            this.selector = selector;
            return this;
        }

        @Override
        public Response send(Request request) {
            urls.add(request.getUrl().toString());
            if (selector != null) {
                routes.addAll(selector.select(URI.create(request.getUrl().toString())));
            }
            throw new IllegalStateException("the sender sends nothing");
        }

        void assertRoutedTo(int port) {
            assertThat(routes).isNotEmpty().allSatisfy(route ->
                    assertThat(((InetSocketAddress) route.address()).getPort()).isEqualTo(port));
        }
    }

    @ParameterizedTest
    @CsvSource({"yarn1,NODE_EXTRA_CA_CERTS", "yarn1,SSL_CERT_FILE", "yarn1,SSL_CERT_DIR",
            "yarn4,NODE_EXTRA_CA_CERTS", "yarn4,SSL_CERT_FILE", "yarn4,SSL_CERT_DIR",
            "bun,NODE_EXTRA_CA_CERTS", "bun,SSL_CERT_FILE", "bun,SSL_CERT_DIR"})
    void certificateVariablesAloneDoNotRefuse(String manager, String variable) {
        BindableSender sender = new BindableSender();
        Result result = regenerate(manager, sender, Map.of(variable, "/nonexistent-synthetic-ca.pem"),
                "https://registry.invalid/");
        assertThat(sender.urls).isNotEmpty();
        assertThat(result.getErrorMessage()).doesNotContain("network policy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"NODE_EXTRA_CA_CERTS", "SSL_CERT_FILE", "SSL_CERT_DIR"})
    void bunIgnoresCertificateVariablesFromADotEnvFile(String variable) {
        BindableSender sender = new BindableSender();
        Result result = regenerate("bun", null, new NpmRegistryClient(sender), Map.of(), "https://registry.invalid/",
                Map.of(".env", variable + "=/nonexistent-synthetic-ca.pem\n"));
        assertThat(sender.urls).isNotEmpty();
        assertThat(result.getErrorMessage()).doesNotContain("network policy");
    }

    @Test
    void bunReadsTheProxyFromADotEnvFileUnderTheProcess() {
        Map<String, String> dotEnv = Map.of(".env", "HTTPS_PROXY=http://127.0.0.1:1111\n");
        BindableSender fromFile = new BindableSender();
        regenerate("bun", null, new NpmRegistryClient(fromFile), Map.of(), "https://registry.invalid/", dotEnv);
        fromFile.assertRoutedTo(1111);
        BindableSender fromProcess = new BindableSender();
        regenerate("bun", null, new NpmRegistryClient(fromProcess), WORKER, "https://registry.invalid/", dotEnv);
        fromProcess.assertRoutedTo(3128);
    }

    @Test
    void bunProcessValueReplacesADotEnvValueInTheOtherCase() {
        BindableSender sender = new BindableSender();
        Result result = regenerate("bun", null, new NpmRegistryClient(sender),
                Map.of("https_proxy", "http://127.0.0.1:1111"), "https://registry.invalid/",
                Map.of(".env", "HTTPS_PROXY=http://127.0.0.1:2222\n"));
        assertThat(result.getErrorMessage()).doesNotContain("conflicting");
        sender.assertRoutedTo(1111);
    }

    @Test
    void bunReadsNoProxyFromADotEnvFile() {
        BindableSender sender = new BindableSender();
        regenerate("bun", null, new NpmRegistryClient(sender), WORKER, "https://registry.invalid/",
                Map.of(".env", "NO_PROXY=registry.invalid\n"));
        assertThat(sender.routes).isNotEmpty().containsOnly(Proxy.NO_PROXY);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "yarn1|.yarnrc|cafile \"/synthetic-ca.pem\"",
            "yarn1|.yarnrc|strict-ssl false",
            "yarn4|.yarnrc.yml|npmRegistryServer: https://registry.invalid/;httpsCaFilePath: /synthetic-ca.pem",
            "yarn4|.yarnrc.yml|npmRegistryServer: https://registry.invalid/;enableStrictSsl: false",
            "bun|.npmrc|registry=https://registry.invalid/;cafile=/synthetic-ca.pem"})
    void customTlsIsLeftToAnInjectedSendersOwnTrust(String manager, String file, String lines) {
        Map<String, String> files = Map.of(file, lines.replace(';', '\n') + "\n");
        BindableSender sender = new BindableSender();
        regenerate(manager, null, new NpmRegistryClient(sender), Map.of(), "https://registry.invalid/", files);
        assertThat(sender.urls).isNotEmpty();

        Result result = regenerate(manager, null, new NpmRegistryClient(new HttpUrlConnectionSender()), Map.of(),
                "https://registry.invalid/", files);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("TLS-capable HttpSender").doesNotContain("synthetic-ca");
    }

    @ParameterizedTest
    @ValueSource(strings = {"npm", "pnpm", "yarn1", "bun"})
    void conflictingCaseIsRefused(String manager) {
        BindableSender sender = new BindableSender();
        Result result = regenerate(manager, sender, Map.of("HTTPS_PROXY", "http://127.0.0.1:1111",
                "https_proxy", "http://127.0.0.1:2222"), "https://registry.invalid/");
        assertThat(sender.urls).isEmpty();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("conflicting").doesNotContain("1111").doesNotContain("2222");
    }

    @ParameterizedTest
    @CsvSource({"npm,https_proxy", "pnpm,https_proxy", "yarn1,https_proxy", "bun,https_proxy",
            "yarn1,npm_config_https_proxy", "yarn4,yarn_https_proxy"})
    void anEmptySpellingBesideASetOneIsRefused(String manager, String variable) {
        BindableSender sender = new BindableSender();
        Result result = regenerate(manager, sender, Map.of(variable, "",
                variable.toUpperCase(Locale.ROOT), "http://127.0.0.1:1111"), "https://registry.invalid/");
        assertThat(sender.urls).isEmpty();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("conflicting").doesNotContain("1111");
    }

    @ParameterizedTest
    @ValueSource(strings = {"npm_config_https_proxy", "NPM_CONFIG_PROXY", "yarn_https_proxy", "YARN_PROXY"})
    void yarnClassicRoutesThroughAProxyItsEnvironmentConfigures(String variable) {
        BindableSender sender = new BindableSender();
        regenerate("yarn1", sender, Map.of(variable, "http://127.0.0.1:1111"), "https://registry.invalid/");
        sender.assertRoutedTo(1111);
    }

    @ParameterizedTest
    @CsvSource({"11.10.0,pnpm_config_https_proxy", "11.10.0,PNPM_CONFIG_HTTPS_PROXY", "10.34.9,npm_config_https_proxy",
            "10.34.9,npm_config_proxy"})
    void pnpmRoutesThroughAProxyItsEnvironmentConfigures(String version, String variable) {
        BindableSender sender = new BindableSender();
        regenerate("pnpm", version, new NpmRegistryClient(sender), Map.of(variable, "http://127.0.0.1:1111"),
                "https://registry.invalid/");
        sender.assertRoutedTo(1111);
    }

    @ParameterizedTest
    @CsvSource({"yarn1,,npm_config_cafile,/synthetic-ca.pem", "yarn1,,NODE_TLS_REJECT_UNAUTHORIZED,0",
            "pnpm,11.10.0,pnpm_config_strict_ssl,false", "pnpm,10.34.9,npm_config_cafile,/synthetic-ca.pem",
            "bun,,NODE_TLS_REJECT_UNAUTHORIZED,false"})
    void customTlsFromTheEnvironmentIsLeftToAnInjectedSendersOwnTrust(String manager, @Nullable String version,
                                                                       String variable, String value) {
        Map<String, String> system = Map.of(variable, value);
        BindableSender sender = new BindableSender();
        regenerate(manager, version, new NpmRegistryClient(sender), system, "https://registry.invalid/");
        assertThat(sender.urls).isNotEmpty();

        Result result = regenerate(manager, version, new NpmRegistryClient(new HttpUrlConnectionSender()), system,
                "https://registry.invalid/");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("TLS-capable HttpSender").doesNotContain("synthetic-ca");
    }

    @Test
    void bunReadsNodeTlsRejectUnauthorizedFromADotEnvFile() {
        Result result = regenerate("bun", null, new NpmRegistryClient(new HttpUrlConnectionSender()), Map.of(),
                "https://registry.invalid/", Map.of(".env", "NODE_TLS_REJECT_UNAUTHORIZED=0\n"));
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("TLS-capable HttpSender");
    }

    @ParameterizedTest
    @CsvSource({"yarn1,npm_config_ca", "pnpm,pnpm_config_ca"})
    void anInlineCaFromTheEnvironmentIsRefused(String manager, String variable) {
        BindableSender sender = new BindableSender();
        Result result = regenerate(manager, sender, Map.of(variable, "synthetic-certificate"),
                "https://registry.invalid/");
        assertThat(sender.urls).isEmpty();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).doesNotContain("synthetic-certificate");
    }

    @Test
    void bunRefusesAnEmptyProcessValueBesideADotEnvValue() {
        BindableSender sender = new BindableSender();
        Result result = regenerate("bun", null, new NpmRegistryClient(sender), Map.of("https_proxy", ""),
                "https://registry.invalid/", Map.of(".env", "HTTPS_PROXY=http://127.0.0.1:1111\n"));
        assertThat(sender.urls).isEmpty();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("conflicting").doesNotContain("1111");
    }

    @ParameterizedTest
    @ValueSource(strings = {"npm", "pnpm", "yarn1", "bun"})
    void aBypassedHostIsSentDirect(String manager) {
        BindableSender sender = new BindableSender();
        Map<String, String> system = new HashMap<>(WORKER);
        system.put("NO_PROXY", "registry.invalid");
        regenerate(manager, sender, system, "https://registry.invalid/");
        assertThat(sender.routes).isNotEmpty().containsOnly(Proxy.NO_PROXY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"yarn1", "pnpm", "bun"})
    void differingNoProxySpellingsAreOnlyRefusedWhenARouteUsesThem(String manager) {
        Map<String, String> differing = Map.of("NO_PROXY", "a.invalid", "no_proxy", "b.invalid");
        BindableSender noRoute = new BindableSender();
        regenerate(manager, noRoute, differing, "https://registry.invalid/");
        assertThat(noRoute.urls).isNotEmpty();

        BindableSender routed = new BindableSender();
        Map<String, String> system = new HashMap<>(WORKER);
        system.putAll(differing);
        Result result = regenerate(manager, routed, system, "https://registry.invalid/");
        assertThat(routed.urls).isEmpty();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("conflicting");
    }

    @ParameterizedTest
    @ValueSource(strings = {"token", "base64", "username"})
    void bunCannotForwardHostCredentialsWhenTheirOriginalAuthPathIsUnknown(String credential) {
        AtomicInteger sent = new AtomicInteger();
        NodeRegistry registry = new NodeRegistry("@proxy-control", "https://registry.invalid/private/",
                "token".equals(credential) ? "synthetic-secret" : null,
                "username".equals(credential) ? "synthetic-user" : null, null,
                "base64".equals(credential) ? "c3ludGhldGljOnNlY3JldA==" : null, false, null, true, false);
        NodeRegistries registries = new NodeRegistries(registry, Map.of("@proxy-control", registry), null, null, null);
        BunRegistryManifests source = new BunRegistryManifests(registries, new NpmRegistryClient(r -> {
            sent.incrementAndGet();
            throw new IllegalStateException("synthetic sender boundary");
        }));
        assertThatThrownBy(() -> source.packument(registry.getUrl(), "@proxy-control/synthetic", false))
                .isInstanceOf(CannotKnow.class).hasMessageContaining("credential path").hasMessageNotContaining("synthetic-secret");
        assertThat(sent).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"--proxy", "--https-proxy", "--network-timeout",
            "--install.proxy", "--install.https-proxy", "--install.network-timeout"})
    void commandStyleYarnRequestOptionsCannotDisappearBeforeTheLiveAdapter(String option) {
        AtomicInteger sent = new AtomicInteger();
        String value = option.endsWith("network-timeout") ? "1500" : "http://127.0.0.1:1";
        Request request = Request.builder()
                .packageJson("{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"dependencies\":{\"synthetic\":\"1.0.0\"}}")
                .packageJsonPath(Paths.get("package.json"))
                .packageManagerFile(Paths.get(".npmrc"), "registry=https://registry.invalid/\n")
                .packageManagerFile(Paths.get(".yarnrc"), option + " \"" + value + "\"\n")
                .lock("# yarn lockfile v1\n").build();
        Environment environment = new Environment() {
            public String getenv(String name) { return null; }
            public Path userHome() { return Paths.get("/nonexistent-registry-proxy-test"); }
            public String osName() { return "Linux"; }
        };
        HostInputs host = HostInputs.builder().now(Instant.EPOCH).system(environment)
                .packageManager(PackageManager.YarnClassic).packageManagerVersion("1.22.22").build();
        Result result;
        try {
            result = YarnClassicInputs.PORT.regenerate(LockDirectory.of(request), host,
                    new NpmRegistryClient(r -> {
                        sent.incrementAndGet();
                        throw new IllegalStateException("synthetic sender boundary");
                    }));
        } catch (NodeRegistryException e) {
            result = Result.failure(LockOnlyInstall.failure(e));
        }
        assertThat(sent).hasValue(0);
        assertThat(result.getErrorMessage()).containsAnyOf("network policy", "withProxySelector");
    }

    @ParameterizedTest
    @CsvSource({"YARN_ENABLE_OFFLINE_MODE,false", "YARN_ENABLE_OFFLINE_MODE,0",
            "YARN_ENABLE_NETWORK,true", "YARN_ENABLE_NETWORK,1",
            "YARN_ENABLE_STRICT_SSL,true", "YARN_ENABLE_STRICT_SSL,1"})
    void ordinaryYarnHostDefaultsDoNotRequireAnUnboundPolicy(String key, String value) {
        AtomicInteger sent = new AtomicInteger();
        Environment environment = new Environment() {
            public String getenv(String name) { return key.equals(name) ? value : null; }
            public Path userHome() { return Paths.get("/nonexistent-registry-proxy-test"); }
            public String osName() { return "Linux"; }
        };
        Request request = Request.builder()
                .packageJson("{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"dependencies\":{\"synthetic\":\"1.0.0\"}}")
                .packageJsonPath(Paths.get("package.json"))
                .packageManagerFile(Paths.get(".yarnrc.yml"), "npmRegistryServer: http://registry.invalid/\n")
                .lock("__metadata:\n  version: 8\n  cacheKey: 10c0\n").build();
        HostInputs host = HostInputs.builder().now(Instant.EPOCH).system(environment)
                .packageManager(PackageManager.YarnBerry).packageManagerVersion("4.17.0").build();
        Result result;
        try {
            result = YarnBerryInputs.PORT.regenerate(LockDirectory.of(request), host,
                    new NpmRegistryClient(r -> {
                        sent.incrementAndGet();
                        throw new IllegalStateException("synthetic sender boundary");
                    }));
        } catch (NodeRegistryException e) {
            result = Result.failure(LockOnlyInstall.failure(e));
        }
        assertThat(sent).hasValue(1);
        assertThat(result.getErrorMessage()).doesNotContain("network policy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"yarn1", "yarn4", "bun"})
    void anUnboundManagerPolicyCannotSendDirectRequests(String manager) {
        AtomicInteger sent = new AtomicInteger();
        String registry = "http://registry.invalid/";
        String proxy = "http://synthetic-user:synthetic-password@127.0.0.1:1";
        Request.RequestBuilder request = Request.builder()
                .packageJson("{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"dependencies\":{\"@proxy-control/synthetic\":\"1.0.0\"}}")
                .packageJsonPath(Paths.get("package.json"));
        if ("yarn1".equals(manager)) {
            request.lock("# yarn lockfile v1\n")
                    .packageManagerFile(Paths.get(".npmrc"), "registry=" + registry + "\n")
                    .packageManagerFile(Paths.get(".yarnrc"), "proxy \"" + proxy + "\"\n");
        } else if ("yarn4".equals(manager)) {
            request.lock("__metadata:\n  version: 8\n  cacheKey: 10c0\n")
                    .packageManagerFile(Paths.get(".yarnrc.yml"), "npmRegistryServer: " + registry + "\nhttpProxy: " + proxy + "\nunsafeHttpWhitelist: [registry.invalid]\n");
        } else {
            request.lock("{\"lockfileVersion\":1,\"workspaces\":{\"\":{\"name\":\"proxy-control\"}},\"packages\":{}}")
                    .packageManagerFile(Paths.get(".npmrc"), "registry=" + registry + "\n");
        }
        Environment environment = new Environment() {
            public String getenv(String name) { return "bun".equals(manager) && "HTTP_PROXY".equals(name) ? proxy : null; }
            public Path userHome() { return Paths.get("/nonexistent-registry-proxy-test"); }
            public String osName() { return "Linux"; }
        };
        HostInputs host = HostInputs.builder().now(Instant.EPOCH).system(environment)
                .packageManager("yarn4".equals(manager) ? PackageManager.YarnBerry : "yarn1".equals(manager) ? PackageManager.YarnClassic : PackageManager.Bun)
                .packageManagerVersion("yarn4".equals(manager) ? "4.17.0" : "yarn1".equals(manager) ? "1.22.22" : "1.3.14").build();
        Result result = ("yarn1".equals(manager) ? YarnClassicInputs.PORT : "yarn4".equals(manager) ? YarnBerryInputs.PORT : BunInputs.PORT).regenerate(
                LockDirectory.of(request.build()), host, new NpmRegistryClient(r -> {
                    sent.incrementAndGet();
                    throw new IllegalStateException("a direct request escaped the configured proxy policy");
                }));
        assertThat(sent).hasValue(0);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getDetail()).containsAnyOf("network policy", "requires authentication")
                .doesNotContain("synthetic-password");
    }

    @ParameterizedTest
    @ValueSource(strings = {"cafile", "strict-ssl"})
    void trustedHostTlsSettingsReachTheExistingRegistryGuard(String setting) {
        HostInputs host = HostInputs.builder().now(Instant.EPOCH)
                .npmrc(new Npmrc(NpmrcScope.User, Map.of("registry", "https://registry.invalid/", setting,
                        "cafile".equals(setting) ? "/nonexistent-synthetic-ca.pem" : "false"))).build();
        var source = new NpmRegistryPackuments(host.transport(), new NpmRegistryClient(new HttpUrlConnectionSender()))
                .withOptions(NpmOptions.fromNpmrc(NpmReleases.installedAs("11.19.1"),
                        host.userNpmrcWithNetwork(HostInputs.GLOBAL_AND_USER), null));
        assertThatThrownBy(() -> source.packument("https://registry.invalid/", "synthetic", false))
                .isInstanceOf(NodeRegistryException.class).hasMessageContaining("TLS-capable HttpSender");
        // A workspace-selected destination may be absent from the discovered .npmrc registry URLs.
        assertThatThrownBy(() -> source.packument("https://workspace-registry.invalid/", "synthetic", false))
                .isInstanceOfAny(CannotKnow.class, NodeRegistryException.class).hasMessageContaining("TLS-capable HttpSender");
    }

    @Test
    void hostNetworkProjectionKeepsManagerKeysAndTrustedSources() {
        HostInputs host = HostInputs.builder().now(Instant.EPOCH)
                .npmrc(new Npmrc(NpmrcScope.User, Map.of("proxy", "http://localhost:1234", "no-proxy", "pnpm.test",
                        "noproxy", "npm.test", "http-proxy", "http://localhost:2345")))
                .npmrc(new Npmrc(NpmrcScope.Project, Map.of("https-proxy", "${HOST_SECRET}", "http-proxy", "http://localhost:3456")))
                .build();
        String npm = host.userNpmrcWithNetwork(HostInputs.GLOBAL_AND_USER);
        String pnpm = host.userPnpmrc(HostInputs.USER, false);
        assertThat(npm).contains("noproxy=", "npm.test").doesNotContain("pnpm.test", "http-proxy=", "HOST_SECRET", "3456");
        assertThat(pnpm).contains("no-proxy=", "pnpm.test", "http-proxy=", "2345").doesNotContain("noproxy=", "HOST_SECRET", "3456");
    }

    @ParameterizedTest
    @ValueSource(strings = {"npm", "pnpm"})
    void aRefusedConfiguredProxyReturnsNoLockOrManifestPatch(String manager) throws Exception {
        int port;
        try (ServerSocket reserved = new ServerSocket(0)) {
            port = reserved.getLocalPort();
        }
        boolean npm = "npm".equals(manager);
        Request request = Request.builder()
                .packageJson("{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"dependencies\":{\"@proxy-control/synthetic\":\"1.0.0\"}}")
                .packageJsonPath(Paths.get("package.json"))
                .packageManagerFile(Paths.get(".npmrc"), "registry=https://registry.invalid/\nhttps-proxy=http://127.0.0.1:" + port + "\nnoproxy=\n")
                .packageManagerFile(Paths.get("pnpm-workspace.yaml"), "packages:\n  - .\nminimumReleaseAge: 0\n")
                .lock(npm ? "{\"name\":\"proxy-control\",\"version\":\"1.0.0\",\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"proxy-control\",\"version\":\"1.0.0\"}}}" :
                        "lockfileVersion: '9.0'\nsettings:\n  autoInstallPeers: true\n  excludeLinksFromLockfile: false\nimporters:\n  .: {}\n").build();
        Environment environment = new Environment() {
            public String getenv(String name) { return null; }
            public Path userHome() { return Paths.get("/nonexistent-registry-proxy-test"); }
            public String osName() { return "Linux"; }
        };
        HostInputs host = HostInputs.builder().now(Instant.EPOCH).system(environment)
                .packageManager(npm ? PackageManager.Npm : PackageManager.Pnpm)
                .packageManagerVersion(npm ? "11.19.1" : "11.10.0").build();
        Result result;
        try {
            result = (npm ? NpmInputs.PORT : PnpmInputs.PORT).regenerate(LockDirectory.of(request), host,
                    new NpmRegistryClient(new HttpUrlConnectionSender()));
        } catch (NodeRegistryException e) {
            result = Result.failure(LockOnlyInstall.failure(e));
        }
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getLockFileContent()).isNull();
        assertThat(result.getFiles()).isEmpty();
        assertThat(result.getErrorMessage()).contains("configured registry transport", "ConnectException");
    }

    @Test
    void configuredProxyReceivesTheRegistryRequest() throws Exception {
        HttpServer registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger direct = new AtomicInteger();
        AtomicInteger proxied = new AtomicInteger();
        registry.createContext("/", exchange -> {
            direct.incrementAndGet();
            byte[] body = "{\"route\":\"direct\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        proxy.createContext("/", exchange -> {
            proxied.incrementAndGet();
            byte[] body = "{\"route\":\"proxy\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        registry.start();
        proxy.start();
        try {
            String url = "http://127.0.0.1:" + registry.getAddress().getPort() + "/";
            NodeRegistry route = new NodeRegistry(null, url, null, null, null, null, false, null, true, false);
            NodeRegistries registries = new NodeRegistries(route, Collections.emptyMap(),
                    "http://127.0.0.1:" + proxy.getAddress().getPort(), null, "");
            NpmRegistryPackuments source = new NpmRegistryPackuments(registries,
                    new NpmRegistryClient(new HttpUrlConnectionSender()));
            assertThat(source.packument(url, "synthetic", false)).containsEntry("route", "proxy");
            // The install's config wins over the discovery snapshot, including a changed project .npmrc.
            var bound = source.withOptions(NpmOptions.fromNpmrc(NpmReleases.installedAs("11.19.1"),
                    "proxy=http://127.0.0.1:1", "proxy=http://127.0.0.1:" + proxy.getAddress().getPort() + "\nnoproxy="));
            assertThat(bound.packument(url, "synthetic", false)).containsEntry("route", "proxy");
            assertThat(proxied).hasValue(2);
            assertThat(direct).hasValue(0);
        } finally {
            registry.stop(0);
            proxy.stop(0);
        }
    }
}
