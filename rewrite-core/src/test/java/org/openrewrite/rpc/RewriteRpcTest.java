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
package org.openrewrite.rpc;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import io.moderne.jsonrpc.JsonRpc;
import io.moderne.jsonrpc.JsonRpcMethod;
import io.moderne.jsonrpc.formatter.JsonMessageFormatter;
import io.moderne.jsonrpc.handler.HeaderDelimitedMessageHandler;
import lombok.EqualsAndHashCode;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markup;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.config.CategoryDescriptor;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.config.DeclarativeRecipe;
import org.openrewrite.config.Environment;
import org.openrewrite.config.OptionDescriptor;
import org.openrewrite.config.RecipeDescriptor;
import org.openrewrite.config.RecipeExample;
import org.openrewrite.config.ResourceLoader;
import org.openrewrite.config.YamlResourceLoader;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.internal.RecipeLoader;
import org.openrewrite.marketplace.*;
import org.openrewrite.table.SourcesFileResults;
import org.openrewrite.table.TextMatches;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.marker.RecipesThatMadeChanges;
import org.openrewrite.rpc.request.BatchVisit;
import org.openrewrite.rpc.request.BatchVisitResponse;
import org.openrewrite.rpc.request.GetObject;
import org.openrewrite.rpc.request.GetObjectResponse;
import org.openrewrite.rpc.request.Print;
import org.openrewrite.quark.Quark;
import org.openrewrite.rpc.internal.FindTreesOfType;
import org.openrewrite.rpc.request.PrepareRecipeResponse;
import org.openrewrite.rpc.request.PrepareRecipeResponse.Precondition;
import org.openrewrite.rpc.request.RpcRequest;
import org.openrewrite.text.Find;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singletonMap;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.marketplace.RecipeBundle.runtimeClasspath;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.test.SourceSpecs.text;

class RewriteRpcTest implements RewriteTest {
    // Scanning the runtime classpath reads every class file on it, so the tests share one scan
    private static final Environment TEXT_RECIPES = Environment.builder()
      .scanRuntimeClasspath("org.openrewrite.text")
      .build();

    RecipeMarketplace marketplace;
    RewriteRpc client;
    List<String> sentByClient = new CopyOnWriteArrayList<>();
    JsonRpc serverJsonRpc;
    RewriteRpc server;

    @BeforeEach
    void before() throws IOException {
        var serverOut = new PipedOutputStream();
        var clientOut = new PipedOutputStream();
        var serverIn = new PipedInputStream(clientOut);
        var clientIn = new PipedInputStream(serverOut);

        marketplace = TEXT_RECIPES.toMarketplace(runtimeClasspath());

        var clientFormatter = new JsonMessageFormatter(new ParameterNamesModule());
        var serverFormatter = new JsonMessageFormatter(new ParameterNamesModule());

        var clientJsonRpc = new JsonRpc(new HeaderDelimitedMessageHandler(clientFormatter, clientIn, clientOut), new JsonMessageFormatter());
        client = new RewriteRpc(clientJsonRpc, marketplace) {
            @Override
            protected <P> P send(String method, @Nullable RpcRequest body, Class<P> responseType) {
                sentByClient.add(method);
                return super.send(method, body, responseType);
            }
        }.batchSize(1);

        serverJsonRpc = new JsonRpc(new HeaderDelimitedMessageHandler(serverFormatter, serverIn, serverOut), new JsonMessageFormatter());
        server = new RewriteRpc(serverJsonRpc, marketplace, List.of(new TestRecipeBundleResolver()))
          .batchSize(1);
    }

    @AfterEach
    void after() {
        client.shutdown();
        server.shutdown();
    }

    /**
     * Verifies that getObject() uses remoteObjects (last synced state) as the
     * diff baseline, not localObjects. When the local side modifies a tree
     * (e.g., via a local recipe) before calling getObject(), the localObjects
     * entry diverges from what the remote used as its baseline. Using
     * localObjects would cause NO_CHANGE fields to retain the local
     * modification rather than the synced value.
     * <p>
     * The bug only manifests for object fields (identity-compared via ==)
     * where the sender emits NO_CHANGE. Here, the server changes only text
     * (a value field), so Markers — an object field preserved by reference
     * in withText() — is sent as NO_CHANGE. If the client locally created
     * a different Markers object, the wrong baseline would retain it.
     */
    @Test
    void getObjectUsesRemoteObjectsAsBaseline() {
        PlainText original = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .text("Hello")
          .build();

        String id = original.getId().toString();
        String sourceFileType = PlainText.class.getName();

        // Server has the tree; client fetches it → both synced
        server.localObjects.put(id, original);
        PlainText synced = client.getObject(id, sourceFileType);
        UUID syncedMarkersId = synced.getMarkers().getId();

        // Server modifies text only — Markers reference stays the same
        // (original.withText() preserves the Markers by reference via @With),
        // so the handler sends NO_CHANGE for the Markers field.
        // Using original (not synced) ensures server's before == original.getMarkers()
        // and after == original.withText(...).getMarkers() are the same reference.
        server.localObjects.put(id, original.withText("Hello World"));

        // Client locally modifies Markers (simulating a local recipe step),
        // creating a new Markers object with a different ID
        Markers localMarkers = synced.getMarkers().withId(Tree.randomId());
        client.localObjects.put(id, synced.withMarkers(localMarkers));

        // Fetch: server sends Markers=NO_CHANGE, text=CHANGE("Hello World").
        // The receiver should apply NO_CHANGE against remoteObjects (synced
        // markers), not localObjects (local markers).
        PlainText result = client.getObject(id, sourceFileType);
        assertThat(result.getText()).isEqualTo("Hello World");
        assertThat(result.getMarkers().getId())
          .describedAs("Markers should come from remoteObjects baseline, not localObjects")
          .isEqualTo(syncedMarkersId);
    }

    /**
     * Verifies that when getObject() fails mid-serialization on the sender side,
     * the sender removes the stale entry from remoteObjects. This ensures that
     * a subsequent getObject() for the same ID sends a full ADD (not a CHANGE
     * delta against a partially-sent, stale baseline).
     * <p>
     * Without the fix, the sender would keep the stale remoteObjects entry and
     * attempt a CHANGE diff on retry, causing cascading desync errors.
     */
    @Test
    void sendFailureCleansUpRemoteObjects() {
        PlainText original = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .text("Hello")
          .build();

        String id = original.getId().toString();
        String sourceFileType = PlainText.class.getName();

        // Step 1: successful sync — both sides establish remoteObjects baseline
        server.localObjects.put(id, original);
        PlainText synced = client.getObject(id, sourceFileType);
        assertThat(synced.getText()).isEqualTo("Hello");
        assertThat(server.remoteObjects).containsKey(id);
        // The refs this exchange assigned (its Markers) stay; only the failed exchange's roll back.
        int refsAfterSync = server.localRefs.size();

        // Step 2: replace with a PlainText that has null sourcePath, causing
        // NPE in PlainTextRpcCodec.rpcSend() at d.getSourcePath().toString()
        PlainText badTree = PlainText.builder()
          .id(original.getId())
          .text("Bad")
          .build(); // no sourcePath → null → NPE during send
        server.localObjects.put(id, badTree);

        // Step 3: client.getObject() should fail because the sender NPEs mid-serialization
        try {
            client.getObject(id, sourceFileType);
        } catch (Exception expected) {
            // The cause it carries is pinned by sendFailureSurfacesItsCauseToTheReceiver
        }

        // Step 4: verify the sender cleaned up its stale remoteObjects entry
        // and rolled back any refs assigned during the failed exchange
        assertThat(server.remoteObjects)
          .describedAs("Sender should remove stale remoteObjects entry after send failure")
          .doesNotContainKey(id);
        int refsAfterFailure = server.localRefs.size();
        assertThat(refsAfterFailure)
          .describedAs("Sender should roll back localRefs assigned during failed exchange")
          .isEqualTo(refsAfterSync);

        // Step 5: put back a valid tree and retry — should succeed via full ADD
        PlainText fixed = original.withText("Fixed");
        server.localObjects.put(id, fixed);
        PlainText result = client.getObject(id, sourceFileType);
        assertThat(result.getText()).isEqualTo("Fixed");
    }

