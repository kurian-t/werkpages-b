package org.werkpages.service;

import com.sun.net.httpserver.HttpServer;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WHAT THE CLIENT DOES WITH THE REPLY, against a real socket.
 *
 * <h2>Why these assertions and not others</h2>
 *
 * <p>An {@code existing} recommendation is applied to the job title of every real person carrying
 * the submitted spelling. So the one thing this class must never do is pass on a title nobody
 * offered. A hallucinated title would otherwise reach {@code job_title_aliases.canonical_id},
 * where a foreign key would reject it at write time - a later, far less legible place to find out,
 * and one that reports as a database error rather than as the model having made something up.
 *
 * <p>The other cases are the same shape: a reply this code cannot act on becomes
 * {@code insufficient} with a reason that says what happened, because "could not tell" is a
 * first-class answer here and a 500 is not.
 */
class TitleRecommendationTest {

    private HttpServer stub;
    private Vertx vertx;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>("");
    private volatile String nextText = "{}";
    private String endpoint;

    @BeforeEach
    void startStub() throws Exception {
        vertx = Vertx.vertx();
        requests.set(0);
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/messages", exchange -> {
            requests.incrementAndGet();
            lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(),
                                           StandardCharsets.UTF_8));
            String reply = new JsonObject()
                .put("content", new JsonArray().add(
                    new JsonObject().put("type", "text").put("text", nextText)))
                .put("usage", new JsonObject().put("input_tokens", 400)
                                              .put("output_tokens", 40))
                .encode();
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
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

    private static final List<AnthropicClient.TitleCandidate> OFFERED = List.of(
        new AnthropicClient.TitleCandidate("Software Engineering Manager", 3, 0.91),
        new AnthropicClient.TitleCandidate("Engineering Manager", 14, 0.62));

    private static final AnthropicClient.TitleQuestion QUESTION =
        new AnthropicClient.TitleQuestion("Software Engineer Manager", 11, OFFERED);

    private AnthropicClient.TitleRecommendation ask(String replyText) throws Exception {
        nextText = replyText;
        return client(true).recommendTitle(QUESTION)
            .toCompletionStage().toCompletableFuture().get();
    }

    @Nested
    @DisplayName("the three answers it is allowed to give")
    class TheThreeAnswers {

        @Test
        @DisplayName("an existing title the candidate list actually offered is passed through")
        void existingIsPassedThrough() throws Exception {
            var answer = ask("""
                {"recommendation":"existing","title":"Software Engineering Manager",
                 "reason":"A grammatical variant of the same words."}""");

            assertEquals("existing", answer.recommendation());
            assertEquals("Software Engineering Manager", answer.title());
            assertEquals("A grammatical variant of the same words.", answer.reason());
        }

        @Test
        @DisplayName("a new title is passed through with the spelling the model gave")
        void newIsPassedThrough() throws Exception {
            var answer = ask("""
                {"recommendation":"new","title":"Dental Hygienist","reason":"Not in the list."}""");

            assertEquals("new", answer.recommendation());
            assertEquals("Dental Hygienist", answer.title());
        }

        @Test
        @DisplayName("insufficient carries no title at all")
        void insufficientCarriesNoTitle() throws Exception {
            var answer = ask("""
                {"recommendation":"insufficient","title":"Something","reason":"Too vague."}""");

            assertEquals("insufficient", answer.recommendation());
            /*
              Even where the model volunteered one. An "I could not tell" that still names a title
              is the shape most likely to be read downstream as a decision, and the alias store's
              own CHECK requires an insufficient row to carry neither a canonical id nor a
              proposal.
            */
            assertNull(answer.title(), "an insufficient answer must name nothing");
        }
    }

    @Nested
    @DisplayName("replies this code refuses to act on")
    class RepliesItRefuses {

        @Test
        @DisplayName("a title nobody offered is refused, not forwarded")
        void inventedTitleIsRefused() throws Exception {
            var answer = ask("""
                {"recommendation":"existing","title":"Software Engineering Director",
                 "reason":"Close enough."}""");

            /*
              THE ASSERTION THIS WHOLE CLASS EXISTS FOR. Forwarding this would either write a
              foreign key violation or, worse, match some unrelated catalogue row by title later.
              The reason has to NAME the title, so an operator reading the proposal can see that
              the model made it up rather than that the system is broken.
            */
            assertEquals("insufficient", answer.recommendation());
            assertNull(answer.title());
            assertTrue(answer.reason().contains("Software Engineering Director"),
                "the refusal must quote what was named: " + answer.reason());
            assertTrue(answer.reason().contains("not one of the catalogue titles offered"),
                "the refusal must say why: " + answer.reason());
        }

        @Test
        @DisplayName("an offered title is matched past case and spacing, not refused on them")
        void matchingIsForgivingAboutWhitespace() throws Exception {
            var answer = ask("""
                {"recommendation":"existing","title":"software  engineering   MANAGER",
                 "reason":"Same job."}""");

            /*
              The opposite failure, and just as bad: refusing a correct answer because the model
              echoed it in lower case would turn every good recommendation into "could not tell".
              The CATALOGUE's own text is what comes back, never the model's rendering of it.
            */
            assertEquals("existing", answer.recommendation());
            assertEquals("Software Engineering Manager", answer.title());
        }

        @Test
        @DisplayName("a recommendation word this code does not know becomes insufficient")
        void unknownRecommendationBecomesInsufficient() throws Exception {
            var answer = ask("""
                {"recommendation":"maybe","title":"Engineering Manager","reason":"Not sure."}""");

            assertEquals("insufficient", answer.recommendation());
            assertNull(answer.title());
            assertTrue(answer.reason().contains("maybe"), answer.reason());
        }

        @Test
        @DisplayName("a new recommendation with no title becomes insufficient")
        void newWithoutATitleBecomesInsufficient() throws Exception {
            var answer = ask("""
                {"recommendation":"new","reason":"Something should be added."}""");

            assertEquals("insufficient", answer.recommendation());
            assertTrue(answer.reason().contains("did not give one"), answer.reason());
        }

        @Test
        @DisplayName("prose around the JSON is tolerated")
        void proseAroundTheJsonIsTolerated() throws Exception {
            var answer = ask("""
                Here is my answer:
                ```json
                {"recommendation":"existing","title":"Engineering Manager","reason":"Same job."}
                ```
                """);

            assertEquals("existing", answer.recommendation());
            assertEquals("Engineering Manager", answer.title());
        }

        @Test
        @DisplayName("a reply with no JSON in it at all fails rather than inventing an answer")
        void noJsonFails() {
            nextText = "I would rather not say.";
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> client(true).recommendTitle(QUESTION)
                        .toCompletionStage().toCompletableFuture().get());

            /*
              A FAILURE, not an insufficient. The three answers above are things the model SAID;
              this is a reply that could not be read at all, and recording "could not tell" for it
              would cache a verdict nobody gave and stop the question ever being asked again.
            */
            assertTrue(failure.getCause().getMessage().contains("no JSON object"),
                failure.getCause().getMessage());
        }
    }

    @Nested
    @DisplayName("what it sends, and when it sends nothing")
    class TheRequestItself {

        @Test
        @DisplayName("with AI processing off it sends no request at all")
        void pausedSendsNothing() {
            nextText = """
                {"recommendation":"existing","title":"Engineering Manager","reason":"x"}""";
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> client(false).recommendTitle(QUESTION)
                        .toCompletionStage().toCompletableFuture().get());

            assertInstanceOf(AnthropicClient.ProcessingPaused.class, failure.getCause());
            assertEquals(0, requests.get(),
                "the real client sent nothing, which a mocked one could not have shown");
        }

        @Test
        @DisplayName("the candidates and the usage count are in the prompt")
        void thePromptCarriesTheEvidence() throws Exception {
            ask("""
                {"recommendation":"existing","title":"Engineering Manager","reason":"x"}""");

            JsonObject sent = new JsonObject(lastRequestBody.get());
            String prompt = sent.getJsonArray("messages").getJsonObject(0).getString("content");

            /*
              The usage count is part of the judgement, not decoration: a spelling eleven people
              carry is a different proposition from one somebody typed once, and a model asked to
              be cautious needs to know which it is looking at.
            */
            assertTrue(prompt.contains("Software Engineer Manager"), prompt);
            assertTrue(prompt.contains("11"), prompt);
            assertTrue(prompt.contains("Software Engineering Manager"), prompt);
            assertTrue(prompt.contains("Engineering Manager"), prompt);
            assertTrue(prompt.contains("0.91"), prompt);
        }

        @Test
        @DisplayName("no search tool is offered: this is a vocabulary question, not a fact")
        void noSearchTool() throws Exception {
            ask("""
                {"recommendation":"insufficient","reason":"x"}""");

            JsonObject sent = new JsonObject(lastRequestBody.get());
            /*
              Whether "Software Engineer Manager" means the same job as "Software Engineering
              Manager" is a question about THIS product's vocabulary. Nothing on the public
              internet is evidence about it, so a search here would spend money importing somebody
              else's conventions. TITLE_MAX_SEARCHES being zero is what lets MeteredCall reserve a
              real worst case, so the absence is load-bearing rather than tidiness.
            */
            assertNull(sent.getJsonArray("tools"), "no tools should be offered");
            assertEquals(0, AnthropicClient.TITLE_MAX_SEARCHES);
        }

        @Test
        @DisplayName("a title that is blank is refused without a request")
        void blankTitleIsRefusedLocally() {
            assertThrows(java.util.concurrent.ExecutionException.class,
                () -> client(true).recommendTitle(
                        new AnthropicClient.TitleQuestion("   ", 0, OFFERED))
                    .toCompletionStage().toCompletableFuture().get());
            assertEquals(0, requests.get());
        }
    }
}
