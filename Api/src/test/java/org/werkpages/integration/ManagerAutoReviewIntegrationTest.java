package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.MergeSuggestionsRepository;
import org.werkpages.service.AnthropicClient;
import org.werkpages.service.ManagerAutoReviewService;

import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * THE AUTOMATED FIRST PASS, against a real database and a mocked model.
 *
 * <h2>What is under test, and what is not</h2>
 *
 * <p>Not the model's judgement. That is measured in shadow mode against decisions a person made,
 * and no assertion here could stand in for it. What is under test is everything around the call:
 * which submissions never reach it, what happens when it fails, and the rule that nothing is
 * both corrected and published in the same step.
 *
 * <p>The client is mocked, so no test spends money. The pom keeps {@code ANTHROPIC_API_KEY} out
 * of the test environment for the same reason: a metered allowance burned by a test run is not
 * hypothetical here, it has happened.
 *
 * <h2>Why the fail-closed tests are the important ones</h2>
 *
 * <p>An automated approval is irreversible in the way that matters: a profile under a real
 * person's name becomes public and starts attracting ratings. Every path that could end in one
 * by accident - a timeout, an unreadable body, a verdict outside the enum, a famous name, an
 * account the system distrusts - is asserted to leave the row exactly where it was.
 */
@Testcontainers
class ManagerAutoReviewIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("manager_auto_review")
        .withUsername("test")
        .withPassword("test");

    static Pool                       pool;
    static ManagerRepository          managers;
    static MergeSuggestionsRepository suggestions;

    long companyId;
    UUID submitter;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations").load().migrate();
        pool = PgPool.pool(new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(5));
        managers    = new ManagerRepository(pool);
        suggestions = new MergeSuggestionsRepository(pool);
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (pool != null) pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE notifications, manager_url_history, company_stats_live").execute());
        await(pool.query("TRUNCATE manager_auto_reviews, merge_suggestions, high_profile_figures, "
            + "manager_proof_challenges, banned_users, reviews, managers, users, companies CASCADE")
            .execute());
        companyId = insertCompany("Acme Logistics");
        submitter = insertUser("auth0|mar-sub", "MarSub");
    }

    // ── fail closed ──────────────────────────────────────────────────────────

    @Test
    void anApiFailureRecordsAnErrorAndLeavesTheSubmissionWhereItWas() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList()))
            .thenReturn(Future.failedFuture(new RuntimeException("Anthropic API error 529")));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("error", latestVerdict(id));
        assertEquals("pending_approval", statusOf(id), "a failed call must never publish");
        assertFalse(actedOn(id), "and must never claim to have done anything");
        /*
          The reason is kept. A path that spends money and leaves no trace of why it failed
          cannot be debugged six weeks later, which is when anybody looks.
        */
        assertTrue(latestReason(id).contains("529"), latestReason(id));
    }

    @Test
    void aVerdictOutsideTheEnumIsAnErrorRatherThanAGuess() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList()))
            .thenReturn(Future.failedFuture(new IllegalStateException("verdict outside the enum: yes")));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("error", latestVerdict(id));
        assertEquals("pending_approval", statusOf(id));
    }

    @Test
    void theRowIsStampedEvenWhenTheCallFailed() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList()))
            .thenReturn(Future.failedFuture(new RuntimeException("timeout")));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        /*
          Otherwise the sweep picks the same row up every night for ever, paying each time. A
          failure is a decision about this row and it is recorded as one.
        */
        assertNotNull(stampOf(id), "auto_reviewed_at is what stops the sweep retrying for ever");
        assertEquals("error", outcomeOf(id));
    }

    /**
     * PAUSING IS NOT A DECISION, AND MUST COST NOTHING.
     *
     * <p>The operator's AI switch is a spend control. It has to be usable at will: switch off,
     * switch on, and find the queue exactly as it was.
     *
     * <p>It was not. {@code reviewManager} throws {@link AnthropicClient.ProcessingPaused} while
     * the switch is off, the recover above treated that like any other failure, and so every row
     * the sweep touched during a pause was written an {@code error} verdict AND stamped with
     * {@code auto_reviewed_at}. The sweep only ever selects {@code auto_reviewed_at IS NULL}, so
     * those rows left the queue permanently, unjudged, up to fifty per pass. Turning the switch
     * back on did not bring them back.
     *
     * <p>{@code MeteredCall} already states the intended contract in as many words: nothing is
     * attempted, "which is what lets the switch going back on resume rather than retry". This
     * path simply did not honour it.
     *
     * <p>Contrast {@link #theRowIsStampedEvenWhenTheCallFailed}, directly above, which must keep
     * working: a real API failure IS a decision about the row and is still recorded and stamped,
     * so the sweep does not pay for it again every night. The difference is that a paused call
     * never reached the provider and cost nothing, so there is nothing to record and no reason
     * to give up on the row.
     */
    @Test
    void pausingAiProcessingRecordsNothingAndLeavesTheRowQueued() throws Exception {
        long id = insertPending("Paula Winterhalter");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList()))
            .thenReturn(Future.failedFuture(new AnthropicClient.ProcessingPaused("manager review")));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertNull(stampOf(id),
            "a paused call must leave auto_reviewed_at null, or the sweep never looks at this "
            + "row again and the operator has silently lost it by using their own switch");
        assertEquals(0L, verdictCount(id),
            "and must write no verdict at all: nothing was asked, so there is nothing to record");
        assertEquals("pending_approval", statusOf(id), "the submission stays exactly where it was");
    }

    /** And the row is still judgeable the moment the switch goes back on. */
    @Test
    void aRowSkippedWhilePausedIsJudgedNormallyAfterwards() throws Exception {
        long id = insertPending("Paula Winterhalter");

        AnthropicClient paused = mock(AnthropicClient.class);
        when(paused.reviewManager(any(), anyList()))
            .thenReturn(Future.failedFuture(new AnthropicClient.ProcessingPaused("manager review")));
        await(service(paused, ManagerAutoReviewService.Mode.SHADOW).review(id));

        AnthropicClient resumed = mock(AnthropicClient.class);
        when(resumed.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve", "Reads fine.",
                new JsonObject(), "high", 700, 120, "claude-haiku-5-5", 4, "none",
                new JsonObject().put("corroboration", "nothing found"))));

        await(service(resumed, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("approve", latestVerdict(id),
            "resuming must pick the row up again, which is the whole point of not stamping it");
        assertNotNull(stampOf(id));
    }


    // ── the repair preview for rows burned before the pause fix ──────────────

    /**
     * THE REPAIR SET IS NARROW, AND THIS PROVES WHAT IT EXCLUDES.
     *
     * <p>The pause fix above stops rows being burned from here on. It does nothing for the rows
     * burned BEFORE it, which are still sitting outside the sweep's selection with a stamp they
     * should never have received. {@code
     * db/preflight/pause_burned_auto_reviews_preview.sql} finds them.
     *
     * <p>This test holds that script's section 3 - the query that decides exactly which managers a
     * repair would touch - against a database seeded with one of each case. <b>The query text here
     * is the script's, deliberately duplicated</b>: a targeting rule nobody can test is a targeting
     * rule nobody should run against production, and the whole risk of this repair is over-reach.
     *
     * <p>The four cases, and why only the first is repairable:
     *
     * <ol>
     *   <li><b>burned and nothing since</b> - the pause wrote the stamp, the manager is still
     *       pending, nothing has judged it. REPAIRABLE;</li>
     *   <li><b>burned, then judged for real</b> - a later genuine verdict exists, so
     *       {@code auto_reviewed_at} is that verdict's stamp and not the pause's. Clearing it
     *       would re-spend money on an answered question;</li>
     *   <li><b>burned, then decided by a person</b> - an admin has approved it. The AI queue has
     *       no further business with a row a human has ruled on, and requeueing it would put an
     *       approved manager back in front of the model;</li>
     *   <li><b>a genuine provider failure</b> - dispatched, possibly billed, deliberately given up
     *       on so the sweep does not pay again every night. This is the case a blanket
     *       "reset everything with auto_review_outcome = 'error'" would wrongly sweep up, and
     *       excluding it is the entire reason the repair matches on the pause message.</li>
     * </ol>
     */
    @Test
    void theRepairPreviewTargetsOnlyRowsBurnedByThePause() throws Exception {
        String pauseMsg = "AI processing is switched off, so no manager review call was made";

        long burnedOnly   = insertPending("Burned Only");
        long judgedAfter  = insertPending("Judged After");
        long decidedByHuman = insertPending("Decided By Human");
        long realFailure  = insertPending("Real Failure");

        // 1. burned by the pause, nothing since.
        recordPauseBurn(burnedOnly, pauseMsg);

        // 2. burned, then a genuine verdict arrived afterwards.
        recordPauseBurn(judgedAfter, pauseMsg);
        recordRealVerdict(judgedAfter, "approve", "reads fine");

        // 3. burned, then an admin approved it.
        recordPauseBurn(decidedByHuman, pauseMsg);
        await(pool.preparedQuery("UPDATE managers SET approval_status = 'approved' WHERE id = $1")
            .execute(Tuple.of(decidedByHuman)));

        // 4. a real provider failure, which must stay given up on.
        recordRealError(realFailure, "upstream returned 529 after 3 attempts");

        List<Long> repairable = await(pool.preparedQuery("""
                WITH latest AS (
                    SELECT DISTINCT ON (manager_id)
                           manager_id, id AS review_id, verdict, reason, created_at
                      FROM manager_auto_reviews
                     ORDER BY manager_id, created_at DESC, id DESC
                )
                SELECT m.id
                  FROM managers m
                  JOIN latest   l ON l.manager_id = m.id
                 WHERE l.verdict = 'error'
                   AND l.reason LIKE 'AI processing is switched off%'
                   AND m.approval_status     = 'pending_approval'
                   AND m.auto_review_outcome = 'error'
                 ORDER BY m.id
                """).execute()
            .map(rs -> { List<Long> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getLong("id")); return out; }));

        assertEquals(List.of(burnedOnly), repairable,
            "only the row burned by the pause and untouched since is repairable. judgedAfter="
          + judgedAfter + " was answered, decidedByHuman=" + decidedByHuman + " was ruled on by a "
          + "person, realFailure=" + realFailure + " was dispatched and may have been billed");

        /*
          AND THE MESSAGE IS DOING ALL THE WORK, which is worth pinning down because the obvious
          alternative discriminator does NOT exist.

          `record` is called with its verdict argument null on EVERY failure path, so model,
          confidence and the token counts are null on a genuine provider failure exactly as they
          are on a paused one - V121's auto_review_model_verdicts_name_the_model constraint
          exempts 'error' precisely so that is allowed. `realFailure` above is therefore seeded
          the way production actually writes it, with no model, and it is STILL excluded. That is
          the proof that the prefix match alone separates the two, and that a null model must
          never be read as evidence of a pause.
        */
        Row consistency = await(pool.preparedQuery("""
                SELECT count(*)               AS total,
                       count(DISTINCT reason) AS distinct_messages,
                       count(*) FILTER (WHERE acted) AS acted
                  FROM manager_auto_reviews
                 WHERE verdict = 'error' AND reason LIKE 'AI processing is switched off%'
                """).execute().map(rs -> rs.iterator().next()));
        assertEquals(3L, consistency.getLong("total"), "three pause rows were seeded");
        assertEquals(1L, consistency.getLong("distinct_messages"),
            "the pause message comes from one constructor, so every matched row carries the "
          + "identical text - more than one means the match is catching something else");
        assertEquals(0L, consistency.getLong("acted"),
            "and a pause acted on nothing, because nothing was ever asked");
    }

    /** A row exactly as the pre-fix recover wrote it: error verdict, pause message, stamp set. */
    private void recordPauseBurn(long managerId, String pauseMessage) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews (manager_id, verdict, subject_status, reason)
                VALUES ($1, 'error', 'pending_approval', $2)
                """).execute(Tuple.of(managerId, pauseMessage)));
        await(pool.preparedQuery("""
                UPDATE managers SET auto_review_outcome = 'error', auto_reviewed_at = now()
                 WHERE id = $1
                """).execute(Tuple.of(managerId)));
    }

    /**
     * A genuine provider failure, seeded exactly as production writes one.
     *
     * <p><b>No model and no token counts</b>, because the recover passes a null verdict on every
     * failure path. Seeding a model here would have made the test pass for the wrong reason and
     * would have hidden that the message prefix is the only thing separating this from a pause.
     */
    private void recordRealError(long managerId, String reason) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews (manager_id, verdict, subject_status, reason)
                VALUES ($1, 'error', 'pending_approval', $2)
                """).execute(Tuple.of(managerId, reason)));
        await(pool.preparedQuery("""
                UPDATE managers SET auto_review_outcome = 'error', auto_reviewed_at = now()
                 WHERE id = $1
                """).execute(Tuple.of(managerId)));
    }

    /** A real verdict arriving after a pause row, which takes over the stamp. */
    private void recordRealVerdict(long managerId, String verdict, String reason)
            throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews
                    (manager_id, verdict, subject_status, reason, model, prompt_version,
                     confidence)
                VALUES ($1, $2, 'pending_approval', $3, 'claude-haiku-5-5', 4, 'high')
                """).execute(Tuple.of(managerId, verdict, reason)));
        await(pool.preparedQuery("""
                UPDATE managers SET auto_review_outcome = 'approved', auto_reviewed_at = now()
                 WHERE id = $1
                """).execute(Tuple.of(managerId)));
    }

    // ── the hard gates, which the model never sees past ──────────────────────

    @Test
    void aHighProfileFigureIsNeverJudgedByTheModelAtAll() throws Exception {
        long id = insertPending("Elon Musk");
        await(pool.preparedQuery("INSERT INTO high_profile_figures (manager_id, note) VALUES ($1,'test')")
            .execute(Tuple.of(id)));
        AnthropicClient client = mock(AnthropicClient.class);

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("gated", latestVerdict(id));
        assertEquals("high_profile_figure", latestGate(id));
        assertEquals("pending_approval", statusOf(id));
        /*
          NOT CALLED. The proof-of-work system owns this case, and asking the model about it
          would both spend a token on a decision already made and invite it to disagree.
        */
        verify(client, never()).reviewManager(any(), anyList());
    }

    /**
     * AN UNLINKED COMPANY IS NOT AN UNNAMED ONE, and it is judged.
     *
     * <p>This test asserted the opposite until 2026-12-02: that the row was gated
     * {@code no_company} and the model was never called. <b>Read its own fixture.</b> It inserts
     * {@code company = 'Acme Logistics'} with {@code company_id = NULL} - the employer is written
     * right there - and the old gate refused it anyway, because the gate tested
     * {@code company_id IS NULL}, which is the link to a company ROW rather than the answer to who
     * somebody works for. The capture path saves exactly this shape whenever it is over the
     * 12-per-day company creation cap.
     *
     * <p>So the operator saw "AI: refused to judge, stopped by a rule before it was judged:
     * no_company" against submissions that named their employer perfectly well, and the reason
     * given was not what had happened.
     *
     * <p>The old comment argued a manager with no company entity "must not publish", which is
     * true and is not this gate's business: publication is decided in {@code judge()}, where a
     * correction holds the row and FULL mode additionally requires corroboration. Refusing to
     * form an opinion is a different act from refusing to publish, and this rule was doing the
     * first while claiming the second.
     */
    @Test
    void anEmployerNamedButNotLinkedToACompanyRowIsStillJudged() throws Exception {
        long id = await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, submitted_by) "
              + "VALUES ('Dale Winterbourne','Acme Logistics',NULL,'Manager','active',"
              + "'pending_approval',0,0,'{}'::jsonb,$1,$2) RETURNING id")
            .execute(Tuple.of("no-company-" + UUID.randomUUID(), submitter))
            .map(rs -> rs.iterator().next().getLong("id")));
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve", "Nothing found online. Reads fine.",
                new JsonObject(), "medium", 700, 120, "claude-haiku-5-5", 4, "none",
                new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertNull(latestGate(id), "a named employer must not be refused for lacking a company row");
        assertEquals("approve", latestVerdict(id));

        // And the employer it names is what the model was asked about, not a blank.
        ArgumentCaptor<AnthropicClient.ManagerProfile> sent =
            ArgumentCaptor.forClass(AnthropicClient.ManagerProfile.class);
        verify(client).reviewManager(sent.capture(), anyList());
        assertEquals("Acme Logistics", sent.getValue().company());
    }

    /**
     * AND A GENUINELY BLANK EMPLOYER IS JUDGED TOO, rather than refused.
     *
     * <p>The model holds a {@code web_search} tool, and "who does this named person with this
     * title in this city work for" is a question it can attempt. An employer it finds comes back
     * as a correction on {@code company}, which {@code isCosmetic} cannot verify, so it is
     * substantive and holds the row for a person to confirm - nothing is published on an employer
     * the model inferred.
     *
     * <p>Asserted at the gate rather than on the verdict: whether the search succeeds is the
     * model's business and varies, but being allowed to try is this code's business and must not.
     */
    @Test
    void aSubmissionWithABlankEmployerIsJudgedRatherThanRefused() throws Exception {
        long id = await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, submitted_by) "
              /*
                An EMPTY STRING, not null: managers.company is NOT NULL, so "no employer given"
                is '' in this schema and a null would fail the insert rather than exercise the
                case. Found by writing it the obvious way first.
              */
              + "VALUES ('Maureen Achebe','',NULL,'Operations Manager','active',"
              + "'pending_approval',0,0,'{}'::jsonb,$1,$2) RETURNING id")
            .execute(Tuple.of("blank-company-" + UUID.randomUUID(), submitter))
            .map(rs -> rs.iterator().next().getLong("id")));
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("hold",
                "Corroborated online: a staff page names her at Grand River Transit.",
                new JsonObject().put("company", new JsonObject()
                    .put("from", "").put("to", "Grand River Transit")),
                "medium", 900, 160, "claude-haiku-5-5", 4, "corroborated",
                new JsonObject().put("corroboration", "staff page"))));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertNull(latestGate(id), "a blank employer is a question for the search, not a refusal");
        verify(client).reviewManager(any(), anyList());

        // The found employer is recorded as a proposal and the row is held, never approved on it.
        assertEquals("hold", latestVerdict(id));
        assertEquals("Grand River Transit",
            latestCorrections(id).getJsonObject("company").getString("to"));
    }

    @Test
    void anAccountTheSystemDistrustsIsGated() throws Exception {
        await(pool.preparedQuery("UPDATE users SET confidence = 30 WHERE id = $1")
            .execute(Tuple.of(submitter)));
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("submitter_confidence_below_watch", latestGate(id));
    }

    @Test
    void aBannedSubmitterIsGated() throws Exception {
        long id = insertPending("Dale Winterbourne");
        // banned_by is TEXT - who banned them, recorded as a name rather than a foreign key.
        await(pool.preparedQuery(
                "INSERT INTO banned_users (user_id, reason, banned_by) VALUES ($1,'test','admin')")
            .execute(Tuple.of(submitter)));
        AnthropicClient client = mock(AnthropicClient.class);

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("submitter_banned", latestGate(id));
    }

    @Test
    void anEmailAddressInTheNameIsGatedWithoutAskingAnybody() throws Exception {
        long id = insertPending("dale@acme.com");
        AnthropicClient client = mock(AnthropicClient.class);

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        // A privacy leak rather than a matter of judgement, so it is decided in SQL.
        assertEquals("name_contains_contact_details", latestGate(id));
        verify(client, never()).reviewManager(any(), anyList());
    }

    @Test
    void anOrdinaryNameWithAnApostropheOrAnAccentIsNotGated() throws Exception {
        /*
          THE GUARD ON THE JUNK GATE. A rule that reads "mostly letters" is one bad regex away
          from refusing every name with a diacritic, and the people it would refuse are exactly
          the ones least able to tell that it happened. Two were already caught this way: the
          Unicode property syntax PostgreSQL rejects outright, and a control-character range
          that matched any name containing a 'u'.
        */
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve", "Reads fine.",
                new JsonObject(), "high", 700, 120, "claude-haiku-5-5", 1, "none", new JsonObject().put("corroboration", "nothing found"))));

        for (String name : List.of("Zoë O'Brien", "José Ñuñez", "Anne-Marie Dubois")) {
            long id = insertPending(name);
            await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));
            assertNull(latestGate(id), name + " must not be gated");
            assertEquals("approve", latestVerdict(id), name);
        }
    }

    /*
      THE OTHER THREE VALUE GATES, ON THE LIVE SUBMISSION PATH.

      These four rules used to be four WHEN branches in firstGate's SQL and a second Java
      implementation in DiscoveryGate. They are now one implementation, HardGate, reached by both,
      and the refactor touched the path that decides whether a real submission is judged at all.

      Only name_contains_contact_details had a test here. So the other three are added, asserted
      through review() rather than against HardGate directly: a unit test on HardGate proves the
      rule, and only this proves that firstGate still applies it to a real row, still returns the
      same reason string, and still spends nothing when it refuses.
    */

    @Test
    void aBlankOrOverlongNameIsGatedOnTheSubmissionPath() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);

        long blank = insertPending("   ");
        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(blank));
        assertEquals("name_length", latestGate(blank), "a blank name is nothing to publish");

        long overlong = insertPending("Q".repeat(121));
        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(overlong));
        assertEquals("name_length", latestGate(overlong), "121 characters is not a name");

        verify(client, never()).reviewManager(any(), anyList());
    }

    @Test
    void aControlCharacterInTheNameIsGatedOnTheSubmissionPath() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        long id = insertPending("Dale\u0007Winterbourne");

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("control_characters", latestGate(id));
        verify(client, never()).reviewManager(any(), anyList());
    }

    @Test
    void aNameThatIsMostlyNotLettersIsGatedOnTheSubmissionPath() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        long id = insertPending("4412 ///// 8899");

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("name_mostly_not_letters", latestGate(id));
        verify(client, never()).reviewManager(any(), anyList());
    }

    /**
     * The order the gates report in, which is the part a refactor is most likely to break.
     *
     * <p>A banned submitter whose manager name also carries an email address trips two rules. The
     * database gates run first and always did, so it must still read {@code submitter_banned}: if
     * the value checks were applied before the query's CASE, the operator would start seeing a
     * different reason for the same submission and would have no way of knowing why.
     */
    @Test
    void aDatabaseGateStillOutranksAValueGate() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        long id = insertPending("dale@acme.com");
        await(pool.preparedQuery("INSERT INTO banned_users (user_id, reason, banned_by) VALUES ($1,'test','admin')")
            .execute(Tuple.of(submitter)));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("submitter_banned", latestGate(id),
            "the database gates come first, and that order is part of the contract");
        verify(client, never()).reviewManager(any(), anyList());
    }

    // ── the rule that keeps corrections away from publication ────────────────

    @Test
    void aCAPITALISATIONFixIsAppliedAndTheRowStillApproves() throws Exception {
        /*
          THE RULE THAT WAS WRONG, AND WHY.

          The first version held any row the model would change at all, on the reasoning that a
          correction is an uncertainty signal. True of substantive changes; false of "jon baker"
          to "Jon Baker", and holding those made MORE work for the one person this exists to
          help. Reported as exactly that.

          The distinction is not whether the model can be trusted, it is whether code can check
          the answer. Normalise both sides and compare: equal means the correction is a
          re-spelling of what somebody already typed, so there is no room in it for invented
          information. The model does this better than a casing rule would - McDonald, O'Brien,
          van der Berg - and the check means its being wrong cannot matter.
        */
        long id = insertPending("jon baker");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve",
                "Nothing found online. Ordinary name, real employer, plausible title.",
                new JsonObject().put("name", new JsonObject().put("from", "jon baker")
                                                             .put("to", "Jon Baker")),
                "medium", 700, 140, "claude-sonnet-5-5", 2, "none",
                new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.DUPLICATES).review(id));

        assertEquals("approve", latestVerdict(id), "a casing fix is not a reason to involve a human");
        assertEquals("Jon Baker", nameOf(id), "and it is applied");
    }

    @Test
    void aCosmeticFixIsNotAppliedInShadowMode() throws Exception {
        long id = insertPending("jon baker");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve", "Nothing found online. Ordinary.",
                new JsonObject().put("name", new JsonObject().put("from", "jon baker")
                                                             .put("to", "Jon Baker")),
                "medium", 700, 140, "claude-sonnet-5-5", 2, "none",
                new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        assertEquals("jon baker", nameOf(id), "shadow judges and touches nothing");
    }

    @Test
    void aSUBSTANTIVEChangeStillHoldsTheWholeRow() throws Exception {
        long id = insertPending("Jon Baker");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve", "Corroborated online: a John Baker.",
                new JsonObject().put("name", new JsonObject().put("from", "Jon Baker")
                                                             .put("to", "John Baker")),
                "medium", 700, 140, "claude-sonnet-5-5", 2, "none",
                new JsonObject().put("corroboration", "a John Baker at that employer"))));

        await(service(client, ManagerAutoReviewService.Mode.DUPLICATES).review(id));

        /*
          "Jon" to "John" ADDS a letter that was not in the submission, so it is information
          from outside and a person has to accept it, however plausible the page looked.
        */
        assertEquals("hold", latestVerdict(id));
        assertEquals("Jon Baker", nameOf(id), "nothing substantive is applied automatically");
    }

    @Test
    void theCosmeticCheckIsNotFooledByAnAddedWord() {
        assertTrue(ManagerAutoReviewService.isCosmetic("jon baker", "Jon Baker"));
        assertTrue(ManagerAutoReviewService.isCosmetic("Jon  Baker ", "Jon Baker"));
        assertFalse(ManagerAutoReviewService.isCosmetic("Jon Baker", "John Baker"));
        assertFalse(ManagerAutoReviewService.isCosmetic("Jon Baker", "Jon Baker Jr"));
        assertFalse(ManagerAutoReviewService.isCosmetic("Acme", "Acme Logistics"));
        assertFalse(ManagerAutoReviewService.isCosmetic("Jon Baker", ""));
        assertFalse(ManagerAutoReviewService.isCosmetic(null, "Jon Baker"));
    }

    @Test
    void aCleanApprovalRecordsTheModelAndThePromptThatProducedIt() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve", "Plausible throughout.",
                new JsonObject(), "high", 712, 96, "claude-haiku-5-5", 1, "none", new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        Row audit = latest(id);
        assertEquals("approve", audit.getString("verdict"));
        assertEquals("claude-haiku-5-5", audit.getString("model"));
        assertEquals(1, audit.getInteger("prompt_version"),
            "a prompt edit changes every decision after it and nothing else would record it");
        assertEquals(712, audit.getInteger("input_tokens"));
        assertEquals("pending_approval", statusOf(id),
            "SHADOW judges and does not act, which is how this ships");
        assertFalse(audit.getBoolean("acted"));
    }

    // ── duplicates ───────────────────────────────────────────────────────────

    @Test
    void aDuplicateRaisesOneSuggestionAndPublishesNothing() throws Exception {
        long live    = insertApproved("Dale Winterbourne", 6);
        long pending = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("duplicate", "Same person, same employer.",
                new JsonObject(), "high", 740, 110, "claude-haiku-5-5", 1, "none", new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.DUPLICATES).review(pending));

        assertEquals("duplicate", latestVerdict(pending));
        assertEquals(live, latest(pending).getLong("duplicate_of"),
            "the id comes from the candidate list, never parsed out of the model's prose");
        assertEquals("pending_approval", statusOf(pending), "a merge is a person's decision");
        assertEquals(1, countSuggestions(), "exactly one, and the pair is ordered a < b");
    }

    @Test
    void aDuplicateVerdictThatNamesNoOneIsAHold() throws Exception {
        insertApproved("Dale Winterbourne", 6);
        insertApproved("Dale Winterbourn", 3);
        long pending = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("duplicate", "One of these is the same person.",
                new JsonObject(), "low", 760, 120, "claude-haiku-5-5", 1, "none", new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.DUPLICATES).review(pending));

        /*
          "One of these three" is not a decision anybody can act on, and guessing which would
          point a merge at an id the model never chose.
        */
        assertEquals("hold", latestVerdict(pending));
        assertEquals(0, countSuggestions());
    }

    @Test
    void shadowModeRaisesNoSuggestionEither() throws Exception {
        insertApproved("Dale Winterbourne", 6);
        long pending = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("duplicate", "Same person.",
                new JsonObject(), "high", 700, 100, "claude-haiku-5-5", 1, "none", new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(pending));

        assertEquals("duplicate", latestVerdict(pending), "it still records what it thought");
        assertEquals(0, countSuggestions(), "and still does nothing at all");
        assertFalse(actedOn(pending));
    }

    // ── junk is marked, never rejected ───────────────────────────────────────

    @Test
    void junkIsMarkedAndNothingIsDoneAboutIt() throws Exception {
        long id = insertPending("asdkjh234234");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("junk", "Keyboard noise, not a name.",
                new JsonObject(), "high", 690, 80, "claude-sonnet-5-5", 1, "none", new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.FULL,
                      mock(org.werkpages.service.AdminService.class)).review(id));

        /*
          FULL MODE, AND IT STILL DOES NOTHING. Rejecting a manager as junk debits the
          submitter's confidence, and an account below the watch threshold has its NEXT
          submission held - so an automatic rejection penalises a real person on a model's
          say-so and the penalty compounds where nobody is looking. The machine marks; the
          human rejects.
        */
        assertEquals("junk", latestVerdict(id));
        assertEquals("junk", outcomeOf(id));
        assertEquals("pending_approval", statusOf(id), "nothing was rejected");
        assertFalse(actedOn(id), "and nothing claims to have acted");
    }

    @Test
    void aModelDeclineIsRecordedAsSuchRatherThanAsAParseFailure() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.failedFuture(
            new AnthropicClient.ModelDeclinedException(
                "The model declined to judge this submission (general_harms)")));

        await(service(client, ManagerAutoReviewService.Mode.SHADOW).review(id));

        /*
          This job's input contains abuse by definition, so a safety decline is an ordinary
          event. It arrives as HTTP 200 with stop_reason "refusal", not as an error, and
          "the model would not look at this" is a more useful line in the queue than a parse
          failure would be.
        */
        assertEquals("error", latestVerdict(id));
        assertTrue(latestReason(id).contains("declined"), latestReason(id));
        assertEquals("pending_approval", statusOf(id));
    }

    // ── publication ─────────────────────────────────────────────────────────

    @Test
    void aCORROBORATEDSubmissionPublishesWithoutAHuman() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        org.werkpages.service.AdminService admin = mock(org.werkpages.service.AdminService.class);
        when(admin.applyApproval(anyLong(), any(), any()))
            .thenReturn(Future.succeededFuture(new JsonObject()));
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve",
                "Corroborated online: the company site lists them as Depot Manager.",
                new JsonObject(), "high", 900, 160, "claude-sonnet-5-5", 3, "corroborated",
                new JsonObject().put("corroboration", "company site"))));

        await(service(client, ManagerAutoReviewService.Mode.FULL, admin).review(id));

        assertEquals("approve", latestVerdict(id));
        assertTrue(actedOn(id), "a page stood behind it, so it published");
        verify(admin).applyApproval(eq(id), any(), any());
    }

    /**
     * AN UNCORROBORATED SUBMISSION PUBLISHES, and this test asserted the opposite until
     * 2026-12-02.
     *
     * <p>It held every approval that could not be found on a public page, with the reasoning that
     * publishing a real person's name unseen needs either evidence or a human. The effect in
     * production was that it held nearly everything, because most managers are ordinary people who
     * appear nowhere online and the professional-network sites that would list them are blocked
     * from the search tool by their own terms. So the rule was not separating sound submissions
     * from doubtful ones, it was separating public figures from everybody else, and the queue
     * stayed exactly as full as before the feature existed.
     *
     * <p>Removed on the operator's explicit instruction. Note the prompt itself already says that
     * absence of evidence is never evidence a submission is false and that the verdict rests on
     * plausibility; this code then overrode that for every submission it could not look up, which
     * made the prompt's instruction dead text.
     *
     * <p>What still holds: {@link #corroborationWithLowConfidenceStillDoesNotPublish}. The model
     * saying it is unsure is a different thing from the internet being quiet about somebody.
     */
    @Test
    void anUncorroboratedButPlausibleSubmissionPublishes() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        org.werkpages.service.AdminService admin = mock(org.werkpages.service.AdminService.class);
        when(admin.applyApproval(anyLong(), any(), any()))
            .thenReturn(Future.succeededFuture(new JsonObject()));
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve",
                "Nothing found online. Ordinary name, real employer, plausible title.",
                new JsonObject(), "high", 820, 130, "claude-sonnet-5-5", 4, "none",
                new JsonObject().put("corroboration", "nothing found"))));

        await(service(client, ManagerAutoReviewService.Mode.FULL, admin).review(id));

        assertEquals("approve", latestVerdict(id));
        assertTrue(actedOn(id), "plausible and confident is enough; it publishes");
        verify(admin).applyApproval(eq(id), any(), any());
    }

    @Test
    void corroborationWithLowConfidenceStillDoesNotPublish() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        org.werkpages.service.AdminService admin = mock(org.werkpages.service.AdminService.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve",
                "Corroborated online: possibly the same person on a conference page.",
                new JsonObject(), "low", 880, 150, "claude-sonnet-5-5", 3, "corroborated",
                new JsonObject().put("corroboration", "a conference page, uncertain"))));

        await(service(client, ManagerAutoReviewService.Mode.FULL, admin).review(id));

        // The two have to agree. A page it is unsure about is a page it should not publish on.
        assertEquals("hold", latestVerdict(id));
        verify(admin, never()).applyApproval(anyLong(), any(), any());
    }

    /**
     * PARTIAL CORROBORATION PUBLISHES TOO, for the same reason as the test above.
     *
     * <p>"The employer is real, the person is not listed" is the single most common honest answer
     * this system can give about an ordinary manager, and holding on it held almost everything.
     * Asserted separately from the "none" case because the two came through different branches of
     * the removed condition, and a half-removal would leave this one still holding.
     */
    @Test
    void partiallyCorroboratedSubmissionsPublishToo() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        org.werkpages.service.AdminService admin = mock(org.werkpages.service.AdminService.class);
        when(admin.applyApproval(anyLong(), any(), any()))
            .thenReturn(Future.succeededFuture(new JsonObject()));
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve",
                "Partly corroborated: the employer is real, the person is not listed.",
                /*
                  HIGH, and it was medium when this test was written. Confidence is now the gate
                  (see the test below), so medium here would hold for that reason and prove
                  nothing about corroboration - which is the thing this test is about. The two
                  conditions have to be separated or each one hides the other.
                */
                new JsonObject(), "high", 860, 140, "claude-sonnet-5-5", 4, "partly",
                new JsonObject().put("corroboration", "employer only"))));

        await(service(client, ManagerAutoReviewService.Mode.FULL, admin).review(id));

        assertEquals("approve", latestVerdict(id));
        assertTrue(actedOn(id));
        verify(admin).applyApproval(eq(id), any(), any());
    }

    /**
     * MEDIUM CONFIDENCE HOLDS. Only high publishes.
     *
     * <p>Set on the operator's instruction after watching the first live pass: verdicts reading
     * "looks fine, medium confidence" were about to publish, and "no objection" is not the same
     * claim as "I am sure".
     *
     * <p>The prompt defines medium as "nothing found but entirely ordinary", which describes most
     * submissions this system will ever see, so this is the main line rather than an edge case.
     * It deliberately replaces the corroboration requirement that was removed earlier rather than
     * reinstating it: what decides is how certain the model says it is, not whether the person
     * happens to be findable online, because the sites that would list an ordinary manager are
     * blocked from the search tool by their own terms.
     */
    @Test
    void mediumConfidenceHoldsEvenWhenCorroborated() throws Exception {
        long id = insertPending("Dale Winterbourne");
        AnthropicClient client = mock(AnthropicClient.class);
        org.werkpages.service.AdminService admin = mock(org.werkpages.service.AdminService.class);
        when(client.reviewManager(any(), anyList())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict("approve",
                "Corroborated online: the company site lists them as Depot Manager.",
                new JsonObject(), "medium", 870, 150, "claude-sonnet-5-5", 4, "corroborated",
                new JsonObject().put("corroboration", "company site"))));

        await(service(client, ManagerAutoReviewService.Mode.FULL, admin).review(id));

        assertEquals("hold", latestVerdict(id));
        assertEquals("pending_approval", statusOf(id));
        assertTrue(latestReason(id).contains("confidence was medium"), latestReason(id));
        verify(admin, never()).applyApproval(anyLong(), any(), any());
    }

    // ── the mode that must not start ─────────────────────────────────────────

    @Test
    void fullModeWithoutTheRealApprovalPathRefusesToConstruct() {
        AnthropicClient client = mock(AnthropicClient.class);
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> service(client, ManagerAutoReviewService.Mode.FULL));
        /*
          Publishing has to go through the real approval path, which reslugs, recalculates,
          notifies, retires a seed and resolves a logo. A mode that silently did none of that
          would be the worst outcome: it looks on and publishes nothing.
        */
        assertTrue(e.getMessage().contains("needs the real approval path"), e.getMessage());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private ManagerAutoReviewService service(AnthropicClient client,
                                             ManagerAutoReviewService.Mode mode) {
        return new ManagerAutoReviewService(pool, managers, suggestions, client, mode);
    }

    private ManagerAutoReviewService service(AnthropicClient client,
                                             ManagerAutoReviewService.Mode mode,
                                             org.werkpages.service.AdminService admin) {
        return new ManagerAutoReviewService(pool, managers, suggestions, client, mode, admin);
    }

    /**
     * THE SWEEP JUDGES THE ADMIN QUEUE AND NOTHING ELSE. This is the $30 test.
     *
     * <h2>What happened in production on 2026-12-02</h2>
     *
     * <p>{@code findAwaitingAutoReview} selected {@code pending_approval}, {@code approved} AND
     * {@code ghost}. This site holds roughly four thousand approved and ghost managers from a
     * one-off government-records import, none of them judged. The pending queue was 132 rows, so
     * the sweep cleared it in about twenty minutes and then spent the next four hours judging
     * profiles that were ALREADY PUBLISHED, where an {@code approve} verdict does nothing at all.
     *
     * <p>Measured: 1,098 verdicts, about $30, of which roughly 950 were {@code approve} on a row
     * that was already public, and about three thousand rows of the same kind still waiting. The
     * operator's report was "this is eating up my claude credits" with a queue that had barely
     * moved.
     *
     * <p><b>Sorting pending first was the previous attempt and it was not enough.</b> An earlier
     * version of this test asserted the ORDER, and passed: pending really did come first. It
     * fixed which row the sweep starts on and left which rows it is allowed to touch, so the job
     * still walked straight into the published backlog the moment the queue emptied - which, on a
     * queue of 132 with a batch of 50 running every five minutes, is within the hour. Asserting
     * an order where the defect is a scope is how this cost real money twice.
     *
     * <p>Reviewing published profiles is still worth doing and is NOT deleted: it moved to
     * {@code findPublishedAwaitingQualityReview}, which nothing calls yet, so that it gets its own
     * budget and its own decided set of permitted actions. One job with one budget over both
     * populations is what made the expensive half invisible.
     */
    @Test
    void theSweepNeverJudgesAnAlreadyPublishedProfile() throws Exception {
        /*
          The production shape: published rows OLDER than the pending one, which is what made the
          old ORDER BY created_at starve the queue, and set explicitly rather than by insert order
          because both the old bug and this one turn on created_at.
        */
        long oldGhost    = insertManager("Ancient Ghost",     "ghost", 0);
        long oldApproved = insertApproved("Ancient Approved", 3);
        long newPending  = insertPending("Fresh Submission");

        await(pool.preparedQuery(
                "UPDATE managers SET created_at = now() - interval '3 years' WHERE id = ANY($1)")
            .execute(Tuple.of(new Long[]{ oldGhost, oldApproved })));
        await(pool.preparedQuery(
                "UPDATE managers SET created_at = now() WHERE id = $1")
            .execute(Tuple.of(newPending)));

        /*
          A LIMIT LARGER THAN THE DATA. The order test used a limit of one, which is precisely why
          it could pass while the defect was live: one row is always the pending one once pending
          sorts first. Asking for more rows than exist is the only way to see what the predicate
          actually admits.
        */
        java.util.List<Long> queue = await(managers.findAwaitingAutoReview(50));

        assertEquals(java.util.List.of(newPending), queue,
            "the sweep may only reach the admin queue: a verdict on a published row buys nothing "
          + "and roughly 950 of the first 1,098 purchased verdicts were exactly that");

        /*
          And the capability is still there, deliberately on its own query, so that "we stopped
          paying for this" does not quietly become "we lost the ability to do it".
        */
        java.util.List<Long> published = await(managers.findPublishedAwaitingQualityReview(50));
        assertTrue(published.contains(oldGhost) && published.contains(oldApproved),
            "published rows move to their own workstream rather than being dropped");
        assertTrue(!published.contains(newPending),
            "and that workstream must not re-read the admin queue: it would double the spend");
    }

    private Row latest(long managerId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT * FROM manager_auto_reviews WHERE manager_id = $1 "
              + "ORDER BY created_at DESC, id DESC LIMIT 1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null));
    }

    private String latestVerdict(long id) throws Exception { return latest(id).getString("verdict"); }
    private String latestGate(long id)    throws Exception { return latest(id).getString("gate_reason"); }
    private String latestReason(long id)  throws Exception { return latest(id).getString("reason"); }
    private boolean actedOn(long id)      throws Exception { return latest(id).getBoolean("acted"); }

    private JsonObject latestCorrections(long id) throws Exception {
        Object raw = latest(id).getValue("corrections");
        return raw == null ? new JsonObject() : new JsonObject(raw.toString());
    }

    private String nameOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT name FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("name")));
    }

    private String statusOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT approval_status FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("approval_status")));
    }

    private String outcomeOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT auto_review_outcome FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("auto_review_outcome")));
    }

    private long verdictCount(long id) throws Exception {
        return await(pool.preparedQuery("SELECT count(*) AS n FROM manager_auto_reviews WHERE manager_id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getLong("n")));
    }

    private Object stampOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT auto_reviewed_at FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getValue("auto_reviewed_at")));
    }

    private int countSuggestions() throws Exception {
        return await(pool.query("SELECT COUNT(*)::int AS c FROM merge_suggestions").execute()
            .map(rs -> rs.iterator().next().getInteger("c")));
    }

    private long insertCompany(String name) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO companies (name, slug, status) VALUES ($1,$2,'ghost') RETURNING id")
            .execute(Tuple.of(name, name.toLowerCase().replace(' ', '-')))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private UUID insertUser(String auth0Id, String username) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO users (auth0_id, email, username) VALUES ($1,$2,$3) RETURNING id")
            .execute(Tuple.of(auth0Id, username + "@test.com", username))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private long insertPending(String name) throws Exception {
        return insertManager(name, "pending_approval", 0);
    }

    private long insertApproved(String name, int reviews) throws Exception {
        return insertManager(name, "approved", reviews);
    }

    private long insertManager(String name, String status, int reviews) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country, submitted_by) "
              + "VALUES ($1,'Acme Logistics',$2,'Manager','active',$3,0,$4,'{}'::jsonb,$5,'CA',$6) "
              + "RETURNING id")
            .execute(Tuple.of(name, companyId, status, reviews,
                              "m-" + UUID.randomUUID().toString().substring(0, 12), submitter))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