    @Test
    void sendFailureSurfacesItsCauseToTheReceiver() {
        // No sourcePath → the sender NPEs mid-traversal
        PlainText badTree = PlainText.builder()
          .text("Bad")
          .build();
        String id = badTree.getId().toString();
        server.localObjects.put(id, badTree);

        assertThatThrownBy(() -> client.getObject(id, PlainText.class.getName()))
          .hasStackTraceContaining("Failed to send object " + id)
          // the sender's own frames, carried across the wire in the error's data
          .hasStackTraceContaining("PlainTextRpcCodec.rpcSend");
    }

    /**
     * A receiver that fails partway leaves the sender holding refs it never recorded and a baseline it
     * never built. With a batch of one the sender is still streaming when that happens; with a large
     * one it has already finished.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void receiveFailureIsRolledBackOnBothPeers(int batchSize) {
        server.batchSize(batchSize);
        SearchResult shared = new SearchResult(Tree.randomId(), "shared");
        PlainText unreceivable = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .text("Hello")
          .markers(Markers.build(List.of(new Unreceivable(Tree.randomId()), shared)))
          .build();
        String id = unreceivable.getId().toString();
        String sourceFileType = PlainText.class.getName();

        server.localObjects.put(id, unreceivable);
        assertThatThrownBy(() -> client.getObject(id, sourceFileType))
          .hasMessageContaining("unreceivable");

        assertThat(server.remoteObjects).doesNotContainKey(id);
        assertThat(server.localRefs).isEmpty();
        assertThat(client.remoteRefs).isEmpty();

        // The sender had given this marker a ref that the receiver never got to.
        server.localObjects.put(id, unreceivable.withMarkers(Markers.build(List.of(shared))));
        PlainText received = client.getObject(id, sourceFileType);
        assertThat(received.getText()).isEqualTo("Hello");
        assertThat(received.getMarkers().getMarkers()).containsExactly(shared);
    }

    @Test
    void receiveFailureSurfacesWhenThePeerCannotRollBack() {
        serverJsonRpc.rpc("AbortGetObject", new JsonRpcMethod<Map<String, Object>>() {
            @Override
            protected Object handle(Map<String, Object> request) {
                throw new UnsupportedOperationException("AbortGetObject");
            }
        });
        PlainText unreceivable = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .markers(Markers.build(List.of(new Unreceivable(Tree.randomId()))))
          .build();
        String id = unreceivable.getId().toString();

        server.localObjects.put(id, unreceivable);
        assertThatThrownBy(() -> client.getObject(id, PlainText.class.getName()))
          .hasMessageContaining("unreceivable");
    }

    /**
     * A NO_CHANGE answer for an object this side never received means the peers have drifted apart,
     * not that the object was deleted: getObject() must fail rather than hand back null.
     */
    @Test
    void getObjectRejectsNoChangeWithoutABaseline() {
        PlainText original = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .text("Hello")
          .build();
        String id = original.getId().toString();
        String sourceFileType = PlainText.class.getName();

        server.localObjects.put(id, original);
        client.getObject(id, sourceFileType);

        // The client loses its copy (a failed receive drops it) while the server still believes it was delivered.
        client.remoteObjects.remove(id);

        assertThatThrownBy(() -> client.getObject(id, sourceFileType))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no change to " + id);
    }

