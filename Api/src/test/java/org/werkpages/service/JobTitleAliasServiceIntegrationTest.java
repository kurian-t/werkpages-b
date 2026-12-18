package org.werkpages.service;

import com.sun.net.httpserver.HttpServer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.integration.SharedPostgres;
import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.repository.JobTitleAliasRepository;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THE WHOLE JOURNEY: an unrecognised title, a recommendation, a decision, and what it changes.
 *
 * <h2>Why this lives in the service package</h2>
 *
 * <p>{@code AnthropicClient.withEndpoint} is a package-private test seam, deliberately: pointing
 * the real client at a stub is something its own tests do, not something any caller should be able
 * to. Failsafe claims a class by its NAME rather than its package, so a Testcontainers test can sit
 * here and still run in the integration phase.
 *
 * <h2>Why the real client against a real socket, and not a mock</h2>
 *
 * <p>Every assertion here that matters is about something a mock would have removed. Whether a
 * paused switch spends nothing is a property of the CLIENT and the LEDGER together; whether a
 * decision takes effect is a property of a database TRIGGER; whether a second operator pressing the
 * same button pays twice is a property of a UNIQUE INDEX. A mocked client with a mocked repository
 * would assert that this class calls the methods it calls, which is not a fact anybody needs.
 *
 * <h2>The money assertions</h2>
 *
 * <p>Three, and each was a real incident in this product's history or an avoided one:
 *
 * <ul>
 *   <li><b>Nothing is reserved while AI processing is off.</b> A reservation taken and released
 *       leaves ledger rows, and briefly holds the fingerprint, which is the one thing that could
 *       make resuming look like duplicate work.</li>
 *   <li><b>One question is paid for once.</b> The fingerprint index refuses the second.</li>
 *   <li><b>A question that keeps failing stops being asked.</b> A failure writes no alias row, by
 *       design, so without a bound the pass would pay for it again on every run for ever.</li>
 * </ul>
 */
@Testcontainers
class JobTitleAliasServiceIntegrationTest {

    static SharedPostgres.Db postgres =
        SharedPostgres.databaseFor(JobTitleAliasServiceIntegrationTest.class);

    static Pool pool;
    static Vertx vertx;
    static JobTitleAliasRepository repo;
    static AiBudgetRepository      budget;

    static HttpServer stub;
    static String     endpoint;

    /** What the stub answers next, and how many requests it has actually received. */
    static final AtomicReference<String> nextText = new AtomicReference<>("{}");
    static final AtomicInteger requests = new AtomicInteger();
    /** When set, the stub answers with this status instead of a readable body. */
    static final AtomicInteger nextStatus = new AtomicInteger(200);
    /**
     * Holds the stub's reply, so two passes can genuinely overlap.
     *
     * <p>Without it "concurrent" would mean "issued close together", and the first call would
     * usually have settled before the second looked - which is the one arrangement in which the
     * deduplication under test is not exercised at all.
     */
    static final AtomicReference<java.util.concurrent.CountDownLatch> gate =
        new AtomicReference<>(null);

    /**
     * The AI processing switch, wired into BOTH places production wires it.
     *
     * <p>{@code MeteredCall} checks it so a paused platform reserves nothing, and the client checks
     * it immediately before every send because it is the only place a request leaves. Testing one
     * of those would prove nothing about the other, and it is the pair that makes a pause cost
     * nothing and lose nothing.
     */
    static final AtomicBoolean aiAllowed = new AtomicBoolean(true);

    static long engineeringManagerId;

