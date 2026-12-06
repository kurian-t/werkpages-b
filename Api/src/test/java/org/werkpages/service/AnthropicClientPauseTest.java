package org.werkpages.service;

import com.sun.net.httpserver.HttpServer;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THE REAL CLIENT, AGAINST A REAL SOCKET, COUNTING REAL REQUESTS.
 *
 * <h2>Why this exists separately from the pipeline tests</h2>
 *
 * <p>The pipeline tests assert {@code verify(never())} on a MOCKED {@code AnthropicClient}. That
 * proves the callers stop asking. It proves nothing whatever about this class's own enforcement,
 * because the thing under test was replaced by a stand-in - and this class is where the only
 * outbound request in the system is actually made.
 *
 * <p>So here the real {@code AnthropicClient} is pointed at a local HTTP server that counts every
 * request it receives. With the switch off, each gated method must leave that counter at zero.
 *
 * <h2>And the continuation loop</h2>
 *
 * <p>{@code reviewManager} is a loop: a turn that uses the search tool sends a request, reads the
 * result and sends again. A check at method entry would be passed once and the loop would keep
 * billing afterwards, so an operator pausing mid-conversation would be ignored for the rest of it.
 * The stub answers the first request with a {@code tool_use} turn, which is what makes the client
 * want to send a second one, and the switch is thrown between the two.
 */
class AnthropicClientPauseTest {

    private HttpServer stub;
    private Vertx vertx;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile String nextBody = "{}";
    private String endpoint;

    @BeforeEach
    void startStub() throws Exception {
        vertx = Vertx.vertx();
        requests.set(0);
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/messages", exchange -> {
            requests.incrementAndGet();
            byte[] out = nextBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        stub.start();
        endpoint = "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1/messages";
    }

    @AfterEach
    void stopStub() throws Exception {
        if (stub != null) stub.stop(0);
        if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get();
    }

    private AnthropicClient client(boolean allowed) {
        return new AnthropicClient(vertx, "test-key-not-a-real-credential")
            .withEndpoint(endpoint)
            .withProcessingSwitch(() -> allowed);
    }

    private static final AnthropicClient.ManagerProfile SUBJECT =
        new AnthropicClient.ManagerProfile(1L, "Priya Raman", "Halverson Logistics",
                                           "Dispatch Lead", "GB", null, null, 0);

    @Test
    @DisplayName("with the switch off, every gated method sends zero HTTP requests")
    void offSendsNothingAtAll() throws Exception {
        AnthropicClient paused = client(false);

        assertRefused(paused.reviewManager(SUBJECT, List.of()), "manager review");
        assertRefused(paused.resolveIdentity(new AnthropicClient.IdentityQuestion(
            "Priya Raman", "Halverson Logistics", "Dispatch Lead", "GB", 1,
            List.of("search_submitted: name=\"Priya Raman\""), List.of())), "identity resolution");
        assertRefused(paused.evaluatePair(SUBJECT, SUBJECT), "duplicate evaluation");

        assertEquals(0, requests.get(),
            "the real client sent nothing: this is the enforcement a mocked client cannot show");
    }

    @Test
    @DisplayName("with the switch on, the same calls do reach the socket")
    void onDoesReachTheSocket() throws Exception {
        /*
          THE CONTROL. Without it, "zero requests" is also what a broken endpoint, a wrong path or
          a stub that never started would produce, and the test above would pass for the wrong
          reason.
        */
        nextBody = new JsonObject()
            .put("content", new io.vertx.core.json.JsonArray().add(new JsonObject()
                .put("type", "text").put("text", "{}")))
            .put("usage", new JsonObject().put("input_tokens", 1).put("output_tokens", 1))
            .put("model", "claude-test")
            .encode();

        AnthropicClient live = client(true);
        try {
            live.evaluatePair(SUBJECT, SUBJECT).toCompletionStage().toCompletableFuture().get();
        } catch (Exception whateverTheBodyParsesTo) {
            // The response shape is not what this test is about. Reaching the socket is.
        }
        assertTrue(requests.get() >= 1,
            "the stub was reachable and the client does send when permitted");
    }

    /**
     * THE SWITCH IS RE-CHECKED BEFORE EVERY SEND, so a continuation cannot outlive a pause.
     *
     * <p>The stub replies to the first request with a {@code tool_use} turn, which is what makes
     * {@code reviewManager} loop round and send again. The switch is flipped off as that first
     * request is served, so the second send is the one that must not happen.
     *
     * <p>Exactly one request therefore proves the per-send check: a method-entry check alone would
     * have let the loop continue and produced two or more.
     */
    @Test
    @DisplayName("a continuation re-checks the switch and stops mid-conversation")
    void aContinuationStopsWhenTheSwitchGoesOff() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean allowed =
            new java.util.concurrent.atomic.AtomicBoolean(true);

        // A turn that asks to use a tool, so the client wants another round trip.
        nextBody = new JsonObject()
            .put("stop_reason", "tool_use")
            .put("content", new io.vertx.core.json.JsonArray()
                .add(new JsonObject().put("type", "server_tool_use")
                                     .put("id", "srvtoolu_1")
                                     .put("name", "web_search")
                                     .put("input", new JsonObject().put("query", "x"))))
            .put("usage", new JsonObject().put("input_tokens", 1).put("output_tokens", 1))
            .put("model", "claude-test")
            .encode();

        stub.removeContext("/v1/messages");
        stub.createContext("/v1/messages", exchange -> {
            requests.incrementAndGet();
            allowed.set(false);                 // the operator pauses, mid-conversation
            byte[] out = nextBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });

        AnthropicClient client = new AnthropicClient(vertx, "test-key-not-a-real-credential")
            .withEndpoint(endpoint)
            .withProcessingSwitch(allowed::get);

        try {
            client.reviewManager(SUBJECT, List.of())
                  .toCompletionStage().toCompletableFuture().get();
        } catch (Exception expectedEither) {
            // Refused mid-loop, or the stub's turn did not parse. Either way the count is the point.
        }

        assertEquals(1, requests.get(),
            "one request went out before the pause and none after it: the check is in front of "
          + "every send, not once per method");
    }

    private static void assertRefused(io.vertx.core.Future<?> call, String operation)
            throws Exception {
        Exception raised = assertThrows(Exception.class,
            () -> call.toCompletionStage().toCompletableFuture().get());
        Throwable cause = raised;
        while (cause != null && !(cause instanceof AnthropicClient.ProcessingPaused)) {
            cause = cause.getCause();
        }
        assertNotNull(cause, "expected a ProcessingPaused for " + operation + ", got: " + raised);
        assertTrue(cause.getMessage().contains(operation), cause.getMessage());
    }
}