    /**
     * {@link RewriteRpc#evict} drops the tree from both peers and rolls the client's ref maps
     * back to the pre-file checkpoint.
     */
    @SneakyThrows
    @Test
    void evictDropsTreeFromBothPeers() {
        PlainText original = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .text("Hello")
          .build();
        String id = original.getId().toString();
        String sourceFileType = PlainText.class.getName();

        // High-water before the client fetches anything, so evict rolls back exactly this exchange.
        int[] checkpoint = client.refCheckpoint();

        // Server holds the tree; client fetches it → both peers cache it.
        server.localObjects.put(id, original);
        client.getObject(id, sourceFileType);
        assertThat(client.localObjects).containsKey(id);
        assertThat(client.remoteObjects).containsKey(id);
        assertThat(server.localObjects).containsKey(id);
        assertThat(server.remoteObjects).containsKey(id);

        client.evict(id, checkpoint[0], checkpoint[1]);

        // Client cleared synchronously, including refs rolled back to the checkpoint.
        assertThat(client.localObjects).doesNotContainKey(id);
        assertThat(client.remoteObjects).doesNotContainKey(id);
        assertThat(client.remoteRefs.keySet()).allMatch(ref -> ref <= checkpoint[1]);

        // The Evict notification is fire-and-forget; wait for the server to apply it.
        long deadline = System.currentTimeMillis() + 5_000;
        while (server.localObjects.containsKey(id) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(server.localObjects).doesNotContainKey(id);
        assertThat(server.remoteObjects).doesNotContainKey(id);
    }

    /**
     * The sender can evict an object the receiver is still pulling, e.g. after the sender's own
     * request timed out. The transfer must stop there rather than keep assigning refs the eviction
     * rolled back, or hand the receiver the rest of an object the sender no longer tracks.
     */
    @Test
    void evictCancelsATransferTheReceiverIsStillPulling() {
        // given
        PlainText original = PlainText.builder()
          .sourcePath(Path.of("test.txt"))
          .text("Hello")
          .build();
        String id = original.getId().toString();
        GetObject nextPage = new GetObject(id, PlainText.class.getName());
        int[] checkpoint = server.refCheckpoint();
        server.localObjects.put(id, original);
        client.send("GetObject", nextPage, GetObjectResponse.class);

        // when
        server.evict(id, checkpoint[0], checkpoint[1]);

        // then
        assertThatThrownBy(() -> client.send("GetObject", nextPage, GetObjectResponse.class))
          .hasMessageContaining("was cancelled");
        assertThat(server.localRefs).isEmpty();
    }

    @DocumentExample
    @Test
    void sendReceiveIdempotence() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new TreeVisitor<>() {
              @Override
              @SneakyThrows
              public Tree preVisit(Tree tree, ExecutionContext ctx) {
                  Tree t = client.visit((SourceFile) tree, ChangeText.class.getName(), 0);
                  stopAfterPreVisit();
                  return requireNonNull(t);
              }
          })),
          text(
            "Hello Jon!",
            "Hello World!"
          )
        );
    }

    @Test
    void nestedVisitBackToRequestOriginator() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new TreeVisitor<>() {
              @Override
              @SneakyThrows
              public Tree preVisit(Tree tree, ExecutionContext ctx) {
                  Tree t = client.visit((SourceFile) tree, DispatchBackToOriginator.class.getName(), 0);
                  stopAfterPreVisit();
                  return requireNonNull(t);
              }
          })),
          text(
            "Hello Jon!",
            "Hello World!"
          )
        );
    }

    @Test
    void print() {
        rewriteRun(
          text(
            "Hello Jon!",
            spec -> spec.beforeRecipe(text ->
              assertThat(client.print(text)).isEqualTo("Hello Jon!"))
          )
        );
    }

    @Test
    void printSubtreeUnderItsCursor() {
        PlainText text = helloJon();
        Cursor parent = new Cursor(new Cursor(null, Cursor.ROOT_VALUE), text);

        assertThat(client.print(text.getSnippets().get(0), parent)).isEqualTo("[PlainText]Jon");
    }

    @Test
    void printRequestWithoutCursor() {
        PlainText.Snippet snippet = helloJon().getSnippets().get(0);
        String id = snippet.getId().toString();
        client.localObjects.put(id, snippet);

        // What a peer that knows nothing of the cursor sends.
        Print request = new Print(id, Path.of("hello.txt"), PlainText.class.getName(), null, null);
        assertThat(client.send("Print", request, String.class)).isEqualTo("[]Jon");
    }

    @Test
    void printSendsCursorOnlyForSubtree() {
        List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
        serverJsonRpc.rpc("Print", new JsonRpcMethod<Map<String, Object>>() {
            @Override
            protected Object handle(Map<String, Object> request) {
                requests.add(request);
                return "";
            }
        });
        PlainText text = helloJon();
        Cursor parent = new Cursor(new Cursor(null, Cursor.ROOT_VALUE), text);

        client.print(text.getSnippets().get(0), parent);
        client.print(text);

        // The ids a Visit with the same cursor carries.
        assertThat(requests.get(0)).containsEntry("cursor", client.getCursorIds(parent));
        assertThat(requests.get(1)).doesNotContainKey("cursor");
    }

    private static PlainText helloJon() {
        Markers enclosing = Markers.build(List.of(new Enclosing(Tree.randomId())));
        return PlainText.builder()
          .sourcePath(Path.of("hello.txt"))
          .text("Hello ")
          .snippets(List.of(new PlainText.Snippet(Tree.randomId(), enclosing, "Jon")))
          .build();
    }

    @Test
    void getMarketplace() {
        assertThat(client.getMarketplace(new RecipeBundle("runtime",
          "", null, null, null)).getAllRecipes()).isNotEmpty();
    }

    @Test
    void prepareRecipe() {
        Recipe recipe = client.prepareRecipe("org.openrewrite.text.Find",
          Map.of("find", "hello"));
        assertThat(recipe.getDescriptor().getDisplayName()).isEqualTo("Find text");
    }

    @Test
    void dataTableStoreConfigurationCrossesRpc(@TempDir Path tmp) {
        client.dataTableStore(new CsvDataTableStore(tmp,
          singletonMap("repositoryOrigin", "github.com/acme/example"),
          emptyMap()));

        // A trivial remote visit triggers the lazy SetDataTableStore handshake.
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new TreeVisitor<>() {
              @Override
              @SneakyThrows
              public Tree preVisit(Tree tree, ExecutionContext ctx) {
                  client.visit((SourceFile) tree, PlainTextVisitor.class.getName(), 0);
                  stopAfterPreVisit();
                  return tree;
              }
          })),
          text("hello world")
        );

        DataTableStore remote = server.getConfiguredDataTableStore();
        assertThat(remote).isInstanceOf(CsvDataTableStore.class);
        CsvDataTableStore csv = (CsvDataTableStore) remote;
        assertThat(csv.getOutputDir()).isEqualTo(tmp.toAbsolutePath().normalize());
        assertThat(csv.getPrefixColumns()).containsEntry("repositoryOrigin", "github.com/acme/example");
    }

    @Disabled("Disabled until https://github.com/openrewrite/rewrite/pull/5260 is complete")
    @Test
    void runRecipe() {
        var latch = new CountDownLatch(1);
        rewriteRun(
          spec -> spec
            .recipe(client.prepareRecipe("org.openrewrite.text.Find",
              Map.of("find", "hello")))
            .validateRecipeSerialization(false)
            .dataTable(TextMatches.Row.class, rows -> {
                assertThat(rows).contains(new TextMatches.Row(
                  "hello.txt", "~~>Hello Jon!"));
                latch.countDown();
            }),
          text(
            "Hello Jon!",
            "~~>Hello Jon!",
            spec -> spec.path("hello.txt")
          )
        );

        assertThat(latch.getCount()).isEqualTo(0);
    }

    @Test
    void runScanningRecipeThatGenerates() {
        rewriteRun(
          spec -> spec
            .recipe(client.prepareRecipe("org.openrewrite.text.CreateTextFile",
              Map.of("fileContents", "hello", "relativeFileName", "hello.txt")))
            .validateRecipeSerialization(false),
          text(
            null,
            "hello",
            spec -> spec.path("hello.txt")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scanningAccumulatorIsSharedByScanGenerateAndEdit(boolean batch) {
        RpcRecipe recipe = (RpcRecipe) client.prepareRecipe(ScanThenEdit.class.getName(), Map.of());
        ExecutionContext ctx = new InMemoryExecutionContext();
        PlainText first = PlainText.builder().sourcePath(Path.of("first.txt")).text("first").build();
        PlainText second = PlainText.builder().sourcePath(Path.of("second.txt")).text("second").build();
        client.visit(first, requireNonNull(recipe.getScanVisitor()), ctx);
        client.visit(second, requireNonNull(recipe.getScanVisitor()), ctx);
        assertThat(recipe.generate(0, ctx)).isEmpty();

        for (PlainText source : List.of(first, second)) {
            PlainText after;
            if (batch) {
                BatchVisitResponse response = client.batchVisit(source, ctx, null,
                  List.of(new BatchVisit.BatchVisitItem(recipe.getEditVisitor(), null)));
                assertThat(response.getResults()).singleElement()
                  .satisfies(result -> assertThat(result.isModified()).isTrue());
                after = client.getObject(source.getId().toString(), PlainText.class.getName());
            } else {
                after = (PlainText) client.visit(source, recipe.getEditVisitor(), ctx);
            }
            assertThat(requireNonNull(after).getText()).isEqualTo("first,second:generated");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preparedRecipesShareCycleStateAcrossScanGenerateAndEdit(boolean batch) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        PlainText source = PlainText.builder().sourcePath(Path.of("cycle.txt")).text("before").build();
        RpcRecipe first = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "first"));
        RpcRecipe second = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "second"));
        Object previousCycle = null;
        for (int cycle = 0; cycle < 2; cycle++) {
            if (batch) {
                client.batchVisit(source, ctx, null, List.of(
                  new BatchVisit.BatchVisitItem(requireNonNull(first.getScanVisitor()), null),
                  new BatchVisit.BatchVisitItem(requireNonNull(second.getScanVisitor()), null)));
            } else {
                client.visit(source, requireNonNull(first.getScanVisitor()), ctx);
            }
            Object currentCycle = remoteCycle();
            assertThat(((org.openrewrite.scheduling.RecipeRunCycle<?>) currentCycle).getCycle()).isEqualTo(cycle + 1);
            assertThat(currentCycle).isNotSameAs(previousCycle);
            if (!batch) {
                client.visit(source, requireNonNull(second.getScanVisitor()), ctx);
                assertThat(remoteCycle()).isSameAs(currentCycle);
            }
            assertThat(first.generate(0, ctx)).isEmpty();
            assertThat(second.generate(0, ctx)).isEmpty();
            assertThat(remoteCycle()).isSameAs(currentCycle);
            PlainText after = editCycleStateRecipes(source, ctx, batch, first, second);
            assertThat(after.getText()).isEqualTo("first.scan[first],second.scan[second]," +
              "first.generate1[first],second.generate1[second],first.edit1[first],second.edit1[second]");
            assertThat(remoteCycle()).isSameAs(currentCycle);
            previousCycle = currentCycle;
        }

        client.reset();
        first = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "first"));
        second = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "second"));
        client.visit(source, requireNonNull(first.getScanVisitor()), ctx);
        client.visit(source, requireNonNull(second.getScanVisitor()), ctx);
        assertThat(remoteCycle()).isNotSameAs(previousCycle);
        assertThat(((org.openrewrite.scheduling.RecipeRunCycle<?>) remoteCycle()).getCycle()).isEqualTo(1);
        first.generate(0, ctx);
        second.generate(0, ctx);
        assertThat(editCycleStateRecipes(source, ctx, batch, first, second).getText())
          .isEqualTo("first.scan[first],second.scan[second],first.generate1[first],second.generate1[second]," +
            "first.edit1[first],second.edit1[second]");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherRecipesFirstScanAfterEditingStillSharesTheCycle(boolean batch) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        PlainText source = PlainText.builder().sourcePath(Path.of("sequential.txt")).text("before").build();
        RpcRecipe first = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "first"));
        RpcRecipe second = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "second"));
        Object cycle = null;
        for (RpcRecipe recipe : List.of(first, second)) {
            client.visit(source, requireNonNull(recipe.getScanVisitor()), ctx);
            recipe.generate(0, ctx);
            if (batch) {
                client.batchVisit(source, ctx, null, List.of(new BatchVisit.BatchVisitItem(recipe.getEditVisitor(), null)));
                source = client.getObject(source.getId().toString(), PlainText.class.getName());
            } else {
                source = (PlainText) requireNonNull(client.visit(source, recipe.getEditVisitor(), ctx));
            }
            if (cycle == null) {
                cycle = remoteCycle();
            }
            assertThat(remoteCycle()).isSameAs(cycle);
        }
        assertThat(source.getText()).isEqualTo("first.scan[first],first.generate1[first],first.edit1[first]," +
          "second.scan[second],second.generate1[second],second.edit1[second]");
    }

    @Test
    void generationAfterEditingStartsANewCycleWithoutInputScanning() {
        ExecutionContext ctx = new InMemoryExecutionContext();
        PlainText source = PlainText.builder().sourcePath(Path.of("generated.txt")).text("before").build();
        RpcRecipe recipe = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "first"));
        Object previousCycle = null;
        for (int cycle = 0; cycle < 2; cycle++) {
            recipe.generate(0, ctx);
            Object currentCycle = remoteCycle();
            assertThat(((org.openrewrite.scheduling.RecipeRunCycle<?>) currentCycle).getCycle()).isEqualTo(cycle + 1);
            assertThat(currentCycle).isNotSameAs(previousCycle);
            PlainText after = (PlainText) requireNonNull(client.visit(source, recipe.getEditVisitor(), ctx));
            assertThat(after.getText()).isEqualTo("first.generate0[first],first.edit0[first]");
            assertThat(remoteCycle()).isSameAs(currentCycle);
            previousCycle = currentCycle;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSkippedEditDoesNotDelayTheNextCycleUntilAnotherRecipeScans(boolean batch) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        PlainText source = PlainText.builder().sourcePath(Path.of("skipped.txt")).text("before").build();
        RpcRecipe first = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "first"));
        RpcRecipe second = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "second"));
        client.visit(source, requireNonNull(first.getScanVisitor()), ctx);
        client.visit(source, requireNonNull(second.getScanVisitor()), ctx);
        first.generate(0, ctx);
        second.generate(0, ctx);
        // A precondition or an earlier deletion can skip the first recipe's editor entirely.
        if (batch) {
            client.batchVisit(source, ctx, null, List.of(new BatchVisit.BatchVisitItem(second.getEditVisitor(), null)));
        } else {
            client.visit(source, second.getEditVisitor(), ctx);
        }
        Object previousCycle = remoteCycle();
        client.visit(source, requireNonNull(first.getScanVisitor()), ctx);
        assertThat(remoteCycle()).isNotSameAs(previousCycle);
        client.visit(source, requireNonNull(second.getScanVisitor()), ctx);
        first.generate(0, ctx);
        second.generate(0, ctx);
        assertThat(editCycleStateRecipes(source, ctx, batch, first, second).getText())
          .isEqualTo("first.scan[first],second.scan[second],first.generate1[first],second.generate1[second]," +
            "first.edit1[first],second.edit1[second]");
    }

    @Test
    void repeatedGenerationWithoutInputOrEditsStartsANewCycle() {
        ExecutionContext ctx = new InMemoryExecutionContext();
        RpcRecipe recipe = (RpcRecipe) client.prepareRecipe(CycleStateRecipe.class.getName(), Map.of("label", "first"));
        Object previousCycle = null;
        for (int cycle = 0; cycle < 2; cycle++) {
            recipe.generate(0, ctx);
            assertThat(remoteCycle()).isNotSameAs(previousCycle);
            CycleLedger ledger = remoteContext().getMessage("rpc.test.cycle-ledger");
            assertThat(requireNonNull(ledger).events).containsExactly("first.generate0[first]");
            previousCycle = remoteCycle();
        }
    }

    private Object remoteCycle() {
        return requireNonNull(remoteContext().getMessage(ExecutionContext.CURRENT_CYCLE));
    }

    private ExecutionContext remoteContext() {
        return (ExecutionContext) server.localObjects.values().stream()
          .filter(ExecutionContext.class::isInstance).findFirst().orElseThrow();
    }

    private PlainText editCycleStateRecipes(PlainText source, ExecutionContext ctx, boolean batch,
                                            RpcRecipe first, RpcRecipe second) {
        if (batch) {
            client.batchVisit(source, ctx, null, List.of(
              new BatchVisit.BatchVisitItem(first.getEditVisitor(), null),
              new BatchVisit.BatchVisitItem(second.getEditVisitor(), null)));
            return client.getObject(source.getId().toString(), PlainText.class.getName());
        }
        PlainText afterFirst = (PlainText) requireNonNull(client.visit(source, first.getEditVisitor(), ctx));
        return (PlainText) requireNonNull(client.visit(afterFirst, second.getEditVisitor(), ctx));
    }

    @Test
    void runRecipeWithRecipeList() {
        rewriteRun(
          spec -> spec
            .recipe(client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$RecipeWithRecipeList", Map.of()))
            .validateRecipeSerialization(false),
          text(
            "hi",
            "hello"
          )
        );
    }

    @Test
    void causesAnotherCycleCrossesRpc() {
        Recipe recipe = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$CausesAnotherCycleRecipe", Map.of());
        assertThat(recipe.causesAnotherCycle()).isTrue();
        assertThat(recipe.getRecipeList()).singleElement()
          .satisfies(child -> assertThat(child.causesAnotherCycle()).isFalse());
    }

    /**
     * A composite whose recipe list yields multiple instances of the same recipe class with
     * different option values must keep each prepared child a distinct instance with its own
     * options, rather than collapsing them.
     */
    @Test
    void compositeWithSameTypeChildrenPreservesDistinctOptions() {
        Recipe composite = client.prepareRecipe(
          "org.openrewrite.rpc.RewriteRpcTest$RecipeWithSameTypeChildren", Map.of());

        List<Recipe> children = composite.getRecipeList();
        assertThat(children).hasSize(3);

        assertThat(children.stream().map(System::identityHashCode).distinct().count())
          .describedAs("Each prepared child must be its own instance, not a shared/collapsed one")
          .isEqualTo(3);

        List<String> replacements = children.stream()
          .map(child -> child.getDescriptor().getOptions().stream()
            .filter(o -> "replace".equals(o.getName()))
            .map(OptionDescriptor::getValue)
            .map(String::valueOf)
            .findFirst()
            .orElseThrow(() -> new AssertionError("Child is missing its replace option")))
          .toList();
        assertThat(replacements)
          .describedAs("Each same-type child must retain its own distinct option value")
          .containsExactly("a", "b", "c");
    }

    /**
     * Each same-type child must actually run with its own option, so all of "a", "b", "c"
     * appear among the recipes that made changes (a collapse would leave the later
     * applications as no-ops and attribute only one).
     */
    @Test
    void compositeWithSameTypeChildrenAppliesEachDistinctOption() {
        rewriteRun(
          spec -> spec
            .recipe(client.prepareRecipe(
              "org.openrewrite.rpc.RewriteRpcTest$RecipeWithSameTypeChildren", Map.of()))
            .validateRecipeSerialization(false),
          text(
            "hello",
            "c",
            spec -> spec.afterRecipe(result -> {
                RecipesThatMadeChanges marker = result.getMarkers()
                  .findFirst(RecipesThatMadeChanges.class)
                  .orElseThrow(() -> new AssertionError("Expected RecipesThatMadeChanges marker"));

                List<String> executedReplacements = marker.getRecipes().stream()
                  .map(stack -> stack.get(stack.size() - 1))
                  .filter(leaf -> "org.openrewrite.text.FindAndReplace".equals(leaf.getName()))
                  .map(leaf -> leaf.getDescriptor().getOptions().stream()
                    .filter(o -> "replace".equals(o.getName()))
                    .map(OptionDescriptor::getValue)
                    .map(String::valueOf)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Executed FindAndReplace is missing its replace option")))
                  .toList();
                assertThat(executedReplacements)
                  .describedAs("All three same-type children must execute, each with its own distinct option")
                  .containsExactlyInAnyOrder("a", "b", "c");
            })
          )
        );
    }

    /**
     * When a composite recipe has consecutive sub-recipes that are all RpcRecipes
     * bound to the same RewriteRpc instance, the scheduler batches them into a
     * single BatchVisit RPC call. The remote runs all visitors in sequence and
     * the host fetches the final result at the end. This test verifies that
     * two consecutive same-RPC FindAndReplace recipes produce the correct final output.
     */
    @Test
    void consecutiveSameRpcRecipesAreBatchedAndProduceCorrectResult() {
        Recipe r1 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "step1"));
        Recipe r2 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "step1", "replace", "step2"));

        rewriteRun(
          spec -> spec
            .recipe(new CompositeRecipe(List.of(r1, r2))),
          text(
            "hello",
            "step2"
          )
        );
    }

    @Test
    void batchedChildChangesHonourCompositeCausesAnotherCycle() {
        var composite = new DeclarativeRecipe("composite", "Composite", "Composite.", emptySet(), null,
          URI.create("dummy:recipe.yml"), true, emptyList());
        composite.addUninitialized(client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "step1")));
        composite.addUninitialized(client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "step2")));
        composite.initialize(List.of());

        var ctx = new InMemoryExecutionContext();
        List<SourceFile> sources = List.of(PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build());
        composite.run(new InMemoryLargeSourceSet(sources), ctx, 2, 1);

        assertThat(ctx.getCycle()).isEqualTo(2);
    }

    /**
     * Verifies three consecutive same-RPC recipes. The scheduler should batch
     * all three into one BatchVisit and fetch only once at the end.
     */
    @Test
    void threeConsecutiveSameRpcRecipes() {
        Recipe r1 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "A"));
        Recipe r2 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "A", "replace", "B"));
        Recipe r3 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "B", "replace", "C"));

        rewriteRun(
          spec -> spec
            .recipe(new CompositeRecipe(List.of(r1, r2, r3))),
          text(
            "hello",
            "C"
          )
        );
    }

    /**
     * When a batch contains recipes where only some modify the tree,
     * only those recipes should appear in the RecipesThatMadeChanges marker.
     * Previously, all recipes in the batch were attributed regardless of
     * whether they actually modified the tree.
     */
    @Test
    void batchOnlyAttributesRecipesThatActuallyMadeChanges() {
        Recipe r1 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "A"));
        Recipe r2 = client.prepareRecipe("org.openrewrite.text.Find", Map.of("find", "NOMATCH_PATTERN"));
        Recipe r3 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "A", "replace", "B"));

        rewriteRun(
          spec -> spec
            .recipe(new CompositeRecipe(List.of(r1, r2, r3))),
          text(
            "hello",
            "B",
            spec -> spec.afterRecipe(result -> {
                RecipesThatMadeChanges marker = result.getMarkers()
                  .findFirst(RecipesThatMadeChanges.class)
                  .orElseThrow(() -> new AssertionError("Expected RecipesThatMadeChanges marker"));
                List<String> recipeNames = marker.getRecipes().stream()
                  .map(stack -> stack.get(stack.size() - 1).getName())
                  .toList();
                assertThat(recipeNames)
                  .describedAs("Only recipes that modified the tree should be attributed")
                  .contains("org.openrewrite.text.FindAndReplace")
                  .doesNotContain("org.openrewrite.text.Find");
            })
          )
        );
    }

    /**
     * When a batch of same-RPC recipes is followed by a non-RPC recipe,
     * the scheduler should flush the batch at the boundary and
     * then run the non-RPC recipe on the fetched result.
     */
    @Test
    void sameRpcBatchFollowedByNonRpcRecipe() {
        Recipe rpc1 = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "from-rpc"));
        Recipe local = new FindAndReplace("from-rpc", "from-local", null, null, null, null, null, null);

        rewriteRun(
          spec -> spec
            .recipe(new CompositeRecipe(List.of(rpc1, local))),
          text(
            "hello",
            "from-local"
          )
        );
    }

    /**
     * A single RPC recipe (no consecutive same-RPC peer) should behave
     * identically to the non-batched path — no batching, immediate getObject.
     */
    @Test
    void singleRpcRecipeNoBatch() {
        Recipe r = client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "only"));

        rewriteRun(
          spec -> spec
            .recipe(new CompositeRecipe(List.of(r))),
          text(
            "hello",
            "only"
          )
        );
    }

    /**
     * When an RPC batch visit throws an exception (e.g. a recipe visitor fails on the
     * remote side), the error must be visible: the source file should carry a Markup.Error
     * marker and the error should be recorded in the SourcesFileErrors data table.
     */
    @Test
    void batchVisitExceptionProducesErrorMarker() {
        // given
        // Two consecutive same-RPC recipes are required for the batch path to kick in
        Recipe r1 = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$ThrowingRpcRecipe", Map.of());
        Recipe r2 = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$ThrowingRpcRecipe", Map.of());

        var errors = new java.util.ArrayList<Throwable>();
        var ctx = new InMemoryExecutionContext(errors::add);
        var source = PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build();

        // when
        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(r1, r2)),
          new InMemoryLargeSourceSet(List.of(source)), ctx, 1, 1);

        // then
        assertThat(errors).isNotEmpty();

        List<Result> results = run.getChangeset().getAllResults();
        assertThat(results).isNotEmpty();
        assertThat(results.getFirst().getAfter().getMarkers().findFirst(Markup.Error.class))
          .describedAs("Source should carry Markup.Error so the failure is visible")
          .isPresent();
    }

    @Test
    void batchedDeletionIsRecordedAsSourceFileResult() {
        // given
        Recipe delete = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$DeletingRpcRecipe", Map.of());
        Recipe noChange = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "absent", "replace", "x"));
        var source = PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build();

        // when
        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(delete, noChange)),
          new InMemoryLargeSourceSet(List.of(source)), new InMemoryExecutionContext(), 1, 1);

        // then
        assertThat(run.getChangeset().getAllResults())
          .singleElement()
          .satisfies(r -> assertThat(r.getAfter()).isNull());
        List<SourcesFileResults.Row> rows = run.getDataTableRows(SourcesFileResults.class);
        assertThat(rows)
          .singleElement()
          .satisfies(row -> {
              assertThat(row.getSourcePath()).isEqualTo("test.txt");
              assertThat(row.getAfterSourcePath()).isEmpty();
              assertThat(row.getRecipe()).isEqualTo(DeletingRpcRecipe.class.getName());
          });
    }

    @Test
    void treeDeletedInBatchVisitIsNotServedAfterwards() {
        // given
        RpcRecipe delete = (RpcRecipe) client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$DeletingRpcRecipe", Map.of());
        var source = PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build();

        // when
        BatchVisitResponse response = client.batchVisit(source, new InMemoryExecutionContext(), null,
          List.of(new BatchVisit.BatchVisitItem(delete.getEditVisitor(), null)));

        // then
        assertThat(response.getResults())
          .singleElement()
          .satisfies(r -> assertThat(r.isDeleted()).isTrue());
        assertThat((Object) client.getObject(source.getId().toString(), PlainText.class.getName())).isNull();
    }

    @Test
    void markupAddedByRpcRecipeIsAttributed() {
        Recipe warn = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$WarningRpcRecipe", Map.of("message", "careful"));

        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(warn, Recipe.noop())),
          new InMemoryLargeSourceSet(List.of(PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        assertThat(run.getChangeset().getAllResults().getFirst().getAfter().getMarkers().findFirst(Markup.Warn.class))
          .hasValueSatisfying(w -> {
              assertThat(w.getRecipeName()).isEqualTo(WarningRpcRecipe.class.getName());
              assertThat(w.getRecipeInstanceName()).isEqualTo("Warning RPC recipe `careful`");
          });
    }

    @Test
    void attributionSurvivesALaterRpcRecipeEditingTheFile() {
        Recipe changeText = client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "goodbye"));

        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(new WarningRpcRecipe("careful"), changeText)),
          new InMemoryLargeSourceSet(List.of(PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        PlainText after = (PlainText) run.getChangeset().getAllResults().getFirst().getAfter();
        assertThat(after.getText()).isEqualTo("goodbye");
        assertThat(after.getMarkers().findFirst(Markup.Warn.class))
          .hasValueSatisfying(w -> {
              assertThat(w.getRecipeName()).isEqualTo(WarningRpcRecipe.class.getName());
              assertThat(w.getRecipeInstanceName()).isEqualTo("Warning RPC recipe `careful`");
          });
    }

    @Test
    void markupAddedInBatchIsAttributedWhenOneRecipeMadeChanges() {
        Recipe warn = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$WarningRpcRecipe", Map.of("message", "careful"));
        Recipe noChange = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "absent", "replace", "x"));

        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(warn, noChange)),
          new InMemoryLargeSourceSet(List.of(PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        assertThat(run.getChangeset().getAllResults().getFirst().getAfter().getMarkers().findFirst(Markup.Warn.class))
          .hasValueSatisfying(w -> assertThat(w.getRecipeName()).isEqualTo(WarningRpcRecipe.class.getName()));
    }

    @Test
    void batchFailureFlushedDuringALaterRecipeIsAttributedToTheBatchedRecipe() {
        // the second recipe's precondition keeps it out of the batch, so the batch is flushed during its turn
        Recipe throwing = client.prepareRecipe("org.openrewrite.rpc.RewriteRpcTest$ThrowingRpcRecipe", Map.of());
        Recipe gatedOut = new RpcRecipe(client, "gated-out", Recipe.noop().getDescriptor(), "edit:gated-out",
          TreeVisitor.noop(), null, null, List.of(), false, null);

        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(throwing, gatedOut)),
          new InMemoryLargeSourceSet(List.of(PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        assertThat(run.getChangeset().getAllResults().getFirst().getAfter().getMarkers().findFirst(Markup.Error.class))
          .hasValueSatisfying(err -> assertThat(err.getRecipeName()).isEqualTo(ThrowingRpcRecipe.class.getName()));
    }

    /**
     * Source files whose type the remote does not advertise via GetLanguages must
     * not be added to a BatchVisit. Without this gate the remote's receiver crashes
     * on the unknown type and the resulting exception is attached to the file as a
     * Markup.Error marker, falsely reporting the file as modified.
     */
    @Test
    void batchSkipsSourceFilesNotInRemoteLanguages() {
        // given
        // Two consecutive same-RPC recipes are required for the batch path to kick in
        Recipe r1 = client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "step1"));
        Recipe r2 = client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "step2"));

        // Quark is not in the hardcoded GetLanguages list, so the batch path must skip it.
        var quark = new org.openrewrite.quark.Quark(UUID.randomUUID(), Path.of("unknown.bin"), Markers.EMPTY, null, null);

        var ctx = new InMemoryExecutionContext();
        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(r1, r2)),
          new InMemoryLargeSourceSet(List.of(quark)), ctx, 1, 1);

        // then
        assertThat(run.getChangeset().getAllResults())
          .describedAs("Quark of an unsupported language type should pass through untouched")
          .allSatisfy(result -> assertThat(result.getAfter().getMarkers().findFirst(Markup.Error.class))
            .describedAs("No Markup.Error should be attached for an unsupported source type")
            .isEmpty());
    }

    @Test
    void batchedScanVisitsOnlyWhatAnUnbatchedScanAccepts() {
        // A peer moves a serializable scan precondition out of its scanner, so only this side applies it
        TreeVisitor<?, ExecutionContext> notExcluded =
          Preconditions.not(new FindSourceFiles("excluded.txt").getVisitor());
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(scanThenEditGatedBy(notExcluded, null), scanThenEditGatedBy(notExcluded, null))),
          new InMemoryLargeSourceSet(List.of(
            PlainText.builder().text("kept").sourcePath(Path.of("kept.txt")).build(),
            PlainText.builder().text("excluded").sourcePath(Path.of("excluded.txt")).build(),
            new org.openrewrite.quark.Quark(Tree.randomId(), Path.of("image.jpg"),
              Markers.build(List.of(new Unwritable())), null, null))),
          new InMemoryExecutionContext(errors::add), 1, 1);

        assertThat(errors).as("the Quark is never sent to the peer").isEmpty();
        // ScanThenEdit writes what it scanned into every text file
        assertThat(run.getChangeset().getAllResults())
          .extracting(r -> r.getAfter().getSourcePath() + "=" + r.getAfter().printAll())
          .containsExactlyInAnyOrder("kept.txt=kept:generated", "excluded.txt=kept:generated");
    }

    @Test
    void batchedPreconditionWritesNoDataTableRows() {
        TreeVisitor<?, ExecutionContext> mentionsKept =
          new Find("kept", null, null, null, null, null, null, null).getVisitor();

        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(
            scanThenEditGatedBy(mentionsKept, mentionsKept),
            scanThenEditGatedBy(mentionsKept, mentionsKept))),
          new InMemoryLargeSourceSet(List.of(PlainText.builder().text("kept").sourcePath(Path.of("kept.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        assertThat(run.getChangeset().getAllResults())
          .extracting(r -> r.getAfter().printAll())
          .containsExactly("kept:generated");
        assertThat(run.getDataTableRows(TextMatches.class)).isEmpty();
    }

    @Test
    void batchedEditPreconditionSeesTheEarlierRecipesEdits() {
        rewriteRun(
          spec -> spec
            .recipe(new CompositeRecipe(List.of(
              client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "kept")),
              editGatedBy(new Precondition("org.openrewrite.text.Find", Map.of("find", "kept"), null, null),
                "org.openrewrite.text.FindAndReplace", Map.of("find", "kept", "replace", "found")))))
            .cycles(1)
            .expectedCyclesThatMakeChanges(1),
          text(
            "hello",
            "found"
          )
        );
    }

    @Test
    void recipesGatedOnlyByTheirLanguageShareOneBatchVisit() {
        Recipe composite = new CompositeRecipe(List.of(
          editGatedBy(languageGate(PlainText.class.getName()),
            "org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "A")),
          editGatedBy(languageGate(PlainText.class.getName()),
            "org.openrewrite.text.FindAndReplace", Map.of("find", "A", "replace", "B")),
          // A peer whose visitor handles several tree types gates on any of them
          editGatedBy(new Precondition(null, null, "or",
              List.of(languageGate(PlainText.class.getName()), languageGate(Quark.class.getName()))),
            "org.openrewrite.text.FindAndReplace", Map.of("find", "B", "replace", "C"))));
        sentByClient.clear();

        RecipeRun run = new RecipeScheduler().scheduleRun(composite,
          new InMemoryLargeSourceSet(List.of(
            PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        assertThat(run.getChangeset().getAllResults()).extracting(r -> r.getAfter().printAll()).containsExactly("C");
        assertThat(sentByClient).filteredOn(method -> method.endsWith("Visit")).containsExactly("BatchVisit");
    }

    @Test
    void editPreconditionThatThrowsKeepsTheEarlierBatchedEdits() {
        // A language gate is checked while the batch is pending, and one naming a class the host lacks throws
        RecipeRun run = new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(
            client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "changed")),
            editGatedBy(languageGate("org.example.Missing"),
              "org.openrewrite.text.FindAndReplace", Map.of("find", "changed", "replace", "unreached")))),
          new InMemoryLargeSourceSet(List.of(
            PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          new InMemoryExecutionContext(), 1, 1);

        assertThat(run.getChangeset().getAllResults()).singleElement().satisfies(r -> {
            assertThat(((PlainText) r.getAfter()).getText()).isEqualTo("changed");
            assertThat(r.getAfter().getMarkers().findFirst(Markup.Error.class)).hasValueSatisfying(err ->
              assertThat(err.getRecipeName()).isEqualTo("org.openrewrite.text.FindAndReplace"));
        });
    }

    @Test
    void batchThatFailsAfterItsBatchVisitIsNotSentAgain() {
        ExecutionContext ctx = new InMemoryExecutionContext();
        DataTableExecutionContextView.view(ctx).setDataTableStore(new InMemoryDataTableStore() {
            @Override
            public <Row> void insertRow(DataTable<Row> dataTable, ExecutionContext ctx, Row row) {
                if (dataTable instanceof SourcesFileResults) {
                    throw new IllegalStateException("Unrecordable");
                }
                super.insertRow(dataTable, ctx, row);
            }
        });
        sentByClient.clear();

        new RecipeScheduler().scheduleRun(
          new CompositeRecipe(List.of(
            client.prepareRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "changed")),
            client.prepareRecipe("org.openrewrite.text.FindAndReplace",
              Map.of("find", "changed", "replace", "again")))),
          new InMemoryLargeSourceSet(List.of(
            PlainText.builder().text("hello").sourcePath(Path.of("test.txt")).build())),
          ctx, 1, 1);

        assertThat(sentByClient).filteredOn(method -> method.endsWith("Visit")).containsExactly("BatchVisit");
    }

    private static Precondition languageGate(String treeType) {
        return new Precondition(FindTreesOfType.class.getName(), Map.of("type", treeType), null, null);
    }

    /**
     * Builds the recipe as it arrives from a peer that sends its edit precondition with PrepareRecipe.
     */
    private Recipe editGatedBy(Precondition editPrecondition, String recipeName, Map<String, Object> options) {
        RpcRecipe prepared = (RpcRecipe) client.prepareRecipe(recipeName, options);
        String editVisitor = prepared.getEditVisitor();
        return client.recipeFromPrepareResponse(new PrepareRecipeResponse(editVisitor.substring("edit:".length()),
          prepared.getDescriptor(), editVisitor, List.of(editPrecondition), null, List.of(), null, List.of(), null, null));
    }

    /**
     * A tree carrying this marker can't be written as JSON, like the lazily loaded Quark in gh-9668.
     */
    static class Unwritable implements Marker {
        @Override
        public UUID getId() {
            return new UUID(0, 0);
        }

        @Override
        public <M extends Marker> M withId(UUID id) {
            throw new UnsupportedOperationException();
        }

        @JsonValue
        Object value() {
            throw new IllegalStateException("Unwritable");
        }
    }

    private RpcRecipe scanThenEditGatedBy(TreeVisitor<?, ExecutionContext> scanPrecondition,
                                          @Nullable TreeVisitor<?, ExecutionContext> editPrecondition) {
        RpcRecipe prepared = (RpcRecipe) client.prepareRecipe(ScanThenEdit.class.getName(), Map.of());
        String scanVisitor = requireNonNull(prepared.getScanVisitor());
        return new RpcRecipe(client, scanVisitor.substring("scan:".length()), prepared.getDescriptor(),
          prepared.getEditVisitor(), editPrecondition, scanVisitor, scanPrecondition, List.of(), false, null);
    }

    @Test
    void getCursor() {
        var parent = new Cursor(null, Cursor.ROOT_VALUE);
        var c1 = new Cursor(parent, 0);
        var c2 = new Cursor(c1, 1);

        Cursor clientC2 = server.getCursor(client.getCursorIds(c2), null);
        assertThat(clientC2.<Integer>getValue()).isEqualTo(1);
        assertThat(clientC2.getParentOrThrow().<Integer>getValue()).isEqualTo(0);
        assertThat(clientC2.getParentOrThrow(2).<String>getValue()).isEqualTo(Cursor.ROOT_VALUE);
    }

    /**
     * Prints the trees enclosing the one it marks, which is the cursor the printer was given.
     */
    @Value
    @With
    static class Enclosing implements Marker {
        UUID id;

        @Override
        public String print(Cursor cursor, UnaryOperator<String> commentWrapper, boolean verbose) {
            return cursor.getParentOrThrow(2).getPathAsStream(Tree.class::isInstance)
              .map(tree -> tree.getClass().getSimpleName())
              .collect(joining(",", "[", "]"));
        }
    }

    @Value
    @With
    static class Unreceivable implements Marker, RpcCodec<Unreceivable> {
        UUID id;

        @Override
        public void rpcSend(Unreceivable after, RpcSendQueue q) {
            q.getAndSend(after, Marker::getId);
        }

        @Override
        public Unreceivable rpcReceive(Unreceivable before, RpcReceiveQueue q) {
            throw new IllegalStateException("unreceivable");
        }
    }

    static class ChangeText extends PlainTextVisitor<Integer> {
        @Override
        public PlainText visitText(PlainText text, Integer p) {
            return text.withText("Hello World!");
        }
    }

    static class DispatchBackToOriginator extends PlainTextVisitor<Integer> {
        @Override
        public PlainText visitText(PlainText text, Integer p) {
            RewriteRpc serving = requireNonNull(RewriteRpc.current(), "expected the serving RewriteRpc to be discoverable");
            return (PlainText) requireNonNull(serving.visit(text, ChangeText.class.getName(), p));
        }
    }

    @EqualsAndHashCode(callSuper = false)
    @Value
    public static class WarningRpcRecipe extends Recipe {
        @Option(displayName = "Message", description = "The warning message.", example = "careful")
        String message;

        String displayName = "Warning RPC recipe";

        String description = "Test recipe that adds a warning during visit.";

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    return Markup.warn(text, new IllegalStateException(message));
                }
            };
        }
    }

    public static class ScanThenEdit extends ScanningRecipe<StringBuilder> {
        @Override
        public String getDisplayName() {
            return "Edit from scanned data";
        }

        @Override
        public String getDescription() {
            return "Uses data from both scanning and generation to edit every source file.";
        }

        @Override
        public StringBuilder getInitialValue(ExecutionContext ctx) {
            return new StringBuilder();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(StringBuilder acc) {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    if (acc.length() > 0) {
                        acc.append(',');
                    }
                    acc.append(text.getText());
                    return text;
                }
            };
        }

        @Override
        public java.util.Collection<? extends SourceFile> generate(StringBuilder acc, ExecutionContext ctx) {
            acc.append(":generated");
            return emptyList();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(StringBuilder acc) {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    return acc.length() == 0 ? text : text.withText(acc.toString());
                }
            };
        }
    }

    @EqualsAndHashCode(callSuper = false)
    @Value
    public static class CycleStateRecipe extends ScanningRecipe<int[]> {
        @Option(displayName = "Label", description = "The prepared recipe's label.", example = "first")
        String label;

        String displayName = "Share cycle-scoped state";
        String description = "Shares a cycle-scoped ledger across prepared recipes and phases.";

        @Override
        public int[] getInitialValue(ExecutionContext ctx) {
            return new int[1];
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(int[] acc) {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    acc[0]++;
                    record(ctx, "scan");
                    return text;
                }
            };
        }

        @Override
        public java.util.Collection<? extends SourceFile> generate(int[] acc, ExecutionContext ctx) {
            record(ctx, "generate" + acc[0]);
            return emptyList();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(int[] acc) {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    return text.withText(record(ctx, "edit" + acc[0]));
                }
            };
        }

        private String record(ExecutionContext ctx, String phase) {
            CycleLedger ledger = ctx.computeMessageIfAbsent("rpc.test.cycle-ledger", k -> new CycleLedger());
            Object cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
            if (ledger.cycle != cycle) {
                ledger.cycle = cycle;
                ledger.events.clear();
            }
            CycleStateRecipe current = ctx.getMessage(ExecutionContext.CURRENT_RECIPE);
            ledger.events.add(label + "." + phase + "[" + (current == null ? "none" : current.label) + "]");
            return String.join(",", ledger.events);
        }
    }

    private static class CycleLedger {
        Object cycle;
        final java.util.List<String> events = new java.util.ArrayList<>();
    }

    @SuppressWarnings("unused")
    public static class ThrowingRpcRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Throwing RPC recipe";
        }

        @Override
        public String getDescription() {
            return "Test recipe that throws during visit.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    throw new RuntimeException("boom from RPC");
                }
            };
        }
    }

    @SuppressWarnings("unused")
    public static class DeletingRpcRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "Deleting RPC recipe";
        }

        @Override
        public String getDescription() {
            return "Test recipe that deletes every plain text file.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new PlainTextVisitor<>() {
                @Override
                public @Nullable PlainText visitText(PlainText text, ExecutionContext ctx) {
                    return null;
                }
            };
        }
    }

    @SuppressWarnings("unused")
    static class RecipeWithRecipeList extends Recipe {
        @Override
        public String getDisplayName() {
            return "A recipe that has a recipe list";
        }

        @Override
        public String getDescription() {
            return "To verify that it is possible for a recipe list to be called over RPC.";
        }

        @Override
        public void buildRecipeList(RecipeList recipes) {
            recipes.recipe(new org.openrewrite.text.ChangeText("hello"));
        }
    }

    static class CausesAnotherCycleRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "A recipe that causes another cycle";
        }

        @Override
        public String getDescription() {
            return "To verify that causesAnotherCycle is carried over RPC.";
        }

        @Override
        public boolean causesAnotherCycle() {
            return true;
        }

        @Override
        public void buildRecipeList(RecipeList recipes) {
            recipes.recipe(new org.openrewrite.text.ChangeText("hello"));
        }
    }

    @SuppressWarnings("unused")
    static class RecipeWithSameTypeChildren extends Recipe {
        @Override
        public String getDisplayName() {
            return "A recipe with same-type children carrying distinct options";
        }

        @Override
        public String getDescription() {
            return "To verify each RPC-prepared child of the same recipe type keeps its own options.";
        }

        @Override
        public void buildRecipeList(RecipeList recipes) {
            recipes.recipe(new FindAndReplace("hello", "a", null, null, null, null, null, null));
            recipes.recipe(new FindAndReplace("a", "b", null, null, null, null, null, null));
            recipes.recipe(new FindAndReplace("b", "c", null, null, null, null, null, null));
        }
    }

    /**
     * A trivial resolver for testing that returns the existing marketplace without
     * requiring any actual dependency resolution.
     */
    class TestRecipeBundleResolver implements RecipeBundleResolver {
        @Override
        public String getEcosystem() {
            return "runtime";
        }

        @Override
        public RecipeBundleReader resolve(RecipeBundle bundle) {
            return new RecipeBundleReader() {
                @Override
                public RecipeBundle getBundle() {
                    return bundle;
                }

                @Override
                public RecipeMarketplace read() {
                    return marketplace;
                }

                @Override
                public RecipeDescriptor describe(RecipeListing listing) {
                    return TEXT_RECIPES.activateRecipes(listing.getName()).getDescriptor();
                }

                @Override
                public Recipe prepare(RecipeListing listing, Map<String, Object> options) {
                    // Use RecipeLoader to instantiate directly, avoiding recursive marketplace lookup
                    return new RecipeLoader(null).load(listing.getName(), options);
                }
            };
        }
    }

    @Test
    void declarativeRecipeOfAJarPassesOptionsToARecipeOfAnRpcPeer() {
        // A recipe of a peer, such as one of Python or JavaScript, has an id that is no class on a JAR's
        // class loader, so the JAR's YAML reaches it only through the peer, with its options.
        Environment env = Environment.builder()
          .load(new YamlResourceLoader(new ByteArrayInputStream(
            //language=yml
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: test.UsesPeer
              displayName: Uses a recipe of a peer
              description: Test.
              recipeList:
                - peer.FindAndReplace:
                    find: hello
                    replace: bye
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: test.MisspellsPeerOption
              displayName: Misspells an option of a recipe of a peer
              description: Test.
              recipeList:
                - peer.FindAndReplace:
                    find: hello
                    replac: bye
              """.getBytes()), URI.create("jar.yml"), null, getClass().getClassLoader(), emptyList()))
          .load(new ResourceLoader() {
              @Override
              public @Nullable Recipe loadRecipe(String recipeName, RecipeDetail... details) {
                  return loadRecipe(recipeName, Map.of());
              }

              @Override
              public @Nullable Recipe loadRecipe(String recipeName, Map<String, Object> options) {
                  return "peer.FindAndReplace".equals(recipeName) ?
                    client.prepareRecipe("org.openrewrite.text.FindAndReplace", options) : null;
              }

              @Override
              public Collection<Recipe> listRecipes() {
                  return emptyList();
              }

              @Override
              public Collection<RecipeDescriptor> listRecipeDescriptors() {
                  return emptyList();
              }

              @Override
              public Collection<NamedStyles> listStyles() {
                  return emptyList();
              }

              @Override
              public Collection<CategoryDescriptor> listCategoryDescriptors() {
                  return emptyList();
              }

              @Override
              @SuppressWarnings("deprecation")
              public Map<String, List<RecipeExample>> listRecipeExamples() {
                  return Map.of();
              }
          })
          .build();

        Recipe usesPeer = env.activateRecipes("test.UsesPeer");
        assertThat(usesPeer.getRecipeList()).singleElement().isInstanceOf(RpcRecipe.class);
        assertThat(usesPeer.validateAll()).flatMap(Validated::failures).isEmpty();
        rewriteRun(
          // A recipe prepared by a peer is not serialized
          spec -> spec.recipe(usesPeer).validateRecipeSerialization(false),
          text("hello", "bye")
        );

        assertThat(env.activateRecipes("test.MisspellsPeerOption").validateAll())
          .flatMap(Validated::failures)
          .singleElement()
          .satisfies(failure -> {
              assertThat(failure.getProperty()).isEqualTo("peer.FindAndReplace.replac");
              assertThat(failure.getMessage()).startsWith("is not an option of this recipe; valid options are: find, replace");
          });
    }

    @Test
    void withOptionsPreparesTheRecipeAgainOnThePeer() {
        Recipe prepared = client.prepareRecipe("org.openrewrite.text.FindAndReplace", Map.of("find", "hello", "replace", "unused"));

        Recipe configured = prepared.withOptions(Map.of("find", "hello", "replace", "bye"));

        assertThat(configured).isInstanceOf(RpcRecipe.class).isNotSameAs(prepared);
        rewriteRun(
          spec -> spec.recipe(configured).validateRecipeSerialization(false),
          text("hello", "bye")
        );
    }
}