    @BeforeAll
    static void setUpAll() throws Exception {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();

        vertx = Vertx.vertx();
        pool = PgPool.pool(new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(5));

        repo   = new JobTitleAliasRepository(pool);
        budget = new AiBudgetRepository(pool);

        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/messages", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            java.util.concurrent.CountDownLatch held = gate.get();
            if (held != null) {
                try { held.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            int status = nextStatus.get();
            String reply = status == 200
                ? new JsonObject()
                    .put("content", new JsonArray().add(new JsonObject()
                        .put("type", "text").put("text", nextText.get())))
                    .put("usage", new JsonObject().put("input_tokens", 400)
                                                  .put("output_tokens", 40))
                    .encode()
                : "{\"error\":\"nope\"}";
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        stub.start();
        endpoint = "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1/messages";
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (stub != null) stub.stop(0);
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        requests.set(0);
        nextStatus.set(200);
        gate.set(null);
        aiAllowed.set(true);
        MeteredCall.useProcessingSwitch(aiAllowed::get);

        await(pool.query("DELETE FROM job_title_alias_applications").execute());
        await(pool.query("DELETE FROM job_title_aliases").execute());
        await(pool.query("DELETE FROM ai_budget_reservations").execute());
        await(pool.query("DELETE FROM ai_budget_days").execute());
        await(pool.query("TRUNCATE managers, users, companies CASCADE").execute());
        await(pool.query("DELETE FROM role_aliases").execute());
        /*
          The catalogue is a fixture, not a given: V116 ships 405 titles and an assertion about
          which spelling won would otherwise depend on whichever of them happens to be near the
          input. The same reasoning as RoleNormalizationIntegrationTest.
        */
        await(pool.query(
            "TRUNCATE job_titles, job_title_aliases, job_title_alias_applications").execute());
        engineeringManagerId = await(pool.preparedQuery("""
                INSERT INTO job_titles (title, match_key, source)
                VALUES ($1, normalize_role_title($1), 'curated') RETURNING id
                """)
            .execute(Tuple.of("Software Engineering Manager"))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    @AfterEach
    void unpause() {
        /* Process-wide and static, so a test that pauses it must put it back for everything else. */
        aiAllowed.set(true);
        MeteredCall.useProcessingSwitch(() -> true);
    }

    private static JobTitleAliasService service() {
        return new JobTitleAliasService(repo, budget,
            new AnthropicClient(vertx, "test-key-not-a-real-credential")
                .withEndpoint(endpoint)
                .withProcessingSwitch(aiAllowed::get));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // What the pass asks about
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class WhatItAsksAbout {

        @Test
        void asksOncePerDistinctTitleNotOncePerProfile() throws Exception {
            /*
              THE COST PROPERTY THE WHOLE DESIGN TURNS ON. Four profiles sharing one misspelling
              are ONE question. Paying per profile is what a naive implementation does and it is
              four hundred times the bill on the real corpus.
            */
            for (int i = 0; i < 4; i++) insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");

            JsonObject summary = await(service().resolveUnresolved(10));

            assertEquals(1, requests.get(), "four profiles, one question");
            assertEquals(1, summary.getInteger("proposed"));
        }

        @Test
        void skipsTitlesTheCatalogueAlreadyHolds() throws Exception {
            insertManager("Software Engineering Manager");
            answer("existing", "Software Engineering Manager", "Same job.");

            JsonObject summary = await(service().resolveUnresolved(10));

            assertEquals(0, requests.get(),
                "a title the catalogue holds is canonical by definition and needs no judgement");
            assertEquals(0, summary.getInteger("proposed"));
        }

        @Test
        void doesNotAskAgainAboutATitleThatAlreadyHasAnAnswer() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            assertEquals(1, requests.get());

            await(service().resolveUnresolved(10));

            /*
              AND THE ALIAS ROW IS WHAT STOPS IT, not the ledger. The fingerprint cannot: a question
              that FAILED has to be askable again, so its ordinal has to be able to move. What makes
              an ANSWERED question permanent is the row itself, which findUnresolvedTitles excludes
              on. Reading the two as one mechanism is how a design ends up either paying twice or
              stranding a title for ever.
            */
            assertEquals(1, requests.get(), "a stored recommendation is not re-asked");
        }

        @Test
        void offersTheCatalogueAsCandidatesAndNothingElse() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));

            JsonObject stored = candidatesOf("software engineer manager");
            JsonArray offered = stored.getJsonArray("offered");
            assertEquals(1, offered.size());
            /*
              CATALOGUE ONLY. canonical_id is a foreign key into job_titles, so an "existing"
              answer can only ever name a curated title; offering a popular-but-uncurated spelling
              would invite an answer the store cannot hold.
            */
            assertEquals("Software Engineering Manager",
                         offered.getJsonObject(0).getString("title"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Money
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Money {

        @Test
        void aPausedSwitchReservesNothingAndSendsNothing() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            aiAllowed.set(false);

            JsonObject summary = await(service().resolveUnresolved(10));

            assertEquals(0, requests.get(), "no request may leave while processing is off");
            assertEquals(0L, reservationCount(), "and no reservation may be taken either");
            assertEquals("ai_paused",
                summary.getJsonArray("titles").getJsonObject(0).getString("status"));
            /*
              AND NOTHING IS RECORDED. The queue keeps its place: turning the switch back on has to
              be a resumption, not a retry of a thousand refusals, and a stored "insufficient" here
              would have cached a verdict nobody gave.
            */
            assertNull(stateOf("software engineer manager"));
        }

        @Test
        void twoOperatorsAskingAtOnceOnlyPayOnce() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");

            /*
              THE REQUIREMENT, EXACTLY AS PUT: deduplicate concurrent calls BEFORE cost. Two admins
              on the same screen both press the button, both read a queue with no alias row for
              this title, and both are about to ask the same question.

              The first is held at the socket so the overlap is real rather than lucky. While it is
              in flight its reservation sits in 'dispatched', which countAttempts deliberately does
              NOT count - so the second caller computes the SAME ordinal, reserves the SAME
              fingerprint, and the unique index refuses it before any money is spent. Counting
              in-flight work instead would hand the second caller the next ordinal, a key nothing
              holds, and both would pay.
            */
            var held = new java.util.concurrent.CountDownLatch(1);
            gate.set(held);

            Future<JsonObject> first = service().resolveUnresolved(10);
            for (int i = 0; i < 200 && requests.get() == 0; i++) Thread.sleep(25);
            assertEquals(1, requests.get(), "the first pass should be at the socket by now");

            JsonObject second = await(service().resolveUnresolved(10));

            assertEquals("already_in_flight",
                second.getJsonArray("titles").getJsonObject(0).getString("status"),
                "the second operator must be refused, not charged");
            assertEquals(1, requests.get(), "and must not have reached the provider");

            held.countDown();
            gate.set(null);
            await(first);
            assertEquals(1, requests.get(), "one question, one paid call");
        }

        @Test
        void aQuestionThatKeepsFailingStopsBeingAsked() throws Exception {
            insertManager("Software Engineer Manager");
            nextStatus.set(500);

            /*
              Three paid attempts, then it goes to a person. A failure writes no alias row - a
              failure is not a verdict - so without this bound the pass pays for the same broken
              question on every run for ever. CandidateIdentityResolver documents having had
              exactly that bug in the other direction: no retry at all, and one transient failure
              stranded a candidate permanently and invisibly.
            */
            for (int i = 0; i < 3; i++) {
                JsonObject summary = await(service().resolveUnresolved(10));
                assertEquals("failed",
                    summary.getJsonArray("titles").getJsonObject(0).getString("status"),
                    "attempt " + (i + 1) + " should report as a failure");
            }
            assertEquals(3, requests.get());

            JsonObject fourth = await(service().resolveUnresolved(10));
            assertEquals("attempts_exhausted",
                fourth.getJsonArray("titles").getJsonObject(0).getString("status"));
            assertEquals(3, requests.get(), "the fourth attempt must not be paid for");
        }

        @Test
        void aRefreshIsNotLockedOutByTheFailureBound() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            assertEquals(1, requests.get());

            /*
              FOUR DELIBERATE RE-ASKS, one past the failure allowance. The bound exists to stop
              paying for ever for a question that never answers; a refresh is a question that HAS
              answered and that somebody has chosen to put again. One counter serving both would
              lock a title out of ever being reconsidered, which is the opposite of what refreshing
              is for.
            */
            for (int i = 0; i < 4; i++) {
                await(pool.preparedQuery("UPDATE job_title_aliases SET prompt_version = 0 "
                                       + "WHERE title_normalized = $1")
                    .execute(Tuple.of("software engineer manager")));
                JsonObject summary = await(service().refreshProposals(10));
                assertEquals(1, summary.getInteger("proposed"),
                    "refresh " + (i + 1) + " should have produced a recommendation");
            }
            assertEquals(5, requests.get(), "one original and four refreshes");
        }

        @Test
        void spendingIsRecordedAgainstItsOwnWorkstream() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));

            Row day = await(pool.preparedQuery(
                    "SELECT workstream, reserved_cents, settled_cents FROM ai_budget_days "
                  + "WHERE workstream = $1 AND day = current_date")
                .execute(Tuple.of(AiBudgetRepository.WS_TITLE_ALIAS))
                .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null));

            /*
              ITS OWN ACCOUNT, which is why V139 widened the CHECK rather than reusing 'research'.
              Sharing a cap means a heavy discovery day starves title resolution, or the reverse,
              with nothing in the ledger saying which.
            */
            assertNotNull(day, "the title pass must spend from the title workstream");
            assertTrue(day.getInteger("settled_cents") > 0, "and must settle what it spent");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Storing the recommendation
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class StoringTheRecommendation {

        @Test
        void storesAnExistingRecommendationPointingAtTheCatalogueRow() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "A grammatical variant.");

            await(service().resolveUnresolved(10));

            Row alias = await(repo.byKey("software engineer manager"));
            assertEquals("existing", alias.getString("recommendation"));
            assertEquals("proposed", alias.getString("state"));
            assertEquals("ai", alias.getString("source"));
            assertEquals(engineeringManagerId, alias.getLong("canonical_id"));
            assertEquals("A grammatical variant.", alias.getString("rationale"));
        }

        @Test
        void aProposalHousesNothingAtAll() throws Exception {
            long id = insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));

            /*
              THE ASSERTION THE PANEL'S WHOLE DESIGN RESTS ON. house_job_title reads
              state = 'approved' only, so a recommendation nobody has decided on must leave both
              the existing row and a brand new one spelt exactly as they were typed.
            */
            assertEquals("Software Engineer Manager", titleOf(id));
            long later = insertManager("Software Engineer Manager");
            assertEquals("Software Engineer Manager", titleOf(later),
                "a proposal must not house a write");
        }

        @Test
        void storesInsufficientAsAnAnswerRatherThanLosingIt() throws Exception {
            insertManager("Software Engineer Manager");
            nextText.set("{\"recommendation\":\"insufficient\",\"reason\":\"Too vague.\"}");

            await(service().resolveUnresolved(10));

            Row alias = await(repo.byKey("software engineer manager"));
            /*
              Recorded, because "I could not tell" is what stops the same question being paid for
              on every future pass, and an admin can still decide by hand.
            */
            assertEquals("insufficient", alias.getString("recommendation"));
            assertNull(alias.getLong("canonical_id"));
            assertNull(alias.getString("proposed_title"));
        }

        @Test
        void aRefreshReplacesAProposalAndNeverADecision() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "First opinion.");
            await(service().resolveUnresolved(10));

            /* A decision, then a refresh that must not touch it. */
            await(service().decide("software engineer manager", "approved", null, null));
            answer("existing", "Software Engineering Manager", "Second opinion.");
            await(pool.preparedQuery(
                    "UPDATE job_title_aliases SET prompt_version = 0 WHERE title_normalized = $1")
                .execute(Tuple.of("software engineer manager")));

            JsonObject summary = await(service().refreshProposals(10));

            assertEquals(0, summary.getInteger("proposed"),
                "a decision is a person's and no automated pass revisits it");
            assertEquals("First opinion.", rationaleOf("software engineer manager"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The decision, and what it changes
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class TheDecision {

        @Test
        void approvingAnExistingTitleHousesEveryLaterWrite() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));

            JsonObject decided =
                await(service().decide("software engineer manager", "approved", null, null));

            assertEquals("approved", decided.getString("state"));
            long later = insertManager("Software Engineer Manager");
            assertEquals("Software Engineering Manager", titleOf(later),
                "the decision governs every write from now on");
            assertEquals("Software Engineer Manager", submittedOf(later),
                "and what was actually typed is still on the row");
        }

        @Test
        void approvingAMissingTitleCuratesItAndRecordsPromotedNotApproved() throws Exception {
            insertManager("Dental Hygienist");
            answer("new", "Dental Hygienist", "A real job the catalogue lacks.");
            await(service().resolveUnresolved(10));

            JsonObject decided =
                await(service().decide("dental hygienist", "approved", null, null));

            /*
              NOT 'approved'. V138's two conflict triggers make an approved alias whose key the
              catalogue holds impossible in BOTH orders, deliberately: a spelling the catalogue
              holds is canonical by definition. 'promoted' is the state that case ends in, and the
              service decides which one applies from the KEYS rather than asking the admin for a
              combination the database refuses.
            */
            assertEquals("promoted", decided.getString("state"));
            assertEquals("Dental Hygienist", decided.getString("title"));
            assertTrue(catalogueHolds("Dental Hygienist"),
                "and the title is now in the catalogue");
        }

        @Test
        void approvingANewTitleUnderADifferentKeyMakesAnAliasForTheVariant() throws Exception {
            insertManager("Dental Hygenist");
            answer("new", "Dental Hygienist", "A misspelling of a job the catalogue lacks.");
            await(service().resolveUnresolved(10));

            JsonObject decided =
                await(service().decide("dental hygenist", "approved", null, null));

            /*
              TWO THINGS AT ONCE, and the second is the one that was missing from the first draft
              of this design: the title enters the catalogue AND the misspelling becomes an
              approved alias for it, because the keys differ and nothing else would house the
              spelling people actually typed.
            */
            assertEquals("approved", decided.getString("state"));
            assertTrue(catalogueHolds("Dental Hygienist"));
            long later = insertManager("Dental Hygenist");
            assertEquals("Dental Hygienist", titleOf(later),
                "the misspelling must house to the title that was just curated");
        }

        @Test
        void theAdminsOwnSpellingWinsOverTheProposal() throws Exception {
            insertManager("Dental Hygenist");
            answer("new", "Dental Hygienist", "A real job.");
            await(service().resolveUnresolved(10));

            await(service().decide("dental hygenist", "approved",
                                   "Registered Dental Hygienist", null));

            assertTrue(catalogueHolds("Registered Dental Hygienist"));
            assertFalse(catalogueHolds("Dental Hygienist"),
                "the model's proposal is a suggestion, not the decision");
        }

        @Test
        void rejectingChangesNothingWhatsoever() throws Exception {
            long id = insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));

            await(service().decide("software engineer manager", "rejected", null, null));

            assertEquals("rejected", stateOf("software engineer manager"));
            assertEquals("Software Engineer Manager", titleOf(id));
            long later = insertManager("Software Engineer Manager");
            assertEquals("Software Engineer Manager", titleOf(later),
                "a rejection leaves the spelling exactly as it is");
        }

        @Test
        void aTitleAlreadyDecidedCannotBeDecidedAgain() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            await(service().decide("software engineer manager", "approved", null, null));

            Throwable failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> service().decide("software engineer manager", "rejected", null, null)
                        .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS))
                .getCause();

            assertInstanceOf(ServiceException.class, failure);
            assertEquals(409, ((ServiceException) failure).getStatusCode(),
                "two admins on the same screen must not silently overwrite each other");
        }

        @Test
        void aDecisionOnATitleWithNoProposalIsANotFound() {
            Throwable failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> service().decide("no such title", "approved", null, null)
                        .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS))
                .getCause();

            assertInstanceOf(ServiceException.class, failure);
            assertEquals(404, ((ServiceException) failure).getStatusCode());
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Applying it to what is already stored
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class ApplyingToStoredRows {

        @Test
        void previewCountsTheRowsAndTheApplyRewritesExactlyThose() throws Exception {
            long a = insertManager("Software Engineer Manager");
            long b = insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            await(service().decide("software engineer manager", "approved", null, null));

            JsonObject preview = await(service().preview("software engineer manager"));
            assertEquals(2L, preview.getLong("affectedRows"));

            JsonObject applied = await(service().apply("software engineer manager",
                                                       preview.getString("fingerprint"), null));

            assertTrue(applied.getBoolean("applied"));
            assertEquals(2, applied.getInteger("rows"));
            assertEquals("Software Engineering Manager", titleOf(a));
            assertEquals("Software Engineering Manager", titleOf(b));
        }

        @Test
        void aStalePreviewIsRefusedAndWritesNothing() throws Exception {
            long id = insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            await(service().decide("software engineer manager", "approved", null, null));

            JsonObject applied = await(service().apply("software engineer manager",
                                                       "a-digest-from-another-time", null));

            /*
              The admin approved a SET of rows. A digest from another time is not that set, so the
              apply aborts rather than rewriting whatever happens to be there now.
            */
            assertFalse(applied.getBoolean("applied"));
            assertEquals("stale_preview", applied.getString("reason"));
            assertEquals("Software Engineer Manager", titleOf(id));
        }

        @Test
        void aProposalCannotBeApplied() throws Exception {
            insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));

            Throwable failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> service().apply("software engineer manager", "whatever", null)
                        .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS))
                .getCause();

            assertInstanceOf(ServiceException.class, failure);
            assertEquals(409, ((ServiceException) failure).getStatusCode(),
                "nothing is rewritten on the strength of a recommendation alone");
        }

        @Test
        void aPromotedTitleCanStillBeAppliedToTheRowsThatSpeltItDifferently() throws Exception {
            /*
              The keys are equal, so there is no alias - but the stored rows may still read
              "dental hygienist" in lower case while the catalogue holds "Dental Hygienist". The
              apply is what brings the history into line, and it must work for this state too.
            */
            long id = insertManager("dental hygienist");
            answer("new", "Dental Hygienist", "A real job.");
            await(service().resolveUnresolved(10));
            JsonObject decided = await(service().decide("dental hygienist", "approved", null, null));
            assertEquals("promoted", decided.getString("state"));

            JsonObject preview = await(service().preview("dental hygienist"));
            JsonObject applied = await(service().apply("dental hygienist",
                                                       preview.getString("fingerprint"), null));

            assertTrue(applied.getBoolean("applied"));
            assertEquals("Dental Hygienist", titleOf(id));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Withdrawing
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Withdrawing {

        @Test
        void retiringPutsBackWhatItCanProveItChanged() throws Exception {
            long id = insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            await(service().decide("software engineer manager", "approved", null, null));
            JsonObject preview = await(service().preview("software engineer manager"));
            await(service().apply("software engineer manager",
                                  preview.getString("fingerprint"), null));
            assertEquals("Software Engineering Manager", titleOf(id));

            JsonObject retired = await(service().retire("software engineer manager", null));

            assertEquals(1, retired.getInteger("reverted"));
            assertEquals("Software Engineer Manager", titleOf(id));
            assertEquals("retired", stateOf("software engineer manager"));
        }

        @Test
        void aPromotedTitleHasNoAliasToWithdraw() throws Exception {
            insertManager("Dental Hygienist");
            answer("new", "Dental Hygienist", "A real job.");
            await(service().resolveUnresolved(10));
            await(service().decide("dental hygienist", "approved", null, null));

            Throwable failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> service().retire("dental hygienist", null)
                        .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS))
                .getCause();

            /*
              Refused, because there is nothing to withdraw: the title is curated under its own
              spelling and the catalogue block houses it. Offering a withdrawal here would offer
              something the database cannot do.
            */
            assertInstanceOf(ServiceException.class, failure);
            assertEquals(409, ((ServiceException) failure).getStatusCode());
        }

        @Test
        void theAuditSurvivesTheWithdrawal() throws Exception {
            long id = insertManager("Software Engineer Manager");
            answer("existing", "Software Engineering Manager", "Same job.");
            await(service().resolveUnresolved(10));
            await(service().decide("software engineer manager", "approved", null, null));
            JsonObject preview = await(service().preview("software engineer manager"));
            await(service().apply("software engineer manager",
                                  preview.getString("fingerprint"), null));
            await(service().retire("software engineer manager", null));

            JsonObject audit = await(service().applications("software engineer manager", 50, 0));

            assertEquals(1, audit.getInteger("count"));
            JsonObject row = audit.getJsonArray("applications").getJsonObject(0);
            assertEquals("reverted", row.getString("outcome"));
            /*
              reverted_to is read back AFTER the housing trigger ran, so an imperfect restore says
              so rather than being recorded as a clean one.
            */
            assertEquals("Software Engineer Manager", row.getString("revertedTo"));
            assertEquals(String.valueOf(id), row.getString("rowId"));
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static void answer(String recommendation, String title, String reason) {
        JsonObject reply = new JsonObject().put("recommendation", recommendation)
                                          .put("reason", reason);
        if (title != null) reply.put("title", title);
        nextText.set(reply.encode());
    }

    private static boolean catalogueHolds(String title) throws Exception {
        return await(pool.preparedQuery("SELECT 1 FROM job_titles WHERE title = $1")
            .execute(Tuple.of(title)).map(rs -> rs.iterator().hasNext()));
    }

    private static String stateOf(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT state FROM job_title_aliases WHERE title_normalized = $1")
            .execute(Tuple.of(key))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next().getString("state") : null));
    }

    private static String rationaleOf(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT rationale FROM job_title_aliases WHERE title_normalized = $1")
            .execute(Tuple.of(key))
            .map(rs -> rs.iterator().next().getString("rationale")));
    }

    private static JsonObject candidatesOf(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT candidates FROM job_title_aliases WHERE title_normalized = $1")
            .execute(Tuple.of(key))
            .map(rs -> rs.iterator().next().getJsonObject("candidates")));
    }

    private static long reservationCount() throws Exception {
        return await(pool.query("SELECT count(*)::BIGINT AS n FROM ai_budget_reservations")
            .execute().map(rs -> rs.iterator().next().getLong("n")));
    }

    private static long insertManager(String title) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers(name, company, title, image, status, approval_status,
                                     overall_rating, reviews_count, category_averages)
                VALUES ($1, 'Co', $2, 'img', 'active', 'approved', 0, 0, '{}')
                RETURNING id
                """)
            .execute(Tuple.of("Person-" + UUID.randomUUID().toString().substring(0, 8), title))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static String titleOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("title")));
    }

    private static String submittedOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title_submitted FROM managers WHERE id = $1")
            .execute(Tuple.of(id))
            .map(rs -> rs.iterator().next().getString("title_submitted")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
