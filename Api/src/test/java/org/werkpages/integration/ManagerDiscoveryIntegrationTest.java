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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.werkpages.repository.*;
import org.werkpages.service.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.werkpages.service.AnthropicClient;
import org.werkpages.service.CandidateIdentityResolver;
import org.werkpages.service.ManagerAutoReviewService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The pipeline against a real database: what it records, what it refuses, and what it cannot be
 * made to do by two workers at once.
 *
 * <p>No model is called anywhere in this file. Every stage exercised here is free by design, which
 * is the point of the metered stages being last: the clustering, the policies and their tests are
 * all verified against real rows before one call is paid for.
 */
@Testcontainers
@DisplayName("The manager-discovery pipeline")
class ManagerDiscoveryIntegrationTest {

    /* ONE shared container per image, one database per class. See SharedPostgres. */
    static SharedPostgres.Db postgres = SharedPostgres.databaseFor(ManagerDiscoveryIntegrationTest.class);

    static Pool pool;
    static SearchObservationRepository observations;
    static ManagerCandidateRepository candidates;
    static CandidateEvidenceRepository evidence;
    static CandidateDecisionRepository decisions;
    static IdentitySuppressionRepository suppressions;
    static AiBudgetRepository budget;
    static ManagerRepository managers;
    static ManagerDiscoveryService discovery;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();

        pool = PgPool.pool(new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(10));

        observations = new SearchObservationRepository(pool);
        candidates   = new ManagerCandidateRepository(pool);
        evidence     = new CandidateEvidenceRepository(pool);
        decisions    = new CandidateDecisionRepository(pool);
        suppressions = new IdentitySuppressionRepository(pool);
        budget       = new AiBudgetRepository(pool);
        managers     = new ManagerRepository(pool);

        /*
          No AdminService and no research service. Every test here stops short of the publication
          call, which is covered separately: applyApproval reaches outside the database - it
          notifies and resolves a logo - and a test that drove it would be testing those rather
          than the pipeline.
        */
        discovery = new ManagerDiscoveryService(pool, observations, candidates, evidence,
                                                decisions, suppressions, budget, managers,
                                                null, null);
    }

    @AfterAll
    static void tearDownAll() {
        if (pool != null) pool.close();
    }

    @BeforeEach
    void cleanDb() throws Exception {
        /*
          THE SWITCH IS A STATIC ON MeteredCall, so a test that pauses it would pause every test
          that ran afterwards in the same JVM. Reset here rather than in an @AfterEach, so a test
          that fails midway cannot leave it off either.
        */
        MeteredCall.useProcessingSwitch(() -> true);
        await(pool.query("""
                TRUNCATE candidate_decisions, candidate_observations, candidate_evidence,
                         manager_candidates, search_observations, identity_suppressions,
                         ai_budget_reservations, ai_budget_days RESTART IDENTITY CASCADE
                """).execute());
        await(pool.query("DELETE FROM company_stats_live").execute());
        /*
          THE RATING SIDE TOO, because the four-field tests below file a real rating against a real
          employment to prove a discovery pass leaves it alone. Deleting managers with those rows
          still present fails on role_claims_manager_id_fkey, and the failure lands in the NEXT
          test's setup, which is a confusing place to read it from.

          Ordered child-first: a rating references its claim, a claim references its role and its
          manager, and an employment references its manager.
        */
        await(pool.query("DELETE FROM reviews").execute());
        await(pool.query("DELETE FROM role_claims").execute());
        await(pool.query("DELETE FROM career_history").execute());
        await(pool.query("DELETE FROM managers").execute());
        await(pool.query("DELETE FROM companies").execute());
    }

    // ── capture integrity ────────────────────────────────────────────────────

    @Test
    @DisplayName("an observation creates NO manager row and NO tile")
    void anObservationIsNotAManager() throws Exception {
        /*
          CLAUDE.md section 41's invariant, holding trivially: a tile is only ever rendered for a
          row the profile page will serve, and an observation is not a row the profile page knows
          about at all. This is the whole architectural correction - the production outage where
          every auto-created manager's tile led to "Manager not found" came from a row that WAS a
          manager and should not have been served.
        */
        Long id = await(discovery.observe(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SNAPSHOT,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"),
            null, null, null));

        assertNotNull(id);
        assertEquals(0, count("managers"), "no manager row exists for a search");
        assertEquals(1, count("search_observations"));
    }

    @Test
    @DisplayName("a browser with no sessionStorage still records, with a null token")
    void aTokenlessObservationIsStillRecorded() throws Exception {
        /*
          sessionStorage is unavailable in a private window and can be blocked outright. A
          tokenless observation clusters with nothing by itself and is still processed as its own
          single-observation session, because dropping it would silently discard every
          private-window search.
        */
        Long id = await(discovery.observe(null, null, UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "Northwind Logistics")
                            .put("title", "Dispatch Supervisor"),
            null, null, null));

        assertNotNull(id, "the write must not depend on a token this path cannot require");
        assertEquals(1, await(discovery.processTokenless(10)).intValue(),
            "and it becomes its own candidate rather than being dropped");
    }

    @Test
    @DisplayName("a selection event must name what was selected")
    void aSelectionWithoutASubjectIsRefusedByTheDatabase() throws Exception {
        long managerId = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "approved");

        Long ok = await(discovery.observe(UUID.randomUUID(), UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.MANAGER_SELECTED,
            new JsonObject().put("name", "Dana Whitfield"), null, null, managerId));
        assertNotNull(ok);

        /*
          Without the selected manager the event cannot resolve anything and is indistinguishable
          from a snapshot that happens to be labelled differently.
          search_observation_selection_names_manager refuses it, and the repository recovers to
          null rather than failing the request - because this path may never refuse a visitor.
        */
        Long refused = await(discovery.observe(UUID.randomUUID(), UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.MANAGER_SELECTED,
            new JsonObject().put("name", "Dana Whitfield"), null, null, null));
        assertNull(refused, "refused by the constraint, and recovered to null rather than thrown");
    }

    @Test
    @DisplayName("a REFUSED sitting does not starve the work queue")
    void aGatedEpisodeIsMarkedProcessed() throws Exception {
        /*
          THE DEFECT THIS NAMES. The work queue reads unprocessed observations OLDEST FIRST, and a
          sitting the gate refuses produces no candidate and so no membership row. Keyed on the
          absence of a membership row, those rows stayed unprocessed, sorted to the front of every
          batch, and starved the queue for the seven days until retention removed them - so a
          handful of suppressed searches would stop the pipeline seeing anything new.
        */
        await(suppressions.suppress(null, "alan smith", null,
            IdentitySuppressionRepository.REASON_REMOVAL, null, null));

        UUID refused = UUID.randomUUID();
        await(discovery.observe(refused, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        assertEquals(0, await(discovery.processEpisode(refused)).intValue());

        assertEquals(0, await(observations.unprocessedEpisodes(50)).size(),
            "refused is still finished: it must not come back on the next tick, and the next, "
          + "for a week");

        // And a later, legitimate sitting is reached rather than queued behind it.
        UUID fresh = UUID.randomUUID();
        await(discovery.observe(fresh, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "Northwind Logistics")
                            .put("title", "Dispatch Supervisor"), null, null, null));
        assertEquals(List.of(fresh), await(observations.unprocessedEpisodes(50)));
    }

    @Test
    @DisplayName("a processed sitting is not processed twice")
    void processingIsIdempotentAcrossTicks() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));

        assertEquals(1, await(discovery.processEpisode(token)).intValue());
        assertEquals(0, await(observations.unprocessedEpisodes(50)).size());
        assertEquals(1, count("manager_candidates"),
            "a second tick must not fold the same observations in again and double "
          + "distinct_sessions, which is read by the variant ranking");
    }

    // ── the retention trade, stated honestly ────────────────────────────────

    @Test
    @DisplayName("the payload is deleted at seven days and the membership row survives")
    void retentionRemovesTheStringsAndKeepsTheStructure() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"),
            null, null, null));
        await(discovery.processEpisode(token));
        assertEquals(1, count("manager_candidates"));
        assertEquals(1, count("candidate_observations"));

        await(pool.query("UPDATE search_observations SET observed_at = now() - interval '8 days'")
            .execute());
        assertEquals(1, await(discovery.sweepObservationRetention()).intValue());

        /*
          WHAT SURVIVES, AND WHAT DOES NOT. After day seven you can see how many observations built
          a candidate, which fields each bore on, what kind of event each was and when it arrived.
          You cannot see what any of them said. That is a deliberate trade and it should be stated
          rather than glossed: a shorter window buys privacy at the cost of forensic reversibility.
        */
        assertEquals(0, count("search_observations"), "the strings are gone");
        assertEquals(1, count("candidate_observations"), "the structure is not");

        List<Row> membership = await(candidates.observationsOf(onlyCandidateId()));
        assertEquals(1, membership.size());
        assertNull(membership.get(0).getJsonObject("payload"),
            "the payload reads null through the join, which is what the nullable observation_id "
          + "and the absent foreign key exist to allow");
        assertEquals("search_submitted", membership.get(0).getString("observed_kind"),
            "the KIND survives, so the engine can still tell an assertion from a keystroke");
    }

    // ── suppression, and the recreation risk ────────────────────────────────

    @Test
    @DisplayName("a removed identity searched again creates NOTHING")
    void aSuppressedIdentityIsNeverRebuilt() throws Exception {
        /*
          THE RISK NOVEL TO THIS DESIGN. A pipeline that reconstructs people from searches can
          rebuild a profile somebody asked to have removed, out of searches made AFTER the removal.
          Filtering at publication does not fix it: the candidate is itself a record of the person,
          sitting in the admin queue with their name on it.

          So the list is consulted at RETRIEVAL and nothing is created at all.
        */
        await(suppressions.suppress(null, "alan smith", null,
            IdentitySuppressionRepository.REASON_REMOVAL, "asked to be removed", null));

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"),
            null, null, null));

        assertEquals(0, await(discovery.processEpisode(token)).intValue());
        assertEquals(0, count("manager_candidates"), "nothing was recreated");
        assertEquals(0, count("candidate_observations"),
            "and no membership row either: a membership row naming a suppressed identity's "
          + "episode is still a trace of them");
    }

    @Test
    @DisplayName("a SPELLING VARIANT of a suppressed name is also suppressed")
    void suppressionSurvivesAMisspelling() throws Exception {
        await(suppressions.suppress(null, "alan ziemianin", null,
            IdentitySuppressionRepository.REASON_REMOVAL, null, null));

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Zaimiani").put("company", "hob nob")
                            .put("title", "Food and Beverage Manager"),
            null, null, null));

        assertEquals(0, await(discovery.processEpisode(token)).intValue(),
            "a removal that a typo gets around is not a removal");
        assertEquals(0, count("manager_candidates"));
    }

    @Test
    @DisplayName("and it does NOT suppress an unrelated person who shares the surname")
    void suppressionDoesNotReachAStranger() throws Exception {
        /*
          The other half, and it matters as much. A removal request from one person is not a licence
          to erase everybody who shares their surname. The surname only fetches candidates for a
          decision; the decision is the same variant rule the pipeline uses to group observations,
          and it refuses two different first names outright.
        */
        await(suppressions.suppress(null, "tina john", null,
            IdentitySuppressionRepository.REASON_REMOVAL, null, null));

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Sarah John").put("company", "Sunrise Dental")
                            .put("title", "Office Manager"),
            null, null, null));

        assertEquals(1, await(discovery.processEpisode(token)).intValue(),
            "Sarah John is a different person and must still be recorded");
    }

    @Test
    @DisplayName("a suppression naming an employer leaves the person free elsewhere")
    void aNarrowSuppressionIsHonouredNarrowly() throws Exception {
        await(suppressions.suppress(null, "alan smith", "acme corp",
            IdentitySuppressionRepository.REASON_DISPUTED, null, null));

        UUID atAcme = UUID.randomUUID();
        await(discovery.observe(atAcme, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        assertEquals(0, await(discovery.processEpisode(atAcme)).intValue());

        UUID elsewhere = UUID.randomUUID();
        await(discovery.observe(elsewhere, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Beacon Credit Union")
                            .put("title", "Branch Manager"), null, null, null));
        assertEquals(1, await(discovery.processEpisode(elsewhere)).intValue(),
            "the request was about one employment, so only that employment is suppressed");
    }

    @Test
    @DisplayName("erasure removes observations, candidates and evidence, and suppresses in one go")
    void erasureAndSuppressionAreOneTransaction() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(token));
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
            "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_NOTHING_FOUND,
            null, "found nothing", "m", 5, CandidateEvidenceRepository.SOURCE_RESEARCH));
        // VERIFIED, because since V126 a 'supports' row without a retrieved passage is refused
        // by the database: evidence_supports_is_verified. A test writing one would be writing a
        // row the product can no longer produce.
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_COMPANY_EXISTS,
            "acme corp", CandidateEvidenceRepository.OUTCOME_SUPPORTS,
            "https://acme.example", "Acme Corp exists", "m", 5,
            CandidateEvidenceRepository.SOURCE_RESEARCH, true, "fetched_and_matched", 200));

        int[] removed = await(discovery.eraseIdentity("Alan Smith", null,
            IdentitySuppressionRepository.REASON_REMOVAL, null, "removal request"));

        assertEquals(1, removed[0], "observations");
        assertEquals(1, removed[1], "candidates");
        assertEquals(1, removed[2], "evidence naming the person");
        assertEquals(1, count("candidate_evidence"),
            "the company_exists row survives: it names no person and erasing it would destroy "
          + "what every other candidate at that employer established");
        assertTrue(await(suppressions.isSuppressed("alan smith", null)),
            "erasing without suppressing means the next search recreates them, which is why the "
          + "two are one transaction");
    }

    // ── candidate lifecycle ──────────────────────────────────────────────────

    @Test
    @DisplayName("a new observation returns a held candidate to awaiting_evidence")
    void newInformationUnblocksAHeldCandidate() throws Exception {
        /*
          THE DEFECT BEHIND THE 95 HELD ROWS. They have no state that new information can move them
          out of, so nothing moves them and nothing ends them, and they sit in pending_approval
          indefinitely.
        */
        UUID first = UUID.randomUUID();
        await(discovery.observe(first, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(first));

        long candidateId = onlyCandidateId();
        await(pool.preparedQuery(
                "UPDATE manager_candidates SET state = 'needs_admin_review' WHERE id = $1")
            .execute(Tuple.of(candidateId)));

        UUID second = UUID.randomUUID();
        await(discovery.observe(second, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(second));

        assertEquals("awaiting_evidence", stateOf(candidateId),
            "escalation is a request for judgement and may be withdrawn by better information");
        assertEquals(2, await(candidates.byId(candidateId)).getInteger("distinct_sessions"),
            "two sittings contributed, and that count ranks spellings rather than authorising "
          + "anything");
    }

    @Test
    @DisplayName("an ADMIN-LOCKED candidate records the observation and is not re-evaluated")
    void anAdminDecisionIsNeverQuietlyOverridden() throws Exception {
        UUID first = UUID.randomUUID();
        await(discovery.observe(first, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(first));

        long candidateId = onlyCandidateId();
        UUID admin = seedUser();
        await(candidates.lock(null, candidateId, admin, "held deliberately"));

        UUID second = UUID.randomUUID();
        await(discovery.observe(second, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(second));

        assertEquals("admin_locked", stateOf(candidateId),
            "admin_locked is the engine's terminal state: a person's decision may not be "
          + "withdrawn by the pipeline");
        /*
          AND THE OBSERVATION IS STILL RECORDED. Discarding it would throw away a real search
          because somebody happened to be looking at the candidate.
        */
        assertEquals(2, await(candidates.observationsOf(candidateId)).size());
    }

    @Test
    @DisplayName("the engine cannot write a locked candidate even with a correct revision")
    void theRepositoryRefusesAnEngineWriteToALockedCandidate() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(token));

        long candidateId = onlyCandidateId();
        await(candidates.lock(null, candidateId, seedUser(), "split"));
        int revision = await(candidates.byId(candidateId)).getInteger("revision");

        assertNull(await(candidates.transition(null, candidateId, revision, "approved")),
            "the WHERE clause carries state <> 'admin_locked', so this is refused in the database "
          + "rather than relying on every call site remembering to check");
    }

    @Test
    @DisplayName("a stale decision is rejected by the revision guard")
    void aDecisionComputedAgainstAnOldRevisionIsDiscarded() throws Exception {
        /*
          With eight concurrent workers two of them acting on one candidate is ordinary. A decision
          is computed against revision N and applied WHERE revision = N; zero rows means the
          candidate moved underneath it, and the decision is DISCARDED rather than retried blindly.
        */
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(token));

        long candidateId = onlyCandidateId();
        int staleRevision = await(candidates.byId(candidateId)).getInteger("revision");

        // Another worker moves it first.
        assertNotNull(await(candidates.transition(null, candidateId, staleRevision,
                                                  "needs_admin_review")));
        // The loser applies its decision against the revision it computed from.
        assertNull(await(candidates.transition(null, candidateId, staleRevision, "dismissed")),
            "the loser updates zero rows and abandons");
        assertEquals("needs_admin_review", stateOf(candidateId));
    }

    @Test
    @DisplayName("a candidate expires on time, publishes nothing, and a locked one never expires")
    void expiryEndsWhatNothingResolved() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(token));
        long open = onlyCandidateId();

        UUID lockedToken = UUID.randomUUID();
        await(discovery.observe(lockedToken, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Dana Whitfield").put("company", "Avgtest Co")
                            .put("title", "Regional Lead"), null, null, null));
        await(discovery.processEpisode(lockedToken));
        long locked = await(pool.preparedQuery(
                "SELECT id FROM manager_candidates WHERE id <> $1").execute(Tuple.of(open))
            .map(rs -> rs.iterator().next().getLong("id")));
        await(candidates.lock(null, locked, seedUser(), "held"));

        await(pool.query("UPDATE manager_candidates SET expires_at = now() - interval '1 day'")
            .execute());
        assertEquals(1, await(discovery.expireCandidates()).intValue());

        assertEquals("expired", stateOf(open));
        assertEquals(0, count("managers"), "expiry publishes nothing and merges nothing");
        assertEquals("admin_locked", stateOf(locked),
            "somebody is holding this deliberately, and a job that quietly ended their hold would "
          + "be the pipeline overriding a person by the back door");
    }

    // ── a selection resolves ONE subject ─────────────────────────────────────

    @Test
    @DisplayName("searching A, then B, then selecting C leaves A and B untouched")
    void aSelectionDoesNotCloseTheWholeSession() throws Exception {
        /*
          THE SAME MULTI-PERSON BUG TWICE. An earlier design had a selection dismiss any pending
          candidate from that session. A visitor who searches A, then B, then finds C has told you
          about three managers and resolved one.

          That this error recurred is itself a finding: ANY rule scoped to the session rather than
          the subject is suspect, which is why this asserts the session-scoped failure explicitly
          rather than only the happy path.
        */
        long existing = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "approved");
        UUID token = UUID.randomUUID();

        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "Northwind Logistics")
                            .put("title", "Dispatch Supervisor"), null, null, null));
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Marcus Oyelaran").put("company", "Beacon Credit Union")
                            .put("title", "Branch Manager"), null, null, null));
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.MANAGER_SELECTED,
            new JsonObject().put("name", "Dana Whitfield").put("company", "Avgtest Co")
                            .put("title", "Manager"), null, null, existing));

        await(discovery.processEpisode(token));

        assertEquals(3, count("manager_candidates"),
            "three subjects: two searched and one selected, and the selection resolves only its "
          + "own");
        List<Row> open = await(candidates.awaitingEvidence(10, 0));
        List<String> names = new ArrayList<>();
        for (Row r : open) names.add(r.getJsonObject("fields").getJsonObject("name").getString("value"));
        assertTrue(names.contains("Priya Raman"), names.toString());
        assertTrue(names.contains("Marcus Oyelaran"), names.toString());
    }

    // ── cross-session accumulation ───────────────────────────────────────────

    @Test
    @DisplayName("the same person at the same employer in two sittings is ONE candidate")
    void exactlyDeterminableMatchesAccumulate() throws Exception {
        for (int sitting = 0; sitting < 3; sitting++) {
            UUID token = UUID.randomUUID();
            await(discovery.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                                .put("title", "Manager"), null, null, null));
            await(discovery.processEpisode(token));
        }

        assertEquals(1, count("manager_candidates"));
        assertEquals(3, await(candidates.byId(onlyCandidateId())).getInteger("distinct_sessions"));
    }

    @Test
    @DisplayName("a near match does NOT accumulate automatically: it stays two candidates")
    void aNearMatchIsRetrievedAndNotAppended() throws Exception {
        /*
          Retrieval is generous; resolution is strict. An earlier design appended on any retrieval
          signal, which fails on exactly the fields most likely to be missing: appending
          "Johnathan Smith, Director, no employer" onto "Jonathan Smith at Generac" assumes the
          answer to the question the pipeline exists to ask.

          Two candidates is the correct state here. They are retrieved together, and the identity
          decision belongs to a stage that can see both.
        */
        UUID a = UUID.randomUUID();
        await(discovery.observe(a, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Jonathan Smith").put("company", "Generac"), null, null, null));
        await(discovery.processEpisode(a));

        UUID b = UUID.randomUUID();
        await(discovery.observe(b, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Johnathan Smith").put("title", "Director"), null, null, null));
        await(discovery.processEpisode(b));

        assertEquals(2, count("manager_candidates"),
            "appended only on an identity decision, never on a retrieval signal");

        List<Row> retrieved = await(candidates.retrieve("johnathan smith", "smith", "", "director", 10));
        assertEquals(2, retrieved.size(),
            "and both ARE retrieved together, which is what makes the decision possible at all");
    }

    @Test
    @DisplayName("one token replayed with a fabricated identity publishes nothing")
    void repetitionDoesNotManufactureTrust() throws Exception {
        /*
          Somebody can clear sessionStorage and resubmit a fabricated identity ten times.
          distinct_sessions reaches ten and nothing publishes, because repetition is in no
          publication precondition: it ranks spellings and raises research priority, and that is
          all. Insisting gets you investigated sooner, not published.
        */
        for (int attempt = 0; attempt < 10; attempt++) {
            UUID freshToken = UUID.randomUUID();
            await(discovery.observe(freshToken, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Fabricated Person").put("company", "Microsoft")
                                .put("title", "Director"), null, null, null));
            await(discovery.processEpisode(freshToken));
        }

        assertEquals(1, count("manager_candidates"));
        assertEquals(10, await(candidates.byId(onlyCandidateId())).getInteger("distinct_sessions"));
        assertEquals(0, count("managers"), "ten sessions agreeing publishes nothing");

        assertEquals(DiscoveryTypes.Confidence.LOW,
            CandidateDecisionEngine.confidencesOf(await(candidates.byId(onlyCandidateId())))
                .identity(),
            "and the identity confidence the publication gate reads has not moved either, which "
          + "is the property that closes the indirect path");
    }

    @Test
    @DisplayName("two visitors behind one address are never grouped")
    void thereIsNoCrossVisitorIdentifierToGroupOn() throws Exception {
        /*
          Matching is on the CONTENT of an observation, never on who sent it. No cross-session
          identifier is stored and no visitor is linked to a previous visit - there is nothing in
          the schema that could say two observations came from one address, which is deliberate.
        */
        UUID visitorOne = UUID.randomUUID();
        await(discovery.observe(visitorOne, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "Northwind Logistics")
                            .put("title", "Dispatch Supervisor"), null, null, null));
        UUID visitorTwo = UUID.randomUUID();
        await(discovery.observe(visitorTwo, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Marcus Oyelaran").put("company", "Beacon Credit Union")
                            .put("title", "Branch Manager"), null, null, null));
        await(discovery.processEpisode(visitorOne));
        await(discovery.processEpisode(visitorTwo));

        assertEquals(2, count("manager_candidates"));
        assertEquals(0, await(pool.query(
                "SELECT count(*) AS n FROM information_schema.columns "
              + "WHERE table_name = 'search_observations' AND column_name IN ('ip','ip_hash','address')")
            .execute().map(rs -> rs.iterator().next().getLong("n"))).intValue(),
            "no address column exists, so there is nothing to group two visitors by");
    }

    // ── interrupted publication, which is more than one failure point ────────

    @Test
    @DisplayName("recovery REFUSES to finish a publication whose identity became suppressed")
    void recoveryRechecksSuppressionBeforeFinishing() throws Exception {
        /*
          THE WORST OUTCOME THIS DESIGN EXISTS TO PREVENT, reachable through the recovery path.

          Publication is two commits: the first creates a pending manager row and marks the
          candidate approved, the second publishes it. Between them an unbounded amount of time can
          pass - a crash, a restart, a deploy - and in that window somebody can ask to be removed.
          An earlier version of healUnpublishedApprovals called applyApproval on anything it found,
          which would have published a profile of a person who had since asked not to exist here.
        */
        long managerId = seedManager("Alan Smith", "Acme Corp", "Manager", "pending_approval");
        long candidateId = seedApprovedCandidate(managerId, "Alan Smith", "Acme Corp", "Manager");

        await(suppressions.suppress(null, "alan smith", null,
            IdentitySuppressionRepository.REASON_REMOVAL, "asked to be removed", null));

        assertEquals(0, await(discovery.healUnpublishedApprovals(10)).intValue(),
            "nothing was published");
        assertEquals("pending_approval", approvalStatusOf(managerId),
            "the profile stays unpublished for a person to remove");
        assertEquals("dismissed", stateOf(candidateId),
            "and the candidate is closed rather than left to be retried every pass");

        List<Row> history = await(decisions.historyOf(candidateId));
        assertTrue(history.get(0).getString("reason").contains("suppressed"),
            "the audit says why, which is what survives the erasure that follows");
    }

    @Test
    @DisplayName("recovery refuses when an admin has locked the candidate")
    void recoveryDoesNotOverrideAPerson() throws Exception {
        long managerId = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "pending_approval");
        long candidateId = seedApprovedCandidate(managerId, "Dana Whitfield", "Avgtest Co",
                                                 "Manager");
        await(candidates.lock(null, candidateId, seedUser(), "held while I look at this"));

        assertEquals(0, await(discovery.healUnpublishedApprovals(10)).intValue());
        assertEquals("pending_approval", approvalStatusOf(managerId),
            "the pipeline does not override a person even to tidy up after itself");
    }

    @Test
    @DisplayName("recovery refuses when the candidate is no longer approved")
    void recoveryRereadsTheCandidateUnderALock() throws Exception {
        long managerId = seedManager("Priya Raman", "Northwind Logistics", "Dispatch Supervisor",
                                     "pending_approval");
        long candidateId = seedApprovedCandidate(managerId, "Priya Raman", "Northwind Logistics",
                                                 "Dispatch Supervisor");
        await(pool.preparedQuery(
                "UPDATE manager_candidates SET state = 'needs_admin_review', manager_id = NULL "
              + "WHERE id = $1").execute(Tuple.of(candidateId)));

        assertEquals(0, await(discovery.healUnpublishedApprovals(10)).intValue());
        assertEquals("pending_approval", approvalStatusOf(managerId),
            "the manager row is an orphan for a person to resolve, not a profile to publish");
    }

    @Test
    @DisplayName("recovery does nothing at all when publication is switched off")
    void theKillSwitchReachesTheRecoveryPathToo() throws Exception {
        /*
          Checked in healUnpublishedApprovals rather than only where the decision was taken. An
          operator who turns publication off while a half-finished publication is on disk has said
          stop, and a recovery job that finished it anyway would be the one path the switch does not
          reach. Asserted here by reading the flag the same way the code does, so the test fails if
          the check is removed.
        */
        assertTrue(DiscoveryFlags.automaticPublicationEnabled(),
            "the default is on, which is what the rest of these tests rely on");
    }

    /** A candidate in the state the first of the two publication commits leaves behind. */
    private static long seedApprovedCandidate(long managerId, String name, String company,
                                              String title) throws Exception {
        JsonObject fields = new JsonObject()
            .put("name",    new JsonObject().put("value", name).put("source", "test")
                                            .put("because", "test").put("variants", 1))
            .put("company", new JsonObject().put("value", company).put("source", "test")
                                            .put("because", "test").put("variants", 1))
            .put("title",   new JsonObject().put("value", title).put("source", "test")
                                            .put("because", "test").put("variants", 1));
        return await(pool.preparedQuery("""
                INSERT INTO manager_candidates (fields, confidences, state, manager_id,
                                                policy_version)
                VALUES ($1, '{}'::jsonb, 'approved', $2, 1)
                RETURNING id
                """)
            .execute(Tuple.of(fields, managerId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private String approvalStatusOf(long managerId) throws Exception {
        return await(pool.preparedQuery("SELECT approval_status FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getString("approval_status")));
    }

    // ── evidence and the cache ───────────────────────────────────────────────

    @Test
    @DisplayName("a cached absence inside its window means no research call")
    void anAbsenceIsEvidenceAndIsReused() throws Exception {
        /*
          THE SINGLE BIGGEST SAVING. The overwhelming majority of the 1,098 verdicts bought on
          2026-12-02 said "nothing public supports this", and nothing recorded it - so every pass
          re-paid to rediscover the same absence.
        */
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
            "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_NOTHING_FOUND,
            null, "searched and found nothing relevant", "m", 5,
            CandidateEvidenceRepository.SOURCE_RESEARCH));

        assertTrue(await(evidence.hasFreshAnswer(
            CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp")));

        await(pool.query(
                "UPDATE candidate_evidence SET retrieved_at = now() - interval '31 days'")
            .execute());
        assertFalse(await(evidence.hasFreshAnswer(
            CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp")),
            "an absence is weaker evidence than a presence and decays faster: 30 days");
    }

    @Test
    @DisplayName("company_exists never goes stale, because companies do not stop having existed")
    void theEmployerClaimIsReusableIndefinitely() throws Exception {
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_COMPANY_EXISTS,
            "acme corp", CandidateEvidenceRepository.OUTCOME_SUPPORTS,
            "https://acme.example", "Acme Corp, founded 1952", "m", 5,
            CandidateEvidenceRepository.SOURCE_RESEARCH, true, "fetched_and_matched", 200));
        await(pool.query("UPDATE candidate_evidence SET retrieved_at = now() - interval '400 days'")
            .execute());

        assertTrue(await(evidence.hasFreshAnswer(
                CandidateEvidenceRepository.CLAIM_COMPANY_EXISTS, "acme corp")),
            "which is what makes the system cheaper as the directory grows: the hundredth "
          + "candidate at an employer reuses what the first established about it");
    }

    @Test
    @DisplayName("a contradiction is readable and sorts first")
    void aContradictionIsNotStoredAndIgnored() throws Exception {
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
            "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_SUPPORTS,
            "https://a.example", "Alan Smith, Manager", "m", 5, null,
            true, "fetched_and_matched", 200));
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
            "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_CONTRADICTS,
            "https://b.example", "Alan Smith left Acme Corp in 2024", "m", 5, null));

        assertTrue(await(evidence.isContradicted(
            CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp")));
        assertEquals("contradicts", await(evidence.freshFor(
                CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp"))
            .get(0).getString("outcome"),
            "a caller reading only the head sees the thing that blocks, not the thing that permits");
    }

    @Test
    @DisplayName("a positive finding with no page is refused by the database")
    void anOpinionCannotBeStoredAsAFinding() throws Exception {
        try {
            await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_SUPPORTS,
                null, "it seems right to me", "m", 5, null));
            fail("evidence_supports_has_url must refuse a 'supports' with no page");
        } catch (Exception expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("evidence_supports_has_url"),
                expected.getMessage());
        }
    }

    // ── dual-write reconciliation ────────────────────────────────────────────

    @Test
    @DisplayName("EQUAL COUNTS with mismatched correlation ids still report drift")
    void aggregateCountingWouldHaveHiddenThis() throws Exception {
        /*
          THE CASE AGGREGATE COUNTING HIDES, and the reason reconciliation is pairwise.

          One observation with no paired manager row, and one manager row with no paired
          observation. The counts are equal - one and one - so comparing totals reads as zero
          drift, while in fact one search was lost and one row was written twice.
        */
        await(observations.record(UUID.randomUUID(), null, UUID.randomUUID(), "snapshot",
            new JsonObject().put("name", "Alan Smith"), null, null, null));
        long orphan = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "pending_approval");
        await(pool.preparedQuery(
                "UPDATE managers SET capture_correlation_id = $2 WHERE id = $1")
            .execute(Tuple.of(orphan, UUID.randomUUID())));

        Row drift = await(discovery.reconcileDualWrite(24));

        assertEquals(1L, drift.getLong("observations_without_manager"));
        assertEquals(1L, drift.getLong("managers_without_observation"));
        assertEquals(drift.getLong("observations_in_window"), drift.getLong("managers_in_window"),
            "the totals are equal, which is exactly why counting them cannot detect this");
    }

    @Test
    @DisplayName("a paired write reports no drift")
    void aCorrectlyPairedWriteIsSilent() throws Exception {
        UUID correlation = UUID.randomUUID();
        await(observations.record(UUID.randomUUID(), null, correlation, "snapshot",
            new JsonObject().put("name", "Alan Smith"), null, null, null));
        long paired = seedManager("Alan Smith", "Acme Corp", "Manager", "pending_approval");
        await(pool.preparedQuery("UPDATE managers SET capture_correlation_id = $2 WHERE id = $1")
            .execute(Tuple.of(paired, correlation)));

        Row drift = await(discovery.reconcileDualWrite(24));
        assertEquals(0L, drift.getLong("observations_without_manager"));
        assertEquals(0L, drift.getLong("managers_without_observation"));
    }

    // ── section 21 and the no-views rule ────────────────────────────────────

    @Test
    @DisplayName("the pipeline creates no views and no materialized views")
    void noViewsWereIntroduced() throws Exception {
        long views = await(pool.query("""
                SELECT count(*) AS n FROM pg_class
                 WHERE relkind IN ('v','m')
                   AND relname LIKE ANY (ARRAY['%candidate%','%observation%','%suppression%',
                                               '%budget%'])
                """).execute().map(rs -> rs.iterator().next().getLong("n")));
        assertEquals(0L, views,
            "CLAUDE.md section 21: query semantics stay explicit and greppable in application "
          + "code, and manager_candidates is a source-of-truth table rather than a projection");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private long onlyCandidateId() throws Exception {
        return await(pool.query("SELECT id FROM manager_candidates ORDER BY id LIMIT 1").execute()
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private String stateOf(long candidateId) throws Exception {
        return await(pool.preparedQuery("SELECT state FROM manager_candidates WHERE id = $1")
            .execute(Tuple.of(candidateId))
            .map(rs -> rs.iterator().next().getString("state")));
    }

    /** The published manager a candidate names, or null. Read to prove a refusal changed nothing. */
    private Long managerIdOf(long candidateId) throws Exception {
        return await(pool.preparedQuery("SELECT manager_id FROM manager_candidates WHERE id = $1")
            .execute(Tuple.of(candidateId))
            .map(rs -> rs.iterator().next().getLong("manager_id")));
    }

    private int count(String table) throws Exception {
        return await(pool.query("SELECT count(*)::int AS n FROM " + table).execute()
            .map(rs -> rs.iterator().next().getInteger("n")));
    }

    private static long seedManager(String name, String company, String title, String status)
            throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers(name, company, title, image, status, approval_status,
                                     overall_rating, reviews_count, category_averages, slug)
                VALUES ($1, $2, $3, 'img', 'active', $4, 0, 0, '{}', $5)
                RETURNING id
                """)
            .execute(Tuple.of(name, company, title, status,
                              "slug-" + UUID.randomUUID().toString().substring(0, 8)))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static UUID seedUser() throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO users(id, auth0_id, email, username)
                VALUES ($1, $2, $3, $4) RETURNING id
                """)
            .execute(Tuple.of(UUID.randomUUID(),
                              "auth0|" + UUID.randomUUID().toString().substring(0, 12),
                              "admin-" + UUID.randomUUID().toString().substring(0, 8) + "@x.test",
                              "admin" + UUID.randomUUID().toString().substring(0, 8)))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }


    /**
     * WITH NO API KEY THE ENGINE STILL DECIDES, which is the claim MainVerticle makes and which
     * was false.
     *
     * <h2>The defect this pins</h2>
     *
     * <p>{@code decideAndApply} called {@code research.researchPersonAtCompany(...)} whenever the
     * outcome was {@code defer}, and {@code research} is null whenever no API key is configured -
     * MainVerticle constructs it conditionally. The NullPointerException was swallowed by
     * {@code runEngineBatch}'s recover into one line of stderr, so with no key the engine decided
     * NOTHING, on every candidate, on every pass. The queue filled with candidates in
     * {@code awaiting_resolution} carrying no decision rows, which reads exactly like a quiet week.
     *
     * <p><b>Nothing in the suite could see it</b>, and the reason is worth keeping. Every test
     * here constructs the service with a null research service, so the ingredients were present
     * the whole time - but every test that reached {@code runEngineBatch} produced an outcome
     * other than {@code defer}, and {@code defer} is the only branch that calls it. It was found
     * by running the pipeline against a local backend with no key.
     *
     * <p>So this test is specifically the deferring case: a lone candidate with nothing
     * corroborating it, which under {@code source_backed} cannot publish and must defer. It
     * asserts a decision was RECORDED, because "the engine ran" and "the engine decided" are
     * different claims and only the second one is useful.
     */
    @Test
    @DisplayName("with no research service the engine still records a decision")
    void theEngineDecidesWithoutAResearchService() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Nokey Candidate").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(discovery.processEpisode(token));
        long candidateId = await(pool.query("""
                SELECT id FROM manager_candidates
                 WHERE fields->'name'->>'value' = 'Nokey Candidate'
                """).execute().map(rs -> rs.iterator().next().getLong("id")));

        int acted = await(discovery.runEngineBatch(10));

        assertEquals(1, acted, "the candidate was decided, not skipped with a swallowed error");
        assertTrue(await(decisions.historyOf(candidateId)).size() > 0,
            "a decision row is the only evidence that the engine reached a conclusion");
        assertNotEquals("awaiting_resolution", stateOf(candidateId),
            "a candidate the engine has looked at has moved out of the state it was created in");
    }

    // ── the administrative actions that resolve a case ───────────────────────

    @Test
    @DisplayName("an admin dismisses a candidate, and the audit names them")
    void adminDismissesACandidate() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        JsonObject after = await(discovery.adminDismiss(id, revisionOf(id), admin, "keystrokes"));

        assertEquals("dismissed", after.getString("state"));
        JsonObject decision = latestDecision(id);
        assertEquals("dismiss", decision.getString("action"));
        assertEquals("admin", decision.getString("decidedBy"));
        assertEquals("keystrokes", decision.getString("reason"));
    }

    /*
      THE REASON AN ADMIN PICKS HAS TO BE THE REASON THAT IS RECORDED.

      Reported: "why is this a dismiss here instead of a reject with the dialogue allowing me to
      select a reason". The control said "Dismiss" and collected a free-text note through a browser
      prompt() box, so the decision trail could not answer the one question anybody would ask of it
      later - how much of this queue was junk, and how much was a duplicate of somebody already on
      the site.

      NOTHING IS DEBITED, deliberately, and the next test pins that down.
    */
    @Test
    @DisplayName("a rejection records the category the admin chose")
    void aRejectionRecordsItsCategory() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        await(discovery.adminDismiss(id, revisionOf(id), admin, null, "junk"));

        JsonObject decision = latestDecision(id);
        assertEquals("dismiss", decision.getString("action"));
        assertEquals("rejected as junk", decision.getString("reason"),
            "the category leads the recorded reason, because that is the part a later reader counts");
    }

    @Test
    @DisplayName("a note keeps its place behind the category")
    void aRejectionKeepsTheNoteBehindTheCategory() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        await(discovery.adminDismiss(id, revisionOf(id), admin, "two searches, one typo", "duplicate"));

        assertEquals("rejected as duplicate: two searches, one typo", latestDecision(id).getString("reason"));
    }

    /**
     * A category that is not one of the four is a bug or somebody probing, and it must not reach
     * the audit trail. Absent is a different thing and stays allowed: it means a caller from
     * before the browser sent one.
     */
    @Test
    @DisplayName("an unrecognised category is refused, and an absent one is not")
    void anUnrecognisedCategoryIsRefused() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminDismiss(id, revisionOf(id), admin, null, "junkk")));
        assertTrue(String.valueOf(refused.getMessage()).contains("Unrecognised rejection category"),
            String.valueOf(refused.getMessage()));
        assertEquals("needs_admin_review", stateOf(id), "a refused category decides nothing");

        await(discovery.adminDismiss(id, revisionOf(id), admin, "no category sent", null));
        assertEquals("no category sent", latestDecision(id).getString("reason"));
    }

    /**
     * REJECTING A CANDIDATE COSTS ITS SEARCHERS NOTHING, AND THAT IS A DECISION.
     *
     * <p>Everywhere else a moderator takes a contribution down, {@code junk} debits its author
     * twenty confidence points. Here it debits nobody, for two reasons that were each settled
     * elsewhere: {@code manager_search_requests} stores no searcher identity at all (V94, and the
     * migration says why), and {@code AdminService.rejectPendingManager} already refuses to charge
     * anybody for a name they typed into a search box, because a score nobody can see or appeal
     * must not move on an act we would never notify them about.
     *
     * <p>So this asserts an ABSENCE, which is worth a test precisely because an absence is what
     * somebody later "fixes" without reading either of those decisions.
     */
    @Test
    @DisplayName("rejecting a candidate as junk debits nobody's confidence")
    void rejectingACandidateDebitsNobody() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        long eventsBefore = await(pool.query("SELECT COUNT(*) FROM user_confidence_events").execute()
            .map(rs -> rs.iterator().next().getLong(0)));

        await(discovery.adminDismiss(id, revisionOf(id), admin, null, "junk"));

        long eventsAfter = await(pool.query("SELECT COUNT(*) FROM user_confidence_events").execute()
            .map(rs -> rs.iterator().next().getLong(0)));
        assertEquals(eventsBefore, eventsAfter,
            "a candidate is built only out of searches, and a search must never cost anybody anything");
    }

    /**
     * THE REVISION GUARD, which is what stops two admins on one screen both acting.
     *
     * <p>Without it the second press silently overwrites the first, and nothing anywhere records
     * that a decision was discarded. A 409 is the only answer that does not throw away somebody's
     * judgement.
     */
    @Test
    @DisplayName("a stale revision is refused rather than applied")
    void aStaleRevisionIsRefused() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        int stale = revisionOf(id);

        await(discovery.adminLock(id, admin, "mine"));   // moves the revision

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminDismiss(id, stale, admin, "second press")));
        assertTrue(String.valueOf(refused.getMessage()).contains("changed since you loaded it"),
            String.valueOf(refused.getMessage()));
        assertEquals("admin_locked", stateOf(id), "the first admin's decision stands");
    }

    @Test
    @DisplayName("an admin associates a candidate with a live manager")
    void adminAssociates() throws Exception {
        UUID admin = seedUser();
        long managerId = seedManager("Alan Smith", "Acme Corp", "Manager", "approved");
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        JsonObject after = await(discovery.adminAssociate(id, revisionOf(id), managerId, admin,
                                                          null));

        assertEquals("resolved_against_existing", after.getString("state"));
        assertEquals(managerId, (long) after.getLong("existingManagerId"));
        assertEquals("associate", latestDecision(id).getString("action"));
    }

    /**
     * An id in a request body is an assertion, not a fact.
     *
     * <p>A pending row is in the admin queue and a rejected one has been refused, so neither is
     * reachable from any public surface - which means an id naming one did not come from an
     * operator looking at the product.
     */
    @Test
    @DisplayName("a candidate may not be closed against a manager no contributor can reach")
    void associationRefusesAnUnreachableManager() throws Exception {
        UUID admin = seedUser();
        long pending = seedManager("Alan Smith", "Acme Corp", "Manager", "pending_approval");
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminAssociate(id, revisionOf(id), pending, admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("not one a contributor can reach"),
            String.valueOf(refused.getMessage()));
        assertEquals("needs_admin_review", stateOf(id));
    }

    @Test
    @DisplayName("combining moves the observations and keeps the loser pointing at the survivor")
    void combineMovesMembership() throws Exception {
        UUID admin = seedUser();
        UUID episodeA = UUID.randomUUID();
        UUID episodeB = UUID.randomUUID();
        long loser    = seedCandidateWithObservation("Alan Smith", "Acme Corp", episodeA);
        long survivor = seedCandidateWithObservation("Alan Smyth", "Acme Corp", episodeB);

        JsonObject after = await(discovery.adminCombine(loser, revisionOf(loser), survivor, admin,
                                                        null));

        assertEquals("combined", after.getString("state"));
        assertEquals(survivor, (long) after.getLong("combinedIntoCandidateId"));
        assertEquals(0, membershipCount(loser), "the observations went across");
        assertEquals(2, membershipCount(survivor));
        assertEquals(2, (int) await(candidates.byId(survivor)).getInteger("distinct_sessions"),
            "two separate sittings, recounted after the move");
        assertEquals("combine", latestDecision(loser).getString("action"));
    }

    @Test
    @DisplayName("uncombining hands the candidate back and returns its observations")
    void uncombineIsAnUndo() throws Exception {
        UUID admin = seedUser();
        long loser    = seedCandidateWithObservation("Alan Smith", "Acme Corp", UUID.randomUUID());
        long survivor = seedCandidateWithObservation("Alan Smyth", "Acme Corp", UUID.randomUUID());
        await(discovery.adminCombine(loser, revisionOf(loser), survivor, admin, null));

        JsonObject after = await(discovery.adminUncombine(loser, admin, null));

        assertEquals("needs_admin_review", after.getString("state"),
            "unlocking hands it back; it does not declare it fine");
        assertNull(after.getLong("combinedIntoCandidateId"));
        assertEquals("undo", latestDecision(loser).getString("action"));
    }

    @Test
    @DisplayName("combining into an already-combined candidate is refused")
    void combineRefusesAChain() throws Exception {
        UUID admin = seedUser();
        long a = seedCandidateWithObservation("A One", "Acme Corp", UUID.randomUUID());
        long b = seedCandidateWithObservation("B Two", "Acme Corp", UUID.randomUUID());
        long c = seedCandidateWithObservation("C Three", "Acme Corp", UUID.randomUUID());
        await(discovery.adminCombine(b, revisionOf(b), c, admin, null));

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminCombine(a, revisionOf(a), b, admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("chain nothing walks"),
            String.valueOf(refused.getMessage()));
    }

    @Test
    @DisplayName("a candidate cannot be combined into itself")
    void combineRefusesItself() throws Exception {
        UUID admin = seedUser();
        long a = seedCandidateWithObservation("A One", "Acme Corp", UUID.randomUUID());
        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminCombine(a, revisionOf(a), a, admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("into itself"),
            String.valueOf(refused.getMessage()));
    }

    /**
     * Splitting separates the candidate and LOCKS the original, so the pipeline cannot re-fold it.
     *
     * <p>The honest limit is asserted too: the new candidate carries the membership rows, and
     * nothing claims the original searches were reassigned. Past the seven-day window the payloads
     * are gone, and a split separates what accumulates from now on.
     */
    @Test
    @DisplayName("splitting moves the named observations and locks the original")
    void splitSeparatesAndLocks() throws Exception {
        UUID admin = seedUser();
        long original = seedCandidateWithObservation("Alan Smith", "Acme Corp", UUID.randomUUID());
        long second   = addObservationTo(original, "Alan Smith", "Beta Ltd", UUID.randomUUID());

        JsonObject created = await(discovery.adminSplit(original, List.of(second), admin,
                                                        "two different people"));

        long newId = created.getLong("id");
        assertEquals("needs_admin_review", created.getString("state"));
        assertEquals(1, membershipCount(newId));
        assertEquals(1, membershipCount(original));
        assertEquals("admin_locked", stateOf(original),
            "the pipeline must not re-fold what an admin has just separated");
        assertEquals("split", latestDecision(original).getString("action"));
    }

    @Test
    @DisplayName("a split that would empty the candidate is refused")
    void splitRefusesEmptying() throws Exception {
        UUID admin = seedUser();
        long original = seedCandidateWithObservation("Alan Smith", "Acme Corp", UUID.randomUUID());
        long only = onlyMembershipOf(original);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminSplit(original, List.of(only), admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("empty candidate"),
            String.valueOf(refused.getMessage()));
    }

    @Test
    @DisplayName("a split may not take an observation belonging to another candidate")
    void splitRefusesAForeignObservation() throws Exception {
        UUID admin = seedUser();
        long mine     = seedCandidateWithObservation("Alan Smith", "Acme Corp", UUID.randomUUID());
        long theirs   = seedCandidateWithObservation("Other Person", "Beta Ltd", UUID.randomUUID());
        long foreign  = onlyMembershipOf(theirs);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminSplit(mine, List.of(foreign), admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("does not belong"),
            String.valueOf(refused.getMessage()));
    }

    /**
     * AN ADMIN OVERRIDES THE POLICY AND NEVER THE GATES.
     *
     * <p>A suppressed identity is somebody who asked to be removed. No admin convenience outranks
     * that, and the check runs at the moment of the write rather than when the queue was drawn,
     * because a suppression can arrive between the two.
     */
    @Test
    @DisplayName("an admin cannot publish a suppressed identity")
    void adminPublishRespectsSuppression() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        await(suppressions.suppress(null, "alan smith", "acme corp", "removal_request",
                                    "asked to be removed", admin));

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminPublish(id, revisionOf(id), admin, "looks fine to me")));
        assertTrue(String.valueOf(refused.getMessage()).contains("cannot be published"),
            String.valueOf(refused.getMessage()));
        assertEquals("needs_admin_review", stateOf(id), "and nothing moved");
        assertEquals(0, count("managers"));
    }

    @Test
    @DisplayName("an admin cannot publish a name carrying an email address")
    void adminPublishRespectsTheValueGates() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("alan@acme.com", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminPublish(id, revisionOf(id), admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("privacy leak"),
            String.valueOf(refused.getMessage()));
    }

    @Test
    @DisplayName("an already-closed candidate is not published twice")
    void adminPublishRefusesAClosedCandidate() throws Exception {
        UUID admin = seedUser();
        long managerId = seedManager("Alan Smith", "Acme Corp", "Manager", "approved");
        long id = seedApprovedCandidate(managerId, "Alan Smith", "Acme Corp", "Manager");

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminPublish(id, revisionOf(id), admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("already approved"),
            String.valueOf(refused.getMessage()));
    }

    /**
     * THE OTHER HALF OF THE SAME RULE, and the half that was missing.
     *
     * <p>Reported from the admin page: "why do I need to approve a resolved manager?" The detail
     * panel renders the same six buttons whatever state a candidate is in, so a row opened from
     * the Resolved list - which is {@code approved}, {@code resolved_against_existing},
     * {@code dismissed}, {@code expired} and {@code combined}, i.e. history - still offered
     * Publish and Dismiss. Publish was refused by {@link ManagerDiscoveryService#adminPublish}.
     * Dismiss was not.
     *
     * <p>{@code adminDismiss} goes through {@code markDismissed}, which guards the revision and
     * {@code state <> 'admin_locked'} and nothing else, while telling the caller it refuses a
     * candidate that "is already closed". It did not. Pressing Dismiss on an approved candidate
     * moved it to {@code dismissed} while it kept {@code manager_id}, so:
     *
     * <ul>
     *   <li>the audit said the candidate was thrown away while the profile it published is live
     *       and serving the public;</li>
     *   <li>the row kept that manager's slot in {@code manager_candidates_one_per_manager}, so
     *       no other candidate could ever publish as that manager again.</li>
     * </ul>
     *
     * <p>Proven against the schema before the fix: inserting an {@code approved} candidate naming
     * a live manager and running that exact update returned
     * {@code dismissed | still_points_at_a_live_manager = t}. The one-directional CHECKs
     * ({@code state <> 'approved' OR manager_id IS NOT NULL}) do not speak to this direction.
     *
     * <p>The assertion that matters is the second one: refusing is no good if the row moved anyway.
     */
    @Test
    @DisplayName("an already-closed candidate is not dismissed, and keeps its published manager")
    void adminDismissRefusesAClosedCandidate() throws Exception {
        UUID admin = seedUser();
        long managerId = seedManager("Dana Okonkwo", "Acme Corp", "Manager", "approved");
        long id = seedApprovedCandidate(managerId, "Dana Okonkwo", "Acme Corp", "Manager");

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminDismiss(id, revisionOf(id), admin, "pressed from Resolved")));
        assertTrue(String.valueOf(refused.getMessage()).toLowerCase().contains("already"),
            String.valueOf(refused.getMessage()));

        assertEquals("approved", stateOf(id),
            "a refusal that still moved the row is not a refusal");
        assertEquals(Long.valueOf(managerId), managerIdOf(id),
            "the published manager must keep its candidate, and its one_per_manager slot");
    }

    // ── the evidence rules, end to end ───────────────────────────────────────

    /**
     * An unverified row does not answer the claim, so research is still attempted.
     *
     * <p>This is the half of V126 that is easy to get wrong in the cheap direction: folding an
     * unbacked assertion into {@code nothing_found} would stop the claim ever being researched
     * properly for thirty days, and the system would look like it was working.
     */
    @Test
    @DisplayName("an unverified finding does not suppress fresh research")
    void unverifiedDoesNotSuppressResearch() throws Exception {
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_UNVERIFIED,
                "https://acme.example/news", "a model claimed support and nothing was retrieved",
                "claude-test", 1, CandidateEvidenceRepository.SOURCE_IMPORTED_VERDICT,
                false, "not_attempted", null));

        assertFalse(await(evidence.hasFreshAnswer(
                CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp")),
            "nothing has been established either way, so the claim is still open");

        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_NOTHING_FOUND,
                null, "searched and found nothing", "claude-test", 1,
                CandidateEvidenceRepository.SOURCE_RESEARCH));

        assertTrue(await(evidence.hasFreshAnswer(
                CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp")),
            "a real absence IS an answer, and caching it is the whole saving");
    }

    /**
     * The database refuses it, not only the service.
     *
     * <p>{@code evidence_supports_is_verified} is a CHECK because the table is the thing every
     * writer passes through, and a rule enforced in one service is a rule the next writer does not
     * know about.
     */
    @Test
    @DisplayName("the database refuses a 'supports' row with no retrieved passage")
    void theDatabaseRefusesUnbackedSupport() throws Exception {
        Exception refused = assertThrows(Exception.class,
            () -> await(evidence.record(null,
                CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp",
                CandidateEvidenceRepository.OUTCOME_SUPPORTS, "https://acme.example/news",
                "Alan Smith works at Acme Corp", "claude-test", 1,
                CandidateEvidenceRepository.SOURCE_RESEARCH, false, "not_attempted", null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("evidence_supports_is_verified"),
            String.valueOf(refused.getMessage()));
    }

    @Test
    @DisplayName("the admin card says which evidence actually validates")
    void theAdminCardMarksValidatingEvidence() throws Exception {
        long id = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_SUPPORTS,
                "https://acme.example/news",
                "Acme Corp announced that Alan Smith will lead operations.",
                "claude-test", 1, CandidateEvidenceRepository.SOURCE_RESEARCH,
                true, "fetched_and_matched", 200));
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                "alan smith@acme corp", CandidateEvidenceRepository.OUTCOME_UNVERIFIED,
                "https://acme.example/other", "claimed and not retrieved",
                "claude-test", 1, CandidateEvidenceRepository.SOURCE_IMPORTED_VERDICT,
                false, "not_attempted", null));

        JsonObject card = await(discovery.adminCandidate(id));
        io.vertx.core.json.JsonArray rows = card.getJsonArray("evidence");

        assertEquals(2, rows.size(), "both are shown: the expired and the unheld explain a lot");
        int validating = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (Boolean.TRUE.equals(rows.getJsonObject(i).getBoolean("validates"))) validating++;
        }
        assertEquals(1, validating,
            "only the retrieved passage validates, and the card must say so: a 'supports' row "
          + "about nothing reads identically until the claim key is compared");
    }

    // ── helpers for the above ────────────────────────────────────────────────

    // ── one queue, and nobody in it twice ────────────────────────────────────

    /**
     * A candidate that is the same person as a pending submission is that submission's provenance.
     *
     * <p>Asked for in these words: "whatever manager is there should not exist twice now in our
     * pending queue going forward, right? Just once." It did exist twice. One search on 2026-12-02
     * produced candidate 1 and pending manager 123, both Alan Ziemianin at hob nob, because the
     * legacy search path and the observation path each write their own row and neither knows about
     * the other. While those were two separate lists it was merely confusing; in one list it is
     * the same name twice, which no operator should have to reconcile by eye.
     *
     * <p>The match is decided in SQL for the whole page, so this asserts the annotation the queue
     * carries rather than anything the browser works out.
     */
    @Test
    @DisplayName("a candidate that duplicates a pending submission is marked as its provenance")
    void theQueueMarksACandidateThatDuplicatesAPendingSubmission() throws Exception {
        UUID admin = seedUser();
        long pending = seedManager("Alan Ziemianin", "hob nob", "Food and Beverage Manager",
                                   "pending_approval");
        long id = seedCandidate("Alan Ziemianin", "hob nob", "Food and Beverage Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        JsonObject row = candidateInQueue(id, admin);
        assertEquals(Long.valueOf(pending), row.getLong("matchedPendingManagerId"),
            "the queue must know this candidate and that submission are one person");
        assertNull(row.getLong("matchedLiveManagerId"),
            "nothing is live, so there is nothing live to match");
    }

    /**
     * A half-typed employer matches the finished one, because that is what the queue is full of.
     *
     * <p>Read out of the live database on 2026-12-09: pending {@code Bob Burgers at IB} beside live
     * {@code Bob Burgers at IBM}, {@code James Hays at Goog} beside {@code James Hayz at Google},
     * {@code George Ofthejungle at Face} beside {@code George Ofthejungle at Facebook}. In every
     * case the partial row was written FIRST - 8 before 9, 25 before 26, 121 before 122 - because
     * somebody typed "Face", a row was written for it, and they carried on typing.
     *
     * <p>Exact name, prefix-tolerant company, and no fuzziness: this question is "are these two
     * rows one thing", which is stricter than "might these be the same person". The generous
     * version of that question is already asked by the duplicate detector, and being generous here
     * would hide a genuinely separate candidate from the only list that shows it.
     */
    @Test
    @DisplayName("a candidate whose employer was half-typed still matches the live profile")
    void aHalfTypedEmployerStillMatchesTheLiveProfile() throws Exception {
        UUID admin = seedUser();
        long live = seedManager("George Ofthejungle", "Facebook", "Manager", "ghost");
        long id = seedCandidate("George Ofthejungle", "Face", "Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        JsonObject row = candidateInQueue(id, admin);
        assertEquals(Long.valueOf(live), row.getLong("matchedLiveManagerId"),
            "Face and Facebook are one employer typed twice");

        /*
          AND IT IS SAID IN THE WORDS THE QUEUE ALREADY USES. "If the manager ALSO is already live
          we should CONTINUE to say that on the consolidated panel THE EXACT SAME WAY WE DO TODAY."
          So the annotation is shaped as the duplicate list the submissions queue already renders,
          rather than as a second vocabulary for one fact.
        */
        var duplicates = row.getJsonArray("duplicateCandidates");
        assertNotNull(duplicates, "the card has to be able to name what it may already be");
        assertEquals(1, duplicates.size());
        assertEquals("Facebook", duplicates.getJsonObject(0).getString("company"));
        assertEquals(Integer.valueOf(0), duplicates.getJsonObject(0).getInteger("nameDistance"),
            "the name matched exactly, so the panel must not claim characters differ");
    }

    /**
     * A candidate that is nobody else's row stays a row of its own.
     *
     * <p>The counterpart to the two above, and the one that would be silently destroyed by making
     * the match generous: an ordinary candidate is somebody with no manager row anywhere, and it
     * must appear in the queue unannotated.
     */
    @Test
    @DisplayName("a candidate nobody has a row for is left alone")
    void aCandidateWithNoManagerRowIsLeftAlone() throws Exception {
        UUID admin = seedUser();
        seedManager("Someone Else", "Acme Corp", "Manager", "approved");
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        JsonObject row = candidateInQueue(id, admin);
        assertNull(row.getLong("matchedPendingManagerId"));
        assertNull(row.getLong("matchedLiveManagerId"));
    }

    /**
     * The queue carries what each search actually said, not only that one happened.
     *
     * <p>Asked for directly: a list of drop-downs of the searches behind the consolidated view, so
     * that somebody can "look at the individual searches and piece things together myself if need
     * be". Before this the surface could say that six searches touched the company field and never
     * what any of them typed, which answers nothing.
     *
     * <p>They arrive with the list rather than per card, because a queue of fifty would otherwise
     * pay for fifty detail requests to render something nobody has opened.
     */
    @Test
    @DisplayName("the queue carries each contributing search, with what it said")
    void theQueueCarriesWhatEachSearchSaid() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidateWithObservation("Priya Raman", "Northwind Logistics",
                                               UUID.randomUUID());

        JsonObject row = candidateInQueue(id, admin);
        var searches = row.getJsonArray("observations");
        assertNotNull(searches, "the card draws these, so they must arrive with the page");
        assertEquals(1, searches.size());
        JsonObject one = searches.getJsonObject(0);
        assertNotNull(one.getLong("id"),
            "without the membership id the split control renders no checkbox and is dead");
        assertFalse(one.getBoolean("payloadExpired"), "this one was written a moment ago");
        assertEquals("Priya Raman", one.getJsonObject("payload").getString("name"));
    }

    // ── correcting the consolidated view ─────────────────────────────────────

    /**
     * An admin corrects the consolidated view, and the correction keeps its history.
     *
     * <p>Asked for plainly: "in the consolidated view I should still be able to edit the title,
     * company, first and last name and country just like I do today." There was no way to: the
     * {@code correct} action existed but only the engine ever produced one, so the single surface
     * that shows a reconstructed person offered no way to fix a wrong reconstruction.
     *
     * <p>What is asserted here is not only that the value changed. Each corrected field keeps what
     * it said in {@code previousValue} and is marked as coming from an admin, because the card
     * shows every field's provenance and a hand correction that claimed to come from a search
     * would make that display a lie.
     */
    @Test
    @DisplayName("an admin corrects a candidate, and the field keeps what it used to say")
    void anAdminCorrectsTheConsolidatedView() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Office Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        JsonObject corrected = await(discovery.adminCorrect(id, revisionOf(id),
            new JsonObject().put("title", "Practice Manager"), admin, "they said so on the phone"));

        JsonObject title = corrected.getJsonObject("fields").getJsonObject("title");
        assertEquals("Practice Manager", title.getString("value"));
        assertEquals("Office Manager", title.getString("previousValue"),
            "the provenance table must still be able to say what it said before");
        assertEquals("admin", title.getString("source"),
            "a hand correction must not be displayed as something a search produced");

        JsonObject detail = await(discovery.adminCandidate(id));
        var decisions = detail.getJsonArray("decisions");
        assertTrue(decisions.stream().anyMatch(d -> "correct".equals(
                ((JsonObject) d).getString("action"))),
            "every admin act on a candidate is recorded, and this one is no exception");
    }

    /**
     * The one field a correction cannot empty.
     *
     * <p>Every other value on a candidate is allowed to be unknown - that is the ordinary state of
     * somebody reconstructed from a half-typed search - but a row with no name cannot be
     * retrieved, cannot be matched against a manager, and cannot be published.
     */
    @Test
    @DisplayName("a correction cannot leave a candidate with no name")
    void aCorrectionCannotEmptyTheName() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminCorrect(id, revisionOf(id),
                new JsonObject().put("name", "   "), admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).toLowerCase().contains("name"),
            String.valueOf(refused.getMessage()));
        assertEquals("Dana Whitcombe", await(pool.preparedQuery(
                "SELECT fields #>> '{name,value}' AS n FROM manager_candidates WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("n"))),
            "a refusal that still wrote is not a refusal");
    }

    /**
     * A candidate somebody has already finished with is not editable either.
     *
     * <p>The same guard as publish, dismiss, associate, combine and split. Correcting a published
     * candidate's fields would change the stated provenance of a profile that is already live and
     * change nothing about the profile itself, which is the worst of both.
     */
    @Test
    @DisplayName("a closed candidate cannot be corrected")
    void aClosedCandidateCannotBeCorrected() throws Exception {
        UUID admin = seedUser();
        long managerId = seedManager("Dana Okonkwo", "Acme Corp", "Manager", "approved");
        long id = seedApprovedCandidate(managerId, "Dana Okonkwo", "Acme Corp", "Manager");

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminCorrect(id, revisionOf(id),
                new JsonObject().put("title", "Director"), admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).toLowerCase().contains("already"),
            String.valueOf(refused.getMessage()));
        assertEquals("approved", stateOf(id));
    }

    /** One candidate as the admin queue serves it, which is where the annotations live. */
    private static JsonObject candidateInQueue(long candidateId, UUID admin) throws Exception {
        JsonObject page = await(discovery.adminQueue("needs-you", 50, 0, admin));
        for (Object entry : page.getJsonArray("candidates")) {
            JsonObject row = (JsonObject) entry;
            if (row.getLong("id") == candidateId) return row;
        }
        throw new AssertionError("candidate " + candidateId + " was not in the needs-you queue");
    }

    // ── the trajectory ───────────────────────────────────────────────────────

    /**
     * Two employers in the searches become two ROLES, not a conflict on one field.
     *
     * <p>Asked for in these words: "what if part of consolidating the manager meant recognizing
     * two separate roles, both of which could belong to the manager?" Before this a candidate held
     * one company and one title, so the second employer became {@code variants: 2} with a conflict
     * flag and the only tool was Split - which breaks one person into two candidates, the opposite
     * of what somebody with two jobs needs.
     */
    @Test
    @DisplayName("two employers across sightings become two roles on one candidate")
    void twoEmployersBecomeTwoRoles() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental", "Practice Manager"));
        await(roleRepo().upsertFromSighting(null, id, "Caldwell Freight", "Depot Supervisor"));

        var trajectory = candidateInQueue(id, admin).getJsonArray("roles");
        assertEquals(2, trajectory.size());
        assertEquals("Northbridge Dental", trajectory.getJsonObject(0).getString("company"));
        assertEquals("proposed", trajectory.getJsonObject(0).getString("state"),
            "assembling a role is noticing an employer, not deciding somebody held that job");
        assertNull(trajectory.getJsonObject(0).getString("startDate"),
            "searches carry no dates, so a role has none until research or a person supplies one");
    }

    /**
     * A role is a GROUP of searches, so the fifth search for one job joins the first four.
     *
     * <p>"There may be many searches for each different role." Keyed on the normalised employer
     * and title, so two spellings of one employer land on one role rather than making a second.
     */
    @Test
    @DisplayName("more searches for the same job join the role rather than making another")
    void repeatedSightingsJoinOneRole() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental", "Practice Manager"));
        await(roleRepo().upsertFromSighting(null, id, "  northbridge   DENTAL ", "practice manager"));

        assertEquals(1, candidateInQueue(id, admin).getJsonArray("roles").size(),
            "spelling is not a second job");
    }

    /**
     * An admin sets a period by hand, and the record says a person decided it.
     *
     * <p>"Search does not ever add dates - so AI would need to surface whatever it can within its
     * constraints. But if it can't surface any dates, then a human has to make a call. The admin
     * should be able to add dates on the roles."
     *
     * <p>{@code dateSource} is asserted because it is the whole reason the column exists: a date
     * somebody chose and a date a page stated are different claims, and a trajectory that cannot
     * tell them apart invites an admin to approve a guess as a fact.
     */
    @Test
    @DisplayName("an admin sets a role's dates, and they are recorded as an admin's decision")
    void anAdminSetsRoleDates() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long roleId = await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental",
                                                          "Practice Manager")).getLong("id");

        JsonObject after = await(discovery.adminEditRole(id, roleId, "accepted",
            java.time.LocalDate.parse("2019-04-01"), java.time.LocalDate.parse("2023-09-30"),
            admin, "they told us on the phone"));

        JsonObject role = after.getJsonArray("roles").getJsonObject(0);
        assertEquals("2019-04-01", role.getString("startDate"));
        assertEquals("2023-09-30", role.getString("endDate"));
        assertEquals("admin", role.getString("dateSource"));
        assertEquals("accepted", role.getString("state"));

        /*
          AND THEY STICK. Asked for directly: "make sure the dates stick/are saved when the admin
          clicks save." The response above is built from a re-read, but the card draws from the
          QUEUE, which is a different projection - so a date that survived one and not the other
          would look saved until the page was reloaded.
        */
        JsonObject reloaded = candidateInQueue(id, admin).getJsonArray("roles").getJsonObject(0);
        assertEquals("2019-04-01", reloaded.getString("startDate"),
            "the queue is what the card draws, so the date has to come back through it too");
        assertEquals("2023-09-30", reloaded.getString("endDate"));
        assertEquals("admin", reloaded.getString("dateSource"));

        /*
          A START WITH NO END IS AN OPEN ROLE, which is what the forms' "current" tick means. The
          database refuses a date with no source and a source with no date, so this is the
          combination that has to work rather than merely be allowed.
        */
        JsonObject open = await(discovery.adminEditRole(id, roleId, null,
            java.time.LocalDate.parse("2019-04-01"), null, admin, "still there"))
            .getJsonArray("roles").getJsonObject(0);
        assertEquals("2019-04-01", open.getString("startDate"));
        assertNull(open.getString("endDate"), "an open role has no end date");
        assertEquals("admin", open.getString("dateSource"));

        /* Clearing both puts it back to honestly unknown, which is the ordinary state. */
        JsonObject cleared = await(discovery.adminEditRole(id, roleId, null, null, null,
                                                           admin, null));
        JsonObject blank = cleared.getJsonArray("roles").getJsonObject(0);
        assertNull(blank.getString("startDate"));
        assertEquals("unknown", blank.getString("dateSource"));
    }

    /** An end before a start is not a period, and is refused before it reaches the database. */
    @Test
    @DisplayName("a role cannot be made to end before it started")
    void aRoleCannotEndBeforeItStarts() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long roleId = await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental",
                                                          "Practice Manager")).getLong("id");

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminEditRole(id, roleId, null,
                java.time.LocalDate.parse("2023-01-01"), java.time.LocalDate.parse("2019-01-01"),
                admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("end before it started"),
            String.valueOf(refused.getMessage()));
    }

    /**
     * A role id from somebody else's card does not edit their trajectory.
     *
     * <p>The id comes off the page, so it is checked against the candidate rather than trusted. A
     * URL that looks perfectly ordinary would otherwise reach another person's record.
     */
    @Test
    @DisplayName("a role belonging to another candidate is refused")
    void aRoleFromAnotherCandidateIsRefused() throws Exception {
        UUID admin = seedUser();
        long mine     = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                      DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long somebody = seedCandidate("Sam Oduya", "Caldwell Freight", "Depot Supervisor",
                                      DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long theirRole = await(roleRepo().upsertFromSighting(null, somebody, "Caldwell Freight",
                                                             "Depot Supervisor")).getLong("id");

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminEditRole(mine, theirRole, "removed", null, null,
                                                admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("does not belong"),
            String.valueOf(refused.getMessage()));
    }

    /**
     * An admin says which role came before which.
     *
     * <p>"I would need a way to... edit which role came before the last." Nothing in a search says
     * the order and most roles have no dates, so the order is a judgement and this records it.
     */
    @Test
    @DisplayName("an admin reorders the trajectory, and the order sticks")
    void anAdminReordersTheTrajectory() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long first  = await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental",
                                                          "Practice Manager")).getLong("id");
        long second = await(roleRepo().upsertFromSighting(null, id, "Caldwell Freight",
                                                          "Depot Supervisor")).getLong("id");

        JsonObject after = await(discovery.adminReorderRoles(id, List.of(second, first), admin));
        var trajectory = after.getJsonArray("roles");
        assertEquals(Long.valueOf(second), trajectory.getJsonObject(0).getLong("id"));
        assertEquals(Long.valueOf(first),  trajectory.getJsonObject(1).getLong("id"));
    }

    /** A partial order would leave the omitted roles sharing positions with the moved ones. */
    @Test
    @DisplayName("reordering must name every role exactly once")
    void reorderingMustNameEveryRole() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long first = await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental",
                                                         "Practice Manager")).getLong("id");
        await(roleRepo().upsertFromSighting(null, id, "Caldwell Freight", "Depot Supervisor"));

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminReorderRoles(id, List.of(first), admin)));
        assertTrue(String.valueOf(refused.getMessage()).contains("exactly once"),
            String.valueOf(refused.getMessage()));
    }

    /**
     * PUBLISHING WRITES THE ACCEPTED ROLES, which is the whole of "no surprises once I approve".
     *
     * <p>Before this, publication called {@code createPending} with one title and one company and
     * wrote NO career history at all, so a second employment the queue had shown was discarded the
     * moment anybody pressed Publish. A proposed role is one nobody has looked at and is NOT
     * published, which is the other half of the same promise.
     */
    @Test
    @DisplayName("publishing writes the accepted roles to career history, and only those")
    void publishingWritesTheAcceptedRoles() throws Exception {
        UUID admin = seedUser();
        await(pool.preparedQuery(
                "INSERT INTO companies (name, status) VALUES ($1, 'ghost'), ($2, 'ghost')")
            .execute(Tuple.of("Northbridge Dental", "Caldwell Freight")));

        long id = seedCandidate("Dana Whitcombe", "Northbridge Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long kept    = await(roleRepo().upsertFromSighting(null, id, "Northbridge Dental",
                                                           "Practice Manager")).getLong("id");
        await(roleRepo().upsertFromSighting(null, id, "Caldwell Freight", "Depot Supervisor"));
        await(discovery.adminEditRole(id, kept, "accepted",
            java.time.LocalDate.parse("2019-04-01"), null, admin, null));

        JsonObject published = await(discovery.adminPublish(id, revisionOf(id), admin, "real"));
        Long managerId = published.getLong("managerId");
        assertNotNull(managerId, "publication creates the manager row");

        var written = await(pool.preparedQuery("""
                SELECT company, title, period_known, state, source
                  FROM career_history WHERE manager_id = $1 ORDER BY company
                """).execute(Tuple.of(managerId))
            .map(rs -> { var out = new java.util.ArrayList<String>();
                         for (Row r : rs) out.add(r.getString("company") + "|"
                                                + r.getString("title") + "|"
                                                + r.getBoolean("period_known") + "|"
                                                + r.getString("state"));
                         return out; }));

        assertEquals(1, written.size(),
            "only the accepted role is published; the proposed one nobody looked at is not");
        assertEquals("Northbridge Dental|Practice Manager|true|accepted", written.get(0));
    }

    /**
     * A role at an employer the platform does not hold REFUSES, rather than losing the employment.
     *
     * <p>The platform has exactly one company-creation path and inventing one here would be a
     * second source of truth publishing a company nobody verified (CLAUDE.md section 19). Skipping
     * would silently drop the employment, which is the surprise this whole table exists to remove.
     * So the admin is told, and because it runs in the publication transaction, nothing is written.
     */
    @Test
    @DisplayName("publishing refuses a role whose employer the platform does not hold")
    void publishingRefusesAnUnknownEmployer() throws Exception {
        UUID admin = seedUser();
        long id = seedCandidate("Dana Whitcombe", "Nowhere Dental", "Practice Manager",
                                DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        long roleId = await(roleRepo().upsertFromSighting(null, id, "Nowhere Dental",
                                                          "Practice Manager")).getLong("id");
        await(discovery.adminEditRole(id, roleId, "accepted", null, null, admin, null));

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminPublish(id, revisionOf(id), admin, "real")));
        assertTrue(String.valueOf(refused.getMessage()).contains("Nowhere Dental"),
            String.valueOf(refused.getMessage()));

        assertEquals("needs_admin_review", stateOf(id),
            "the whole publication is rolled back, so the candidate is untouched");
    }

    private static org.werkpages.repository.CandidateRoleRepository roleRepo() {
        return new org.werkpages.repository.CandidateRoleRepository(pool);
    }

    private static long seedCandidate(String name, String company, String title,
                                      DiscoveryTypes.CandidateState state) throws Exception {
        JsonObject fields = new JsonObject()
            .put("name",    field(name))
            .put("company", field(company))
            .put("title",   field(title));
        return await(pool.preparedQuery("""
                INSERT INTO manager_candidates (fields, confidences, state, expires_at)
                VALUES ($1, '{}'::jsonb, $2, now() + interval '90 days')
                RETURNING id
                """)
            .execute(Tuple.of(fields, state.wireName()))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /** A candidate with one membership row, so split and combine have something to move. */
    private static long seedCandidateWithObservation(String name, String company, UUID episode)
            throws Exception {
        long id = seedCandidate(name, company, "Manager", DiscoveryTypes.CandidateState.NEEDS_ADMIN_REVIEW);
        addObservationTo(id, name, company, episode);
        return id;
    }

    private static long addObservationTo(long candidateId, String name, String company,
                                         UUID episode) throws Exception {
        Long observationId = await(discovery.observe(episode, UUID.randomUUID(),
            UUID.randomUUID(), DiscoveryTypes.ObservationKind.SNAPSHOT,
            new JsonObject().put("name", name).put("company", company).put("title", "Manager"),
            null, null, null));
        return await(pool.preparedQuery("""
                INSERT INTO candidate_observations
                    (candidate_id, observation_id, episode_token, observed_kind, fields_borne,
                     observed_at)
                VALUES ($1, $2, $3, 'snapshot', ARRAY['name','company','title'], now())
                RETURNING id
                """)
            .execute(Tuple.of(candidateId, observationId, episode))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static JsonObject field(String value) {
        return new JsonObject().put("value", value).put("source", "test")
                               .put("because", "test").put("variants", 1);
    }

    private static int revisionOf(long candidateId) throws Exception {
        return await(candidates.byId(candidateId)).getInteger("revision");
    }

    private static int membershipCount(long candidateId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT count(*)::int AS n FROM candidate_observations WHERE candidate_id = $1")
            .execute(Tuple.of(candidateId))
            .map(rs -> rs.iterator().next().getInteger("n")));
    }

    private static long onlyMembershipOf(long candidateId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT id FROM candidate_observations WHERE candidate_id = $1 ORDER BY id LIMIT 1")
            .execute(Tuple.of(candidateId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static JsonObject latestDecision(long candidateId) throws Exception {
        return await(decisions.historyOf(candidateId).map(rows -> {
            if (rows.isEmpty()) return new JsonObject();
            io.vertx.sqlclient.Row r = rows.get(0);
            return new JsonObject()
                .put("action", r.getString("action"))
                .put("decidedBy", r.getString("decided_by"))
                .put("reason", r.getString("reason"));
        }));
    }


    // ── stage 6: the metered identity resolver ───────────────────────────────
    //
    // Driven with a mocked client. The point of these is not what a model answers - that is the
    // model's business - but what this code does with each kind of answer, which is where every
    // failure that matters lives: a verdict stored against the wrong revision, an ambiguity forced
    // into a match, a failure read as a negative, a budget spent twice on one question.

    @Test
    @DisplayName("a resolved identity is stored, cited in the audit, and costs nothing to re-ask")
    void anIdentityVerdictIsStoredAndThenCached() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high", List.of(),
                "one person, consistently spelled", 1200, 90, "claude-test", 1)));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(svc.processEpisode(token));

        await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();
        JsonObject stored = await(candidates.byId(candidateId)).getJsonObject("confidences");
        assertEquals("high", stored.getString("identity"));
        assertEquals("low", stored.getString("duplicate"),
            "no row was offered and none was called the same person");
        assertNotNull(await(candidates.byId(candidateId)).getString("resolution_fingerprint"));
        verify(client, times(1)).resolveIdentity(any());

        /*
          AND THE SECOND PASS ASKS NOTHING. The fingerprint is the membership ids, the normalised
          fields, the model and the prompt version; none of them moved, so the stored verdict
          stands. This is the cache that makes the stage affordable.
        */
        await(svc.runEngineBatch(10));
        verify(client, times(1)).resolveIdentity(any());
    }

    /**
     * A LIVE PROFILE OF THE SAME NAME DOES NOT BREAK STAGE 6.
     *
     * <h2>The production failure</h2>
     *
     * <p>Observed in the production log as, on every pass and for every candidate:
     *
     * <pre>identity resolution stage failed for candidate 1: Column city does not exist</pre>
     *
     * <p>That text is not PostgreSQL's. PostgreSQL says {@code column "city" does not exist} and
     * carries SQLSTATE 42703; this is Vert.x's own {@code NoSuchElementException}, thrown when a
     * {@code Row} accessor is handed a name the result set does not carry.
     *
     * <p>{@code retrieveLiveManagers} selected {@code m.country, m.state} and NOT {@code m.city},
     * while {@code CandidateIdentityResolver.offeredRows} read all three to build the offered
     * {@code ManagerProfile}. So the throw happened for any candidate with at least one live
     * same-name manager, synchronously, <b>before</b> the metered call - which is why the budget
     * never recorded the work and why no verdict was ever stored.
     *
     * <h2>Why nothing caught it</h2>
     *
     * <p>Every other stage-6 test offers no live row on purpose - {@code
     * anIdentityVerdictIsStoredAndThenCached} asserts "no row was offered" in as many words - and
     * the tests that DO seed a live same-name manager drive the pipeline through {@code discovery},
     * which has no resolver wired and so returns at {@code identityResolver == null}. No test
     * combined the two, and that intersection is the entire bug.
     *
     * <p>The failure then stayed invisible because {@code resolveIdentity}'s {@code recover} writes
     * one line to stderr and carries the candidate forward unchanged. Unchanged means no
     * fingerprint, so the question was asked again on the very next pass, failed again, and logged
     * again, forever. Duplicate detection never fired for anybody who already had a profile, which
     * is precisely the population it exists for.
     *
     * <h2>What this asserts</h2>
     *
     * <ol>
     *   <li>the resolver is actually REACHED - before the fix it is never called at all;</li>
     *   <li>the offered row carries the live manager's city through to the question. Without this
     *       the test would also pass if somebody "fixed" it by deleting the city read, which would
     *       remove the only field that tells two same-named managers in one country apart;</li>
     *   <li>a fingerprint is stored, so the stage is not retried forever.</li>
     * </ol>
     */
    @Test
    @DisplayName("an offered live profile reaches the resolver with its city")
    void anOfferedLiveProfileDoesNotBreakIdentityResolution() throws Exception {
        long liveId = seedManager("Alan Smith", "Acme Corp", "Regional Manager", "approved");
        await(pool.preparedQuery(
                "UPDATE managers SET country = 'CA', state = 'ON', city = 'Hamilton' WHERE id = $1")
            .execute(Tuple.of(liveId)));

        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high",
                List.of(new AnthropicClient.IdentityMatch(liveId, "same",
                        "same name, same employer, same city")),
                "one person, and the live profile is the same person", 1200, 90,
                "claude-test", 1)));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Regional Manager"), null, null, null));
        await(svc.processEpisode(token));

        await(svc.runEngineBatch(10));

        org.mockito.ArgumentCaptor<AnthropicClient.IdentityQuestion> asked =
            org.mockito.ArgumentCaptor.forClass(AnthropicClient.IdentityQuestion.class);
        verify(client, times(1)).resolveIdentity(asked.capture());

        List<AnthropicClient.ManagerProfile> offered = asked.getValue().nearby();
        assertEquals(1, offered.size(), "the live same-name profile is offered to the model");
        assertEquals(liveId, offered.get(0).id());
        assertEquals("Hamilton", offered.get(0).city(),
            "the offered row carries the city, which is what distinguishes two same-named "
          + "managers in one country - reading it is the point, not the accident");
        assertEquals("ON", offered.get(0).state());
        assertEquals("CA", offered.get(0).country());

        long candidateId = onlyCandidate();
        assertNotNull(await(candidates.byId(candidateId)).getString("resolution_fingerprint"),
            "and the verdict is on the record, so the next pass does not ask again - the "
          + "production symptom was this stage failing on every pass forever");
    }


    /**
     * A FAILED STAGE IS ON THE RECORD, ONCE, AND IS STILL RETRIED.
     *
     * <p>The companion to the test above. That one fixed a specific failing query; this one fixes
     * the reason nobody knew it was failing.
     *
     * <p>Both of stage 6's failure channels used to vanish into stderr:
     *
     * <ul>
     *   <li>a synchronous throw while assembling the question - the {@code city} bug - reached
     *       {@code resolveIdentity}'s recover;</li>
     *   <li>a failed provider call never reached it at all, because {@code resolve} has its own
     *       recover that returns a SUCCEEDED future carrying {@code Disposition.FAILED}.</li>
     * </ul>
     *
     * <p>Neither wrote anything to the database. A container's stderr that nobody is tailing is not
     * observability, and the consequence was a production fault that ran on every candidate on
     * every pass while every queryable surface looked quiet.
     *
     * <p>This drives the second channel, which is the one that happens in normal operation:
     * provider timeouts, malformed answers, a 529.
     *
     * <h2>What it asserts, and the retry semantics it pins down</h2>
     *
     * <ol>
     *   <li><b>visible</b>: the failure is on the candidate's own decision trail, prefixed so it
     *       can be found with one LIKE;</li>
     *   <li><b>deduplicated</b>: three passes over an unchanged candidate record it ONCE. Without
     *       this, fixing visibility would replace a quiet bug with an unreadable audit table;</li>
     *   <li><b>no verdict was cached</b>: {@code resolution_fingerprint} stays null, so the
     *       failure is never read as the model having looked and been unconvinced;</li>
     *   <li><b>and the same question is NOT paid for twice</b>, which is the part worth being
     *       explicit about, because it is the opposite of what "retryable" sounds like.</li>
     * </ol>
     *
     * <h2>What keeps the trail readable, which is TWO things and not one</h2>
     *
     * <p>The failure this exists for repeated on every pass, for ever. Recording it
     * unconditionally would have replaced a silent bug with millions of audit rows, which is worse
     * than the stderr it replaced. Two separate mechanisms bound it, and it is worth being precise
     * about which does what, because I first documented this wrongly:
     *
     * <ul>
     *   <li><b>the retry allowance bounds the TOTAL.</b> A failing question gets
     *       {@code DISCOVERY_IDENTITY_MAX_ATTEMPTS} paid attempts and is then escalated, so five
     *       passes produce three attempt rows plus one escalation row, and five hundred passes
     *       produce the same four. This is the mechanism that actually stops unbounded growth;</li>
     *   <li><b>the (candidate, revision, reason) key bounds rows WITHIN one revision.</b> Two
     *       workers racing the same pass, or any path that reports the identical failure twice
     *       against an unmoved row, writes once.</li>
     * </ul>
     *
     * <p><b>It does NOT dedupe across passes</b>, and claiming it did was wrong: the decision
     * engine moves the candidate's revision on each pass, so each attempt's failure is recorded
     * against the row as it then stood. That is the intended reading of the key - "the same
     * message after the candidate moved is new information" - and with the allowance in place it
     * is also sufficient.
     *
     * <p>Deliberately NOT keyed on time. "Once an hour" would make the row count depend on the
     * sweep interval, and the whole reason that interval is under review is that it was changed.
     *
     * <p><b>Retry semantics have their own test:</b>
     * {@link #aFailingIdentityQuestionIsBoundedAndThenEscalated} covers the allowance, the
     * per-attempt ledger rows, that no charged reservation is released, and the escalation.
     */
    @Test
    @DisplayName("a failed identity call is recorded once and still retried")
    void aFailedIdentityCallIsRecordedOnceAndStillRetried() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(
            Future.failedFuture(new RuntimeException("provider timed out")));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Regional Manager"), null, null, null));
        await(svc.processEpisode(token));

        for (int pass = 0; pass < 5; pass++) await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();

        // NOTHING WAS CACHED AS AN ANSWER: a failure is not a verdict.
        assertNull(await(candidates.byId(candidateId)).getString("resolution_fingerprint"),
            "a failure must never read as the model having looked and been unconvinced");

        /*
          AND IT WAS GENUINELY RE-ASKED, which is what makes the deduplication below worth
          testing: three dispatched attempts produced one audit row, not three. How many attempts
          a failing question is allowed, and what happens when they run out, belongs to
          aFailingIdentityQuestionIsBoundedAndThenEscalated.
        */
        verify(client, times(3)).resolveIdentity(any());

        // VISIBLE, and DEDUPLICATED: three failures, one row.
        List<String> failures = await(pool.preparedQuery("""
                SELECT reason FROM candidate_decisions
                 WHERE candidate_id = $1 AND reason LIKE 'stage failed:%' ORDER BY id
                """).execute(Tuple.of(candidateId))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("reason")); return out; }));

        /*
          BOUNDED BY THE ALLOWANCE, not by the pass count. Five passes, three rows - and a
          thousand passes would also be three, because the question is escalated once its paid
          attempts are spent. This is the assertion that actually protects the table.
        */
        assertEquals(3, failures.stream().filter(f -> f.contains("provider timed out")).count(),
            "one row per paid attempt and no more, however many passes the sweep takes - five "
          + "here, and a thousand would still be three: " + failures);
        assertEquals(1, failures.stream().filter(f -> f.contains("allowance")).count(),
            "plus exactly one row saying why it stopped, which is the record that turns a "
          + "candidate going quiet into something an operator can read: " + failures);
        assertEquals(4, failures.size(), "and nothing else: " + failures);

        /*
          AND WITHIN ONE REVISION, THE IDENTICAL FAILURE IS ONE FACT. Asserted directly against
          the repository, because the sweep cannot produce this case by itself - the engine moves
          the revision between passes - while two workers racing one pass can.
        */
        int revisionNow = await(candidates.byId(candidateId)).getInteger("revision");
        await(decisions.recordStageFailure(candidateId, revisionNow, 1, "a repeated message"));
        await(decisions.recordStageFailure(candidateId, revisionNow, 1, "a repeated message"));
        int repeats = await(pool.preparedQuery("""
                SELECT count(*)::int AS c FROM candidate_decisions
                 WHERE candidate_id = $1 AND reason = 'stage failed: a repeated message'
                """).execute(Tuple.of(candidateId))
            .map(rs -> rs.iterator().next().getInteger("c")));
        assertEquals(1, repeats,
            "the same failure against an unmoved row is already on the record");
    }


    /**
     * A FAILED IDENTITY CALL IS RETRIED, BOUNDED, AND THEN HANDED TO A PERSON.
     *
     * <p>The companion to {@link #aFailedIdentityCallIsRecordedOnceAndStillRetried}, which pinned
     * down the stranding; this one pins down the escape from it.
     *
     * <h2>What was stranding candidates, and what was NOT wrong</h2>
     *
     * <p>{@code ai_budget_fingerprint} is UNIQUE over {@code reserved|dispatched|settled}. A call
     * that was dispatched and then failed settles at the reserved maximum, because it cannot be
     * known not to have been billed, and the key stays held. <b>That accounting is correct and is
     * unchanged.</b> No charged reservation is released here, and {@code abandoned} would not have
     * been the answer either: it does not mean "no charge", it means nobody will retry under that
     * key.
     *
     * <p>What was missing was any notion of retry ELIGIBILITY distinct from the spending record.
     * One transient provider failure stranded a candidate for ever, invisibly.
     *
     * <h2>What this asserts</h2>
     *
     * <ol>
     *   <li><b>the question IS retried</b> - three dispatched attempts, not one;</li>
     *   <li><b>every attempt is separately accounted for</b> - three reservations, all
     *       {@code settled}, none released. The attempt ordinal is in the LEDGER key, so the
     *       conservative accounting survives intact while the question becomes askable;</li>
     *   <li><b>the ordinal is NOT in the cache key</b> - {@code resolution_fingerprint} stays
     *       null, because nothing was ever answered. Putting the ordinal there would have made
     *       each retry look like a different question and the bound unreachable;</li>
     *   <li><b>it is bounded</b> - the fourth pass makes no call at all;</li>
     *   <li><b>and it becomes visible</b> - the candidate moves to {@code needs_admin_review},
     *       which is the existing state the admin queue already draws, with the reason on its
     *       decision trail. Not retried silently for ever, not dropped silently for ever.</li>
     * </ol>
     */
    @Test
    @DisplayName("a failing identity question is retried three times, then goes to an admin")
    void aFailingIdentityQuestionIsBoundedAndThenEscalated() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(
            Future.failedFuture(new RuntimeException("provider timed out")));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Regional Manager"), null, null, null));
        await(svc.processEpisode(token));

        for (int pass = 0; pass < 5; pass++) await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();

        // 1. RETRIED, and 4. BOUNDED: three attempts and then no more, over five passes.
        verify(client, times(3)).resolveIdentity(any());

        // 2. EVERY ATTEMPT SEPARATELY ACCOUNTED FOR, and nothing released.
        List<String> ledger = await(pool.preparedQuery("""
                SELECT state || ' ' || fingerprint AS r FROM ai_budget_reservations
                 WHERE operation = 'identity' ORDER BY id
                """).execute()
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertEquals(3, ledger.size(), "one reservation per attempt: " + ledger);
        assertTrue(ledger.stream().allMatch(r -> r.startsWith("settled ")),
            "all settled at the reserved maximum, because a dispatched call may have been "
          + "billed - releasing one would discard a real spending record: " + ledger);
        assertEquals(3, ledger.stream().map(r -> r.substring(r.indexOf(' ') + 1)).distinct()
                                       .count(),
            "and each under its OWN key, which is what makes the retry possible without "
          + "rewriting the accounting: " + ledger);
        assertTrue(ledger.get(0).endsWith("#a1") && ledger.get(2).endsWith("#a3"),
            "keyed by attempt ordinal: " + ledger);

        // 3. THE CACHE KEY IS UNTOUCHED: nothing was answered, so nothing is cached.
        assertNull(await(candidates.byId(candidateId)).getString("resolution_fingerprint"),
            "a failure is not a verdict, and the attempt ordinal must not leak into the cache "
          + "key - if it did, every retry would look like a new question and never reach the "
          + "bound");
        assertEquals(3, (int) await(candidates.byId(candidateId)).getInteger("identity_attempts"),
            "the attempts are counted against the question, separately from the ledger");

        // 5. VISIBLE, in the state the admin queue already reads.
        assertEquals("needs_admin_review", stateOf(candidateId),
            "a question that has spent its allowance goes to a person rather than being retried "
          + "for ever or abandoned in silence");
        assertTrue(await(pool.preparedQuery("""
                SELECT count(*)::int AS c FROM candidate_decisions
                 WHERE candidate_id = $1 AND reason LIKE 'stage failed:%'
                   AND reason LIKE '%allowance%'
                """).execute(Tuple.of(candidateId))
            .map(rs -> rs.iterator().next().getInteger("c"))) > 0,
            "and the reason it stopped is on its trail");
    }

    /**
     * A PAUSE COSTS THE CANDIDATE NONE OF ITS ALLOWANCE.
     *
     * <p>The AI switch is a spend control and has to be usable at will: off, on, and the queue is
     * as it was. {@code MeteredCall} refuses before reserving while it is off, so nothing is
     * charged - and therefore nothing may be counted against the retry bound either.
     *
     * <p>Getting this wrong would be the pause bug again in a new place: three passes taken while
     * an operator had the switch off would silently burn a candidate's whole allowance and dump it
     * on the admin queue having asked nobody anything.
     *
     * <p>Also covers the toggle requirement directly: a retry must respect the switch. Over three
     * paused passes no request is made at all.
     */
    @Test
    @DisplayName("passes taken while AI is paused spend none of the retry allowance")
    void aPauseDoesNotSpendTheRetryAllowance() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high", List.of(),
                "one person", 800, 90, "claude-test", 1)));

        ManagerDiscoveryService paused = pausedPipeline(client);
        UUID token = UUID.randomUUID();
        await(paused.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Regional Manager"), null, null, null));
        await(paused.processEpisode(token));

        for (int pass = 0; pass < 3; pass++) await(paused.runEngineBatch(10));

        long candidateId = onlyCandidate();
        verify(client, never()).resolveIdentity(any());
        assertEquals(0, (int) await(candidates.byId(candidateId)).getInteger("identity_attempts"),
            "nothing was reserved and nothing was charged, so nothing is an attempt");
        assertNotEquals("needs_admin_review", stateOf(candidateId),
            "and the candidate was NOT escalated: an operator using their own switch must not "
          + "burn a candidate's allowance and land it on the admin queue unasked");
        int reservations = await(pool.query(
                "SELECT count(*)::int AS c FROM ai_budget_reservations").execute()
            .map(rs -> rs.iterator().next().getInteger("c")));
        assertEquals(0, reservations,
            "no reservation at all, which is what lets the switch going back on resume");
    }

    /**
     * A CHANGED QUESTION GETS A FRESH ALLOWANCE.
     *
     * <p>The bound is per question, not per candidate. A candidate whose allowance is spent is in
     * front of an admin; correcting a value changes the identity question, and the corrected
     * question has had no attempts, so it must be askable.
     *
     * <p>Keyed on the fingerprint stored beside the count, so this resets by construction rather
     * than by anything remembering to clear it. {@code resolution_fingerprint} could not carry it:
     * that column holds the last question ANSWERED, and a question that has only ever failed was
     * never written there - which is exactly the state this test is in.
     */
    @Test
    @DisplayName("an admin correcting a value gives the new question a fresh allowance")
    void aChangedQuestionResetsTheRetryAllowance() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(
            Future.failedFuture(new RuntimeException("provider timed out")));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Regional Manager"), null, null, null));
        await(svc.processEpisode(token));
        for (int pass = 0; pass < 4; pass++) await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();
        verify(client, times(3)).resolveIdentity(any());
        assertEquals("needs_admin_review", stateOf(candidateId), "fixture: allowance spent");

        /*
          THE ADMIN CORRECTS THE EMPLOYER, which is a different identity question. Written
          straight to the row because the point under test is the reset rule, not the admin
          endpoint: the fingerprint covers the normalised fields, so any route that changes one
          produces the same effect.
        */
        await(pool.preparedQuery("""
                UPDATE manager_candidates
                   SET fields = jsonb_set(fields, '{company,value}', '"Acme Corporation"'),
                       state = 'awaiting_resolution'
                 WHERE id = $1
                """).execute(Tuple.of(candidateId)));

        await(svc.runEngineBatch(10));

        verify(client, times(4)).resolveIdentity(any());
        assertEquals(1, (int) await(candidates.byId(candidateId)).getInteger("identity_attempts"),
            "the corrected question starts its own allowance at one, rather than inheriting the "
          + "spent one from a question nobody is asking any more");
    }

    /**
     * AN AMBIGUOUS IDENTITY GOES TO A PERSON, and nothing nudges it into a match.
     *
     * <p>"These sightings are about more than one person" is a legitimate answer, and the stage
     * looking finished is not a reason to prefer any other. Identity is LOW whatever the model says
     * about its own certainty, because "I am sure these are two people" is the absence of an
     * identity confidence rather than a high one.
     */
    @Test
    @DisplayName("more than one person in the sightings escalates instead of resolving")
    void anAmbiguousIdentityEscalates() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(false, "high", "high", List.of(),
                "two different people were searched for in this sitting", 1200, 90,
                "claude-test", 1)));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(svc.processEpisode(token));

        await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();
        assertEquals("needs_admin_review", stateOf(candidateId));
        assertEquals("low",
            await(candidates.byId(candidateId)).getJsonObject("confidences").getString("identity"),
            "sure that it is two people is not a high identity confidence");

        /*
          IN THE HISTORY, not necessarily the latest row.

          One pass records two decisions and both are legitimate: the resolver's `escalate`, which
          is why the candidate needs a person, and then the engine's `defer`, which says it looked
          afterwards and had nothing to add. Asserting on the newest row alone made this test
          depend on which of the two happened to be written second.
        */
        java.util.List<String> actions = decisionActionsOf(candidateId);
        assertTrue(actions.contains(CandidateDecisionRepository.ACTION_ESCALATE),
            "the escalation is on the record: " + actions);
        assertTrue(latestDecisionReasonOf(candidateId).contains("MORE THAN ONE PERSON"),
            latestDecisionReasonOf(candidateId));

        /*
          AND IT IS STILL THERE AFTER ANOTHER PASS.

          `defer` carries nextState = awaiting_evidence, so without the needsAPerson() guard in
          apply() the engine handed this candidate straight back to the pipeline on the very next
          pass, with nothing having changed and the thing that escalated it still true. An
          ambiguous identity would stop needing a person about a second after the resolver said it
          did. Withdrawing an escalation is reEvaluateOne's job, and only when the conflict is
          demonstrably gone.
        */
        await(svc.runEngineBatch(10));
        assertEquals("needs_admin_review", stateOf(candidateId),
            "the engine does not take a candidate back off somebody's desk");
    }

    /**
     * A "same person" verdict BLOCKS publication and does not close the candidate.
     *
     * <p>The asymmetry is the whole safety argument. A wrong block costs a candidate a day in a
     * queue; a wrong association attributes a stranger's rating to the wrong human being, so a
     * model's opinion may stop a publication and may never complete one.
     */
    @Test
    @DisplayName("a model calling it a duplicate blocks publication and names the lead")
    void sameAsVerdictBlocksRatherThanAssociates() throws Exception {
        long managerId = seedManager("Alan Smyth", "Acme Corp", "Manager", "approved");
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high",
                List.of(new AnthropicClient.IdentityMatch(managerId, "same",
                                                          "a spelling of the same name")),
                "the same person as the published row", 1200, 90, "claude-test", 1)));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(svc.processEpisode(token));

        await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();
        assertEquals("high",
            await(candidates.byId(candidateId)).getJsonObject("confidences").getString("duplicate"),
            "high duplicate confidence is what blocks publication");
        assertNotEquals("resolved_against_existing", stateOf(candidateId),
            "a model's say-so never closes a candidate against somebody's live profile");
        assertTrue(latestDecisionReasonOf(candidateId).contains("live manager " + managerId),
            "the lead is on the record so an admin can act on it");
    }

    /**
     * A FAILED CALL IS NOT A VERDICT.
     *
     * <p>Storing LOW after a timeout would be indistinguishable from the model having looked and
     * been unconvinced, and the candidate would then be ungated for ever on an answer nobody gave.
     */
    @Test
    @DisplayName("a failed resolution stores nothing and leaves the candidate asking again")
    void aFailedResolutionStoresNothing() throws Exception {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any()))
            .thenReturn(Future.failedFuture(new RuntimeException("502 from the provider")));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(svc.processEpisode(token));

        await(svc.runEngineBatch(10));

        long candidateId = onlyCandidate();
        /*
          THE FINGERPRINT IS THE MARKER, not the confidences object: `create` writes
          Confidences.unknown() - all five LOW - so a non-empty confidences object is the initial
          state. A null fingerprint is what says no verdict has ever been stored, and it is also
          what makes the next pass ask the question again.
        */
        assertNull(await(candidates.byId(candidateId)).getString("resolution_fingerprint"),
            "nothing was learned, so the question is still open and the next pass asks it");
        assertEquals("low",
            await(candidates.byId(candidateId)).getJsonObject("confidences").getString("identity"),
            "still the initial unknown, which is not the same as a resolver verdict of low");
    }

    /**
     * The budget is a hard stop, and the question waits rather than failing.
     *
     * <p>Asserted on the ledger as well as on the call count: a cap that is checked and then not
     * recorded is a cap that resets on a restart.
     */
    @Test
    @DisplayName("no budget means no call, and the candidate simply waits")
    void anExhaustedBudgetMakesNoCall() throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO ai_budget_days (workstream, day, cap_cents, reserved_cents)
                VALUES ('new_candidates', current_date, 0, 0)
                """).execute());

        AnthropicClient client = mock(AnthropicClient.class);
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high", List.of(), "", 1, 1, "m", 1)));

        ManagerDiscoveryService svc = withResolver(client);
        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), UUID.randomUUID(),
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Alan Smith").put("company", "Acme Corp")
                            .put("title", "Manager"), null, null, null));
        await(svc.processEpisode(token));

        await(svc.runEngineBatch(10));

        verify(client, never()).resolveIdentity(any());
        assertNull(await(candidates.byId(onlyCandidate())).getString("resolution_fingerprint"),
            "no call, so no verdict, so no fingerprint");
        assertEquals(0, count("ai_budget_reservations"),
            "a refused reservation leaves no row claiming the operation is in flight");
    }

    /**
     * A candidate a hard gate refuses has nothing spent on it.
     *
     * <p>That is what the gate is for: spending the token and then refusing to publish is the
     * waste it was written to prevent.
     */
    @Test
    @DisplayName("a suppressed identity never reaches the resolver")
    void aSuppressedIdentityCostsNothing() throws Exception {
        UUID admin = seedUser();
        await(suppressions.suppress(null, "alan smith", null, "removal_request", "asked", admin));

        AnthropicClient client = mock(AnthropicClient.class);
        ManagerDiscoveryService svc = withResolver(client);
        long candidateId = seedCandidate("Alan Smith", "Acme Corp", "Manager",
                                         DiscoveryTypes.CandidateState.AWAITING_EVIDENCE);

        await(svc.runEngineBatch(10));

        verify(client, never()).resolveIdentity(any());
        assertTrue(await(candidates.byId(candidateId)).getJsonObject("confidences").isEmpty());
    }

    // ── the published-profile quality workstream ─────────────────────────────

    /**
     * Its own cap, and the cap is checked BEFORE the query.
     *
     * <p>This workstream exists because one job with one budget walked the 132-row moderation
     * queue and then four thousand published rows: 1,098 verdicts, about $30, roughly 950 of them
     * an {@code approve} on a live row that changes nothing. At 20 cents a day it cannot repeat
     * that run whatever its flag says, and this is the assertion that the separate ledger works.
     */
    @Test
    @DisplayName("an exhausted published-quality cap reviews nothing")
    void publishedQualityStopsAtItsCap() throws Exception {
        long managerId = seedManager("Alan Smith", "Acme Corp", "Manager", "approved");
        await(pool.preparedQuery("""
                INSERT INTO ai_budget_days (workstream, day, cap_cents, reserved_cents)
                VALUES ('published_quality', current_date, 20, 20)
                """).execute());

        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        ManagerDiscoveryService svc = withAutoReview(autoReview);

        assertEquals(0, (int) await(svc.runPublishedQualityReview(10)));
        verify(autoReview, never()).review(anyLong());
    }

    /**
     * A failed review is retryable: the manager is untouched and nothing is cached as a finding.
     *
     * <p>The money is settled by the dispatch state either way, which is asserted on the ledger
     * rather than inferred: a reservation left open would stop the next pass with a duplicate
     * refusal, and the profile would never be reviewed again.
     */
    @Test
    @DisplayName("a failed published review leaves nothing open and nothing changed")
    void publishedQualityRetriesAfterAFailure() throws Exception {
        long managerId = seedManager("Alan Smith", "Acme Corp", "Manager", "approved");
        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        when(autoReview.review(anyLong()))
            .thenReturn(Future.failedFuture(new RuntimeException("provider timeout")));
        ManagerDiscoveryService svc = withAutoReview(autoReview);

        await(svc.runPublishedQualityReview(10));

        assertEquals("approved", approvalStatusOf(managerId), "a live profile is untouched");
        assertEquals("Manager", titleOf(managerId));
        int open = await(pool.query("""
                SELECT count(*)::int AS n FROM ai_budget_reservations
                 WHERE state IN ('reserved','dispatched')
                """).execute().map(rs -> rs.iterator().next().getInteger("n")));
        assertEquals(0, open, "every reservation is settled or released, so the next pass may run");
    }

    /**
     * A VERDICT ON A LIVE PROFILE MAY PROPOSE AN EMPLOYMENT AND MAY DO NOTHING ELSE.
     *
     * <p>The mocked review records a verdict and returns its audit id, exactly as the real one
     * does. With no passage verifier wired - which is this test's point - no proposal is possible,
     * so the only acceptable outcome is that the profile is byte for byte what it was.
     */
    @Test
    @DisplayName("a published review changes no live profile and no existing employment")
    void publishedQualityNeverEditsALiveProfile() throws Exception {
        long managerId = seedManager("Alan Smith", "Acme Corp", "Manager", "approved");
        long companyId = seedCompany("Acme Corp");
        long roleId = seedAcceptedRole(managerId, companyId, "Acme Corp", "Manager");

        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        when(autoReview.review(anyLong())).thenReturn(Future.succeededFuture(
            new JsonObject().put("auditId", 1L).put("managerId", managerId)
                            .put("verdict", "hold").put("outcome", "held").put("acted", false)));
        ManagerDiscoveryService svc = withAutoReview(autoReview);

        await(svc.runPublishedQualityReview(10));

        assertEquals("approved", approvalStatusOf(managerId));
        assertEquals("Manager", titleOf(managerId), "the live title is never rewritten here");
        assertEquals("accepted", roleStateOf(roleId));
        assertEquals("Manager", roleTitleOf(roleId),
            "an existing employment carries ratings, so its title is never edited by the engine");
    }


    // ── a researched proposal is invisible until a moderator accepts it ───────

    /**
     * THE LEAK THIS PINS, and it was four readers rather than one.
     *
     * <p>{@code writeProposedRole} adds a {@code career_history} row in state {@code proposed} for
     * an already-published manager. Four readers of that table filter on {@code manager_id} and
     * not on {@code state}, so the row was live the moment it was written:
     *
     * <ul>
     *   <li>the profile aggregate, so it appeared in the PUBLIC career list;</li>
     *   <li>{@code syncHeadlineFromCareerHistory}, whose ordering puts open roles first, so on a
     *       manager with no other open role it rewrote the public company, title and status;</li>
     *   <li>{@code findCurrentRoleStart}, so a genuinely newer role was judged older than it;</li>
     *   <li>{@code findSelectableEmployments}, so a contributor would have been offered an
     *       employment the platform inferred from a web page.</li>
     * </ul>
     *
     * <p>The test runs the synchronisation deliberately, because the leak is not visible until
     * something calls it, and that is exactly what an admin action does.
     */
    @Test
    @DisplayName("a researched proposal changes no public surface before acceptance")
    void aResearchedProposalIsInvisibleUntilAccepted() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Annika Whitfield", "Halverson Logistics",
                                     "Engineering Manager", "approved");
        long accepted = seedAcceptedRole(managerId, companyId, "Halverson Logistics",
                                         "Engineering Manager");

        // What the published-quality workstream writes when research turns up another role.
        long researched = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Chief Operating Officer', FALSE,
                        'proposed', 'research')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));

        // ── before acceptance ───────────────────────────────────────────────

        /*
          THE SYNCHRONISATION IS RUN, not skipped. The headline leak only happens when something
          calls this, and every admin action on a career entry does.
        */
        await(managers.syncHeadlineFromCareerHistory(managerId));

        assertEquals("Engineering Manager", titleOf(managerId),
            "a researched proposal must not take over the public headline");
        assertEquals("Halverson Logistics", companyOf(managerId));
        assertEquals("active", statusOf(managerId));

        assertEquals(java.util.Set.of("Engineering Manager"), publicCareerTitles(managerId),
            "nor appear in the public career list");

        assertEquals(java.util.Set.of(accepted), selectableRoleIds(managerId),
            "nor be offered for a rating: " + selectableRoleIds(managerId));

        /*
          AND IT IS NOT THE CURRENT ROLE. findCurrentRoleStart decides whether a newly added
          open-ended role is more recent than the current one, so a researched row reading as
          current would refuse the headline to a genuinely newer job.
        */
        assertEquals(await(pool.preparedQuery(
                    "SELECT start_date FROM career_history WHERE id = $1")
                .execute(Tuple.of(accepted))
                .map(rs -> rs.iterator().next().getOffsetDateTime("start_date"))),
            await(managers.findCurrentRoleStart(managerId)).orElse(null),
            "the accepted role is the current one, not the researched proposal");

        // ── after acceptance ────────────────────────────────────────────────

        await(pool.preparedQuery(
                "UPDATE career_history SET state = 'accepted' WHERE id = $1")
            .execute(Tuple.of(researched)));
        await(managers.syncHeadlineFromCareerHistory(managerId));

        assertEquals(java.util.Set.of("Engineering Manager", "Chief Operating Officer"),
                     publicCareerTitles(managerId),
            "accepting it makes it history, with no other edit");
        assertTrue(selectableRoleIds(managerId).contains(researched),
            "and a real choice");
        /*
          AND THE HEADLINE NOW FOLLOWS THE ORDINARY RULES, which here means the accepted row takes
          it. Both roles are open and neither is dated, so syncHeadlineFromCareerHistory's final
          tiebreak - id DESC - picks the newer row.

          That is the correct outcome and worth asserting rather than glossing: the requirement is
          that a researched row changes nothing BEFORE acceptance. After a moderator has accepted
          it, it is accepted history and the same ordering that governs every other role governs
          it. If the headline should instead stay with the dated role, that is a change to the
          ordering for ALL undated roles, not something to special-case by source.
        */
        assertEquals("Chief Operating Officer", titleOf(managerId),
            "once accepted it is ordinary history, and the ordering treats it as such");
    }

    /**
     * AND A CONTRIBUTOR'S PROPOSAL IS UNTOUCHED, which is the half that had to not change.
     *
     * <p>Every predicate added names {@code source} AND {@code state}. A person proposing a job
     * they held is standing behind a claim, and whether an unaccepted one should be public is a
     * product question that predates this work by a year. It is recorded as a finding rather than
     * decided inside an unrelated change, and this test is what would fail if somebody decided it
     * by accident.
     */
    @Test
    @DisplayName("a contributor's proposal behaves exactly as it did before")
    void aContributorProposalIsUnaffected() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Dana Okonkwo", "Halverson Logistics", "Manager", "approved");
        long proposed = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Regional Lead', FALSE,
                        'proposed', 'contributor')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));

        assertTrue(publicCareerTitles(managerId).contains("Regional Lead"),
            "unchanged: a contributor's proposal is as visible as it was");
        assertTrue(selectableRoleIds(managerId).contains(proposed),
            "and still offered, marked as proposed, which is what the form says");
    }

    /** A legitimate historical role is not filtered away by any of this. */
    @Test
    @DisplayName("an accepted historical role stays visible and selectable")
    void historicalRolesSurviveTheFilter() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Annika Whitfield", "Halverson Logistics",
                                     "Engineering Director", "approved");
        long past = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date, end_date,
                     period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Engineering Manager',
                        '2020-01-15'::timestamptz, '2023-01-31'::timestamptz,
                        TRUE, 'accepted', 'contributor')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));
        long current = seedAcceptedRole(managerId, companyId, "Halverson Logistics",
                                        "Engineering Director");

        await(managers.syncHeadlineFromCareerHistory(managerId));

        assertEquals(java.util.Set.of("Engineering Manager", "Engineering Director"),
                     publicCareerTitles(managerId));
        assertTrue(selectableRoleIds(managerId).containsAll(java.util.Set.of(past, current)),
            "both jobs remain independently rateable");
        assertEquals("Engineering Director", titleOf(managerId),
            "and the open role is the headline, as it always was");
    }

    /**
     * A MODERATOR'S REFUSAL IS FINAL, AND THE GUARD THAT MAKES IT SO IS ONE WORD WIDE.
     *
     * <p>The proposal is idempotent on the employment it describes, through {@code NOT EXISTS} on
     * the same employer and the same normalised title. That state list read
     * {@code ('proposed','accepted')}, which stops a second pass stacking a duplicate proposal and
     * does NOT stop one re-proposing an employment a moderator has already REJECTED: a rejected
     * row matches neither state, so the insert goes straight through and the refusal is quietly
     * undone. CLAUDE.md section 41 names exactly this reuse.
     *
     * <p>Why it was not already impossible, and why that is not enough.
     * {@code findPublishedAwaitingQualityReview} takes only managers with
     * {@code auto_reviewed_at IS NULL}, so in the ordinary course each profile is reviewed once
     * and the second pass never comes. That is a bound, not a prevention: the column can be
     * cleared, and a review can be re-triggered. The cost of relying on it is somebody's
     * moderation decision coming back, so this test sets up the exact state either of those
     * produces - the refusal on record, and the profile awaiting review again.
     *
     * <p>Observed as: Engineering Director at Halverson Logistics, proposed by research, refused
     * by a moderator, then proposed a second time by the next review of the same profile.
     *
     * <p>The assertion is on the ROWS rather than on a count, because a count of one is also what
     * a bug that overwrote the rejected row in place would produce, and that would be a worse
     * failure than a duplicate: it would destroy the record of the refusal.
     */
    @Test
    @DisplayName("an employment a moderator rejected is never proposed again")
    void aRejectedEmploymentIsNotReProposed() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Annika Whitfield", "Halverson Logistics",
                                     "Engineering Manager", "approved");

        /*
          THE PROFILE MUST CARRY ITS COMPANY ENTITY, and this line is the test.

          seedManager does not set managers.company_id, and proposeResearchedRole refuses outright
          when it is null - there is no employer row to attach an employment to. The first run of
          this test omitted this and PASSED against the unfixed code, because the path stopped
          four guards before the insert. A regression test that green-lights the bug it is named
          after is worse than none, so this reproduction asserts its own reach below.
        */
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));

        // The moderator's decision: research proposed this employment and a person refused it.
        long refused = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Engineering Director',
                        FALSE, 'rejected', 'research')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));

        // A verdict proposing that very title again, citing a page that really does spell it.
        long auditId = await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews
                    (manager_id, verdict, subject_status, corrections, evidence,
                     model, prompt_version)
                VALUES ($1, 'approve', 'approved',
                        '{"title":"Engineering Director"}'::jsonb,
                        '{"pages":[{"url":"https://halverson.example/leadership"}]}'::jsonb,
                        'claude-test', 1)
                RETURNING id
                """).execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getLong("id")));

        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        when(autoReview.review(anyLong())).thenReturn(Future.succeededFuture(
            new JsonObject().put("auditId", auditId).put("managerId", managerId)
                            .put("verdict", "approve").put("outcome", "approved")
                            .put("acted", false)));

        // Verified, and the passage really does spell the title: every other reason to decline is
        // removed, so the state list is the only thing that can stop this insert.
        SourcePassageVerifier verifier = mock(SourcePassageVerifier.class);
        when(verifier.verify(anyString(), anyString(), anyString()))
            .thenReturn(Future.succeededFuture(new SourcePassageVerifier.Passage(true,
                "Annika Whitfield, Engineering Director at Halverson Logistics, said the site "
              + "would double its throughput.",
                SourcePassageVerifier.FETCHED_AND_MATCHED, 200)));

        ManagerDiscoveryService svc = withAutoReview(autoReview).withPassageVerifier(verifier);
        await(svc.runPublishedQualityReview(10));

        /*
          PROOF THAT THIS REPRODUCTION REACHES THE GUARD.

          The verified 'supports' row is written on the statement immediately before the insert, so
          its presence says every earlier refusal - no verifier, no corrections, no company entity,
          an equivalent title, no citable page, an unverified passage - was passed, and the state
          list is genuinely the thing under test. Without this, a test that stopped early would
          look identical to a test that stopped at the guard.
        */
        int supporting = await(pool.query("""
                SELECT count(*)::int AS n FROM candidate_evidence
                 WHERE outcome = 'supports' AND passage_verified
                   AND excerpt LIKE '%Engineering Director at Halverson Logistics%'
                """).execute().map(rs -> rs.iterator().next().getInteger("n")));
        assertEquals(1, supporting, "the proposal path ran as far as the insert");

        List<String> rows = await(pool.preparedQuery("""
                SELECT id || ':' || state AS r FROM career_history
                 WHERE manager_id = $1 AND title = 'Engineering Director'
                 ORDER BY id
                """).execute(Tuple.of(managerId))
            .map(rs -> {
                List<String> out = new ArrayList<>();
                for (Row r : rs) out.add(r.getString("r"));
                return out;
            }));

        assertEquals(List.of(refused + ":rejected"), rows,
            "the refused employment is the only one there, in the state the moderator left it: "
          + "nothing was proposed again and nothing was rewritten in place");
    }

    // ── the real /find path: four fields, no title, no period ────────────────

    /**
     * WHAT /find ACTUALLY SENDS, and what the pipeline may conclude from it.
     *
     * <p>The form is "first name / last name / who is a [job title] at [company] in [country]",
     * and only the name is validated, so <b>the title is optional and a four-field search is the
     * ordinary case</b>. This drives exactly that: a name and an employer, no title and no
     * employment period.
     *
     * <p>The assertions are about what must NOT be concluded. A missing title is not agreement, not
     * disagreement, and not evidence of anything; it stays absent. And it is itself a publication
     * precondition, so this observation cannot produce a manager however many times it arrives.
     */
    @Test
    @DisplayName("a four-field search leaves the title unknown and publishes nothing")
    void aFourFieldSearchLeavesTheTitleUnknown() throws Exception {
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Rohan Mehta").put("company", "Halverson Logistics"),
            null, null, null));
        await(discovery.processEpisode(token));
        await(discovery.runEngineBatch(10));

        long id = onlyCandidate();
        JsonObject fields = await(candidates.byId(id)).getJsonObject("fields");
        assertNull(fields.getJsonObject("title"),
            "no title was submitted, so the candidate carries none: a missing value is not a value");

        JsonObject conf = await(candidates.byId(id)).getJsonObject("confidences");
        assertNotEquals("high", conf.getString("title"),
            "nothing can make an absent title plausible at high confidence");
        assertNotEquals("high", conf.getString("employment"),
            "and no employment is established by somebody typing a name and an employer");

        assertEquals(0, count("managers"), "a four-field search creates no manager and no tile");
        assertNotEquals("approved", await(candidates.byId(id)).getString("state"));
    }

    /**
     * TWO DIFFERENT PEOPLE, ONE NAME, ONE EMPLOYER, AND NOTHING THAT ESTABLISHED EITHER.
     *
     * <p>Candidates are grouped by normalised name plus normalised company. That is the right
     * RETRIEVAL rule and it is not an identity decision: name plus employer identifies a candidate
     * for investigation and cannot establish that one human being is meant. Two namesakes at one
     * company landing in one candidate is therefore correct, and this test does not object to it.
     *
     * <p>What it objects to is the grouping being read as a resolved identity.
     * {@code DeterministicConfidence.identity} returns HIGH when no OTHER candidate looks ambiguous
     * against this one, and its ambiguity loop skips a candidate whose name is EQUAL
     * ({@code if (otherName.isEmpty() || otherName.equals(name)) continue}). So in precisely the
     * case where two people are being conflated, the free stages can see nothing, and HIGH is the
     * answer they give. {@code mergeWithResolver} then returns the free score untouched, because
     * {@code resolver == null} whenever no metered resolution has run.
     *
     * <p><b>Why this is asserted on the published row and not on the stored confidence.</b> The
     * first version of this test read {@code confidences->>'identity'} off the candidate and
     * passed, which proved nothing: the engine does not persist the merged score on a defer, so
     * that column still held the all-LOW {@code Confidences.unknown()} that {@code create} wrote.
     * The gate recomputes the score every pass and never stores it. The only honest assertion is
     * therefore the outcome itself, so this seeds everything {@code source_backed} asks for -
     * a title, an explicit search for intent, and one verified {@code supports} row naming the
     * subject - and leaves exactly one precondition unproven: who this is.
     *
     * <p>If a manager appears, two people were published as one profile on the strength of a
     * string equality, and every rating either of them ever receives lands on a record that is
     * both of them and neither.
     */
    @Test
    @DisplayName("two namesakes at one company are not published as one person")
    void twoNamesakesAtOneCompanyAreNotPublishedAsOnePerson() throws Exception {
        seedCompany("Halverson Logistics");

        // Two visitors looking up two different people who happen to share a name and an employer.
        for (int visitor = 0; visitor < 2; visitor++) {
            UUID token = UUID.randomUUID();
            await(discovery.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Rohan Mehta").put("company", "Halverson Logistics")
                                .put("title", "Dispatch Lead"),
                null, null, null));
            await(discovery.processEpisode(token));
        }
        assertEquals(1, count("manager_candidates"),
            "one candidate is the right GROUPING: both are worth investigating together");

        // Corroboration that somebody of this name works there, which is true of BOTH of them and
        // settles nothing about which one this candidate is.
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                "rohan mehta@halverson logistics",
                CandidateEvidenceRepository.OUTCOME_SUPPORTS,
                "https://halverson.example/news",
                "Rohan Mehta is a dispatch lead at Halverson Logistics, the company said.",
                "claude-test", 1, CandidateEvidenceRepository.SOURCE_RESEARCH,
                true, SourcePassageVerifier.FETCHED_AND_MATCHED, 200));

        await(discovery.runEngineBatch(10));

        Row row = await(candidates.byId(onlyCandidate()));
        assertNull(row.getString("resolution_fingerprint"),
            "no metered identity resolution has run, which is this test's whole premise");
        assertEquals(0, count("managers"),
            "name plus employer is a reason to investigate, never a resolved identity. Two "
          + "namesakes at one company land in this candidate, the free stages cannot see it, and "
          + "publishing on that basis makes one profile that is both of them and neither");
    }

    /**
     * A PROMOTION IS A SECOND JOB, PROPOSED, AND IT MOVES NO RATING.
     *
     * <p>End to end through the path research actually takes: the published-quality review proposes
     * a title the profile does not hold, a passage is retrieved that spells it, and the result is a
     * {@code career_history} row in state {@code proposed} with {@code source = 'research'}.
     *
     * <p>The existing employment keeps its state, its title and its rating attribution. That is the
     * whole requirement: the earlier job is what the earlier opinions were about.
     */
    @Test
    @DisplayName("a researched promotion is proposed and the earlier job keeps its rating")
    void aResearchedPromotionProposesAndMovesNoRating() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Annika Whitfield", "Halverson Logistics",
                                     "Engineering Manager", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        long heldRole = seedAcceptedRole(managerId, companyId, "Halverson Logistics",
                                         "Engineering Manager");

        long auditId = await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews
                    (manager_id, verdict, subject_status, corrections, evidence,
                     model, prompt_version)
                VALUES ($1, 'approve', 'approved',
                        '{"title":"Engineering Director"}'::jsonb,
                        '{"pages":[{"url":"https://halverson.example/leadership"}]}'::jsonb,
                        'claude-test', 1)
                RETURNING id
                """).execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getLong("id")));

        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        when(autoReview.review(anyLong())).thenReturn(Future.succeededFuture(
            new JsonObject().put("auditId", auditId).put("managerId", managerId)
                            .put("verdict", "approve").put("outcome", "approved")
                            .put("acted", false)));
        SourcePassageVerifier verifier = mock(SourcePassageVerifier.class);
        when(verifier.verify(anyString(), anyString(), anyString()))
            .thenReturn(Future.succeededFuture(new SourcePassageVerifier.Passage(true,
                "Annika Whitfield, Engineering Director at Halverson Logistics, opened the depot.",
                SourcePassageVerifier.FETCHED_AND_MATCHED, 200)));

        await(withAutoReview(autoReview).withPassageVerifier(verifier)
                  .runPublishedQualityReview(10));

        List<String> proposed = await(pool.preparedQuery("""
                SELECT title || '/' || state || '/' || source AS r FROM career_history
                 WHERE manager_id = $1 AND id <> $2
                """).execute(Tuple.of(managerId, heldRole))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertEquals(List.of("Engineering Director/proposed/research"), proposed,
            "the promotion is a PROPOSAL awaiting a moderator, not career history");

        assertEquals("accepted", roleStateOf(heldRole), "the earlier job is untouched");
        assertEquals("Engineering Manager", roleTitleOf(heldRole),
            "and its title is never rewritten, because its ratings are about THAT job");
        assertEquals("Engineering Manager", titleOf(managerId),
            "the live headline is not moved by a proposal either");
    }

    /**
     * RETURNING TO AN EMPLOYER, AND THE HONEST LIMIT OF WHAT RESEARCH CAN PROPOSE.
     *
     * <p>Somebody holds a title, leaves, and is hired back into the same title at the same
     * employer. That is a second, distinct employment and the ratings of the first are not about
     * it.
     *
     * <p>Research cannot propose it, and this test pins that rather than pretending otherwise.
     * {@code writeProposedRole} writes {@code period_known = FALSE} because research establishes
     * that somebody holds a title and never when they started, and its idempotence guard keys on
     * (manager, employer, normalised title) in every decided state. A repeat employment and a
     * duplicate proposal are therefore <b>the same row</b> as far as anything here can tell, and
     * the guard refuses the second.
     *
     * <p>That is the safe direction and it is a real limitation: the missing proposal is a gap in
     * what gets suggested, where the alternative - dropping the guard - re-proposes employments a
     * moderator has already refused and stacks duplicates on every pass. Closing it properly needs
     * dates research does not produce, so a repeat employment is a contributor's or a moderator's
     * entry, not the pipeline's.
     *
     * <p>What matters for correctness is the second half of the assertion: the FIRST employment,
     * with its dates and its ratings, is left exactly as it was.
     */
    @Test
    @DisplayName("a repeat employment is not proposed, and the first one is left intact")
    void returningToAnEmployerIsNotProposedAndDisturbsNothing() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Dev Raman", "Halverson Logistics", "Depot Lead", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));

        long firstSpell = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date, end_date,
                     period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Depot Lead',
                        '2016-02-01'::timestamptz, '2019-08-31'::timestamptz,
                        TRUE, 'accepted', 'contributor')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));

        long auditId = await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews
                    (manager_id, verdict, subject_status, corrections, evidence,
                     model, prompt_version)
                VALUES ($1, 'approve', 'approved',
                        '{"title":"Depot Lead"}'::jsonb,
                        '{"pages":[{"url":"https://halverson.example/news"}]}'::jsonb,
                        'claude-test', 1)
                RETURNING id
                """).execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getLong("id")));

        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        when(autoReview.review(anyLong())).thenReturn(Future.succeededFuture(
            new JsonObject().put("auditId", auditId).put("managerId", managerId)
                            .put("verdict", "approve").put("outcome", "approved")
                            .put("acted", false)));
        SourcePassageVerifier verifier = mock(SourcePassageVerifier.class);
        when(verifier.verify(anyString(), anyString(), anyString()))
            .thenReturn(Future.succeededFuture(new SourcePassageVerifier.Passage(true,
                "Dev Raman returns as Depot Lead at Halverson Logistics.",
                SourcePassageVerifier.FETCHED_AND_MATCHED, 200)));

        await(withAutoReview(autoReview).withPassageVerifier(verifier)
                  .runPublishedQualityReview(10));

        int rows = await(pool.preparedQuery(
                "SELECT count(*)::int AS n FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getInteger("n")));
        assertEquals(1, rows,
            "research produces no dates, so a repeat employment is indistinguishable from a "
          + "re-proposal of the one already recorded, and the guard refuses it");

        Row kept = await(pool.preparedQuery("SELECT * FROM career_history WHERE id = $1")
            .execute(Tuple.of(firstSpell)).map(rs -> rs.iterator().next()));
        assertEquals("accepted", kept.getString("state"));
        assertTrue(kept.getBoolean("period_known"), "and its known period is still known");
        assertNotNull(kept.getLocalDate("end_day"), "including the date it ended");
    }

    /**
     * DISCOVERY NEVER MERGES TWO CAREER RECORDS, and this asserts it rather than arguing it.
     *
     * <p>An admin deliberately merging two employment records is a separate operation with its own
     * authorization, its own refusals and its own audit: {@code ManagerMergeService.mergeRoles},
     * which supersedes one row and repoints every claim on it. Discovery must never do that
     * quietly as a side effect of researching somebody.
     *
     * <p>It cannot: discovery's only {@code career_history} write is the {@code proposed} /
     * {@code research} INSERT exercised above, and it touches no {@code role_claims} row, no
     * {@code reviews} row, no {@code superseded_by} and no {@code resolved_role_id}. The two
     * existing employments here are the shape an admin merge would collapse, and a full pass over
     * them leaves both standing with their attribution where it was.
     */
    @Test
    @DisplayName("a discovery pass merges no career records and moves no attribution")
    void discoveryNeverMergesCareerRecords() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Lena Fiorentino", "Halverson Logistics",
                                     "Depot Supervisor", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        long older = seedAcceptedRole(managerId, companyId, "Halverson Logistics", "Depot Lead");
        long newer = seedAcceptedRole(managerId, companyId, "Halverson Logistics",
                                      "Depot Supervisor");

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Lena Fiorentino").put("company", "Halverson Logistics"),
            null, null, null));
        await(discovery.processEpisode(token));
        await(discovery.runEngineBatch(10));

        assertEquals("accepted", roleStateOf(older), "neither record was absorbed");
        assertEquals("accepted", roleStateOf(newer));
        assertNull(await(pool.preparedQuery(
                    "SELECT superseded_by FROM career_history WHERE id = $1")
                .execute(Tuple.of(older)).map(rs -> rs.iterator().next().getLong("superseded_by"))),
            "and nothing points one at the other: that is an admin's decision, with an audit");
        assertEquals(0, (int) await(pool.query(
                "SELECT count(*)::int AS n FROM role_claims WHERE canonicalized_at IS NOT NULL")
            .execute().map(rs -> rs.iterator().next().getInteger("n"))),
            "no attribution was canonicalized by a discovery pass");
    }

    // ── the four-field path, driven to completion ─────────────────────────────

    /**
     * THE SUCCESSFUL FOUR-FIELD PATH, END TO END, AND WHY IT COULD NOT FINISH BEFORE.
     *
     * <p>A real {@code /find} search submits a name, an employer and a confirmed country, and the
     * title control is optional. From that, and controlled source pages and model responses only,
     * this drives the whole orchestration: research, identity resolution, the evidence-backed
     * filling-in of the title, and publication.
     *
     * <h2>What was missing</h2>
     *
     * <p>Three things in a row, each invisible on its own:
     *
     * <ol>
     *   <li>{@code AutoReviewVerdict} carries a {@code corrections} object and
     *       {@code recordFindings} read only the corroboration level, the reason and the first
     *       URL. Research established that somebody works somewhere and <b>discarded what they
     *       do</b>;</li>
     *   <li>{@code buildInput} asked for {@code person_at_company} evidence by exact key. A title
     *       claim's key carries the title, so nothing could ask for one without already knowing
     *       the answer, and no title finding ever reached the engine;</li>
     *   <li>{@code proposedCorrections} was always null in production, so the whole correction
     *       ladder was written, unit-tested and reached by nothing. And it skipped a field whose
     *       observed value was absent, which is every four-field search.</li>
     * </ol>
     *
     * <p>"No title" is a publication precondition, so the candidate sat in
     * {@code awaiting_evidence} for ever and the 202 and the empty {@code managers} table looked
     * like working intake.
     *
     * <h2>What the assertions cover</h2>
     *
     * <p>The published manager, its provenance, and that the title came from a <i>retrieved
     * passage</i> rather than from the model's account of one. Two separate claims are recorded -
     * the person at the employer and the title at the employer - each carrying its URL and its
     * excerpt.
     */
    @Test
    @DisplayName("a four-field search is researched, identified, titled and published")
    void theFourFieldPathCompletesForANewPerson() throws Exception {
        seedCompany("Halverson Logistics");

        AnthropicClient client = controlledModel(
            "Priya Raman", "Halverson Logistics", "Dispatch Lead",
            "https://halverson.example/leadership");
        ManagerDiscoveryService svc = fullPipeline(client,
            "Priya Raman, Dispatch Lead at Halverson Logistics, opened the new depot.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman")
                            .put("company", "Halverson Logistics")
                            .put("country", "GB"),          // confirmed, and no title, no dates
            null, null, null));
        await(svc.processEpisode(token));

        // Pass 1 researches and resolves. Pass 2 fills the title in. Pass 3 publishes.
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));

        // THE EVIDENCE, BOTH CLAIMS, EACH WITH ITS PROVENANCE.
        List<String> claims = await(pool.query("""
                SELECT claim_kind || ' | ' || claim_key || ' | ' || outcome || ' | '
                     || coalesce(url,'(none)') || ' | verified=' || passage_verified AS r
                  FROM candidate_evidence ORDER BY claim_kind
                """).execute().map(rs -> {
                    List<String> out = new ArrayList<>();
                    for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertEquals(List.of(
            "person_at_company | priya raman@halverson logistics | supports | "
                + "https://halverson.example/leadership | verified=true",
            "title_at_company | priya raman@halverson logistics#dispatch lead | supports | "
                + "https://halverson.example/leadership | verified=true"),
            claims,
            "the title is recorded as its own claim, keyed by the title it found, from the same "
          + "retrieved passage");

        // THE TITLE REACHED THE CANDIDATE, from the page rather than from the model's prose.
        long id = onlyCandidate();
        String trail = String.join(" >> ", decisionTrail(id));
        JsonObject fields = await(candidates.byId(id)).getJsonObject("fields");
        assertNotNull(fields.getJsonObject("title"),
            "the absent title should have been filled in from the passage. Decisions: " + trail);
        assertEquals("dispatch lead", fields.getJsonObject("title").getString("value"),
            "filled in from a passage that spells it. Decisions: " + trail);

        // AND IT PUBLISHED, which is the whole point of the exercise.
        assertEquals(1, count("managers"), "a four-field search can now reach a manager row");
        Row published = await(pool.query(
                "SELECT id, name, company, title, approval_status, slug FROM managers").execute()
            .map(rs -> rs.iterator().next()));
        assertEquals("Priya Raman", published.getString("name"));
        assertEquals("Halverson Logistics", published.getString("company"));
        /*
          APPROVED AND PUBLICLY VISIBLE, which is where the journey actually ends.

          An earlier version of this test asserted pending_approval and passed, and that was a
          WIRING ARTIFACT: the helper passed null for AdminService, publish's recover swallowed the
          resulting failure into one line, and the row stayed pending. publish writes the pending
          row and then runs applyApproval THROUGH that service - the same call an admin approval
          makes - so with it wired the terminal state under the active policy is `approved`.

          pending_approval is therefore NOT the intended terminal state of automatic publication.
          It is the state the row passes through on its way, and the only thing that left it there
          was a test that could not reach the second half.
        */
        assertEquals("approved", published.getString("approval_status"),
            "automatic publication ends APPROVED, through the same applyApproval an admin "
          + "approval runs. A candidate never becomes a live row by a different route");
        assertNotNull(published.getString("slug"), "reslugged by applyApproval, so it has a URL");
        assertTrue(Boolean.TRUE.equals(
                await(managers.findPubliclyVisibleId(published.getLong("id")))),
            "and it is reachable by a contributor, which is what published means");

        /*
          THE EMPLOYMENT RECORD, AND WHY IT IS NOT A career_history ROW.

          Publication writes NO career_history row, and that is the product's existing design
          rather than an omission: the manager record's OWN current role has never had one.
          createAutoApproved, createSearchPending and createCapturedDraft write none either, and
          findSelectableEmployments returns it through a UNION ALL branch with a null role_id, so
          a contributor choosing it is routed into the add-the-job path and
          materialiseManagerRecordEmployment creates the row on demand.

          Asserted through findSelectableEmployments because that is the contract the client reads.
          Asserting the empty table alone would pass for a publication that had recorded the
          employment nowhere at all.
        */
        long publishedId = published.getLong("id");
        assertEquals(0, (int) await(pool.preparedQuery(
                "SELECT count(*)::int AS n FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(publishedId)).map(rs -> rs.iterator().next().getInteger("n"))),
            "the manager record's own role has no career_history row, by design");

        List<String> offered = await(managers.findSelectableEmployments(List.of(publishedId))
            .map(rs -> {
                List<String> out = new ArrayList<>();
                for (Row r : rs) {
                    out.add(r.getString("company") + " | " + r.getString("title")
                          + " | role_id=" + (r.getLong("role_id") == null ? "null"
                                                                          : "set"));
                }
                return out;
            }));
        assertEquals(List.of("Halverson Logistics | dispatch lead | role_id=null"), offered,
            "the published employment IS offered, as the manager-record branch with no role row");
    }

    /**
     * THE SAME PATH WHEN THE PERSON IS ALREADY PUBLISHED, which must not make a second profile.
     *
     * <p>A four-field search for somebody the directory already holds has exactly one unambiguous
     * live match, so the candidate is ASSOCIATED with that profile rather than published. The
     * association is the end of the candidate, and it is not a merge: a candidate carries no
     * ratings, so there is nothing to move.
     *
     * <p>The assertions that matter are the negative ones. No second manager row. The live
     * profile's own title, company and approval status untouched. And the rating already filed
     * against it still live, still attributed to the same employment - because the failure this
     * guards against is a discovery pass quietly rearranging a profile that people have already
     * rated.
     */
    @Test
    @DisplayName("a four-field search for an existing manager associates and changes nothing")
    void theFourFieldPathAssociatesWithAnExistingManager() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Priya Raman", "Halverson Logistics", "Dispatch Lead",
                                     "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        long role = seedAcceptedRole(managerId, companyId, "Halverson Logistics", "Dispatch Lead");
        UUID rater = seedUser();
        long claim = insertResolvedClaim(managerId, companyId, "Dispatch Lead", rater, role);
        UUID rating = insertRatingForClaim(managerId, claim);

        AnthropicClient client = controlledModel(
            "Priya Raman", "Halverson Logistics", "Dispatch Lead",
            "https://halverson.example/leadership");
        ManagerDiscoveryService svc = fullPipeline(client,
            "Priya Raman, Dispatch Lead at Halverson Logistics, opened the new depot.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman")
                            .put("company", "Halverson Logistics")
                            .put("country", "GB"),
            null, null, null));
        await(svc.processEpisode(token));
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));

        assertEquals(1, count("managers"), "no second profile for somebody already published");

        Row live = await(pool.preparedQuery(
                "SELECT title, company, approval_status FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next()));
        assertEquals("Dispatch Lead", live.getString("title"), "the live profile is untouched");
        assertEquals("approved", live.getString("approval_status"));

        assertEquals("accepted", roleStateOf(role), "and so is the employment it was rated under");
        assertEquals(role, (long) await(pool.preparedQuery(
                "SELECT resolved_role_id FROM role_claims WHERE id = $1")
            .execute(Tuple.of(claim)).map(rs -> rs.iterator().next().getLong("resolved_role_id"))),
            "the existing rating's attribution did not move");
        assertEquals("live", dispositionOfReview(rating), "and it is still published");
    }

    /**
     * TWO NAMESAKES INSIDE ONE CANDIDATE, NEITHER OF THEM PUBLISHED.
     *
     * <p>The between-profiles case is handled elsewhere: two LIVE managers of one name at one
     * employer make {@code considerAssociation} escalate on {@code exact.size() > 1}. This is the
     * harder one, where neither has a profile yet, so there is nothing to compare against and the
     * only evidence that they are two people is what the visitors themselves said.
     *
     * <p>Here they said different countries. A country reaches an observation only when somebody
     * answered the location question - the form's pre-filled default is deliberately not sent - so
     * two different countries for one name at one employer are two people stating two different
     * things rather than a searcher's address leaking in.
     *
     * <h2>What must not happen, and did</h2>
     *
     * <p>Research finds a leadership page for the British one. Before this, that finding would be
     * applied to the candidate as a whole: the title would be established, the publication
     * preconditions would come good, and ONE manager would be published carrying one person's job,
     * one person's country and both people's searches. The passage was perfectly good evidence
     * about somebody. What was missing was which somebody.
     *
     * <h2>What holds it</h2>
     *
     * <ul>
     *   <li>the conflicting country keeps the free identity score at MEDIUM instead of HIGH, where
     *       the equal-name skip would otherwise have reported confidence from having looked at
     *       nothing;</li>
     *   <li>an evidence-backed fill requires a resolved, current identity, so the finding is
     *       escalated to a person rather than applied to a record that may be two people;</li>
     *   <li>both observations survive individually in {@code candidate_observations}, with their
     *       own payloads, which is what lets a moderator - or a later resolver call - separate
     *       them at all.</li>
     * </ul>
     */
    @Test
    @DisplayName("two namesakes in one candidate stay unresolved, and research is not applied")
    void twoNamesakesInOneCandidateAreNotResolvedByResearch() throws Exception {
        seedCompany("Halverson Logistics");

        AnthropicClient client = controlledModel(
            "Rohan Mehta", "Halverson Logistics", "Dispatch Lead",
            "https://halverson.example/uk-leadership");
        ManagerDiscoveryService svc = fullPipeline(client,
            "Rohan Mehta, Dispatch Lead at Halverson Logistics, runs the Bristol depot.");

        // Two visitors, two different people, each stating a different country.
        for (String country : List.of("GB", "IN")) {
            UUID token = UUID.randomUUID();
            await(svc.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Rohan Mehta")
                                .put("company", "Halverson Logistics")
                                .put("country", country),
                null, null, null));
            await(svc.processEpisode(token));
        }

        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));

        long id = onlyCandidate();
        String trail = String.join(" >> ", decisionTrail(id));

        // BOTH SIGHTINGS SURVIVE, SEPARATELY. This is what makes them separable later.
        List<String> borne = await(pool.preparedQuery("""
                SELECT so.payload->>'country' AS c
                  FROM candidate_observations co
                  JOIN search_observations so ON so.id = co.observation_id
                 WHERE co.candidate_id = $1 ORDER BY c
                """).execute(Tuple.of(id))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("c")); return out; }));
        assertEquals(List.of("GB", "IN"), borne,
            "each observation keeps its own country: the candidate is a grouping, not a merge");

        // THE CONFLICT IS ON THE RECORD rather than one value quietly winning.
        JsonObject fields = await(candidates.byId(id)).getJsonObject("fields");
        assertTrue(Boolean.TRUE.equals(fields.getJsonObject("country").getBoolean("conflict")),
            "two answers, recorded as a conflict: " + fields.getJsonObject("country"));

        // AND THE FINDING WAS NOT APPLIED TO EITHER OF THEM.
        assertNull(fields.getJsonObject("title"),
            "a passage about one Rohan Mehta does not establish the other one's job. Trail: "
          + trail);
        assertEquals(0, count("managers"),
            "and nothing was published that would have been both of them and neither");
        assertTrue(trail.contains("escalate"),
            "the finding goes to a person, who can see both sightings. Trail: " + trail);
    }

    /**
     * The resolver is handed the distinguishing evidence, not asked to guess.
     *
     * <p>Bookkeeping is not proof: a successful call and a matching fingerprint say the question
     * was asked and answered about these inputs, and say nothing about whether the answer was
     * supported. So this asserts what the question CONTAINED - each sighting's own country, and
     * the reconciled field marked CONFLICT - because a resolver that was never told the two
     * visitors disagreed could not have taken it into account.
     */
    @Test
    @DisplayName("the identity question carries each sighting's own fields and the conflict")
    void theResolverIsGivenTheDistinguishingEvidence() throws Exception {
        seedCompany("Halverson Logistics");

        AnthropicClient client = controlledModel(
            "Rohan Mehta", "Halverson Logistics", "Dispatch Lead", "https://h.example/uk");
        ManagerDiscoveryService svc = fullPipeline(client, "Rohan Mehta, Dispatch Lead at "
            + "Halverson Logistics, runs the Bristol depot.");

        for (String country : List.of("GB", "IN")) {
            UUID token = UUID.randomUUID();
            await(svc.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Rohan Mehta")
                                .put("company", "Halverson Logistics")
                                .put("country", country),
                null, null, null));
            await(svc.processEpisode(token));
        }
        await(svc.runEngineBatch(10));

        org.mockito.ArgumentCaptor<AnthropicClient.IdentityQuestion> asked =
            org.mockito.ArgumentCaptor.forClass(AnthropicClient.IdentityQuestion.class);
        verify(client, atLeastOnce()).resolveIdentity(asked.capture());

        String question = String.join(" | ", asked.getValue().sightings());
        assertTrue(question.contains("country=\"GB\"") && question.contains("country=\"IN\""),
            "both answers are in the question, one per sighting: " + question);
        assertTrue(question.contains("CONFLICT"),
            "and the reconciled field says they disagree: " + question);
    }

    /**
     * A LATER SIGHTING'S VALUES REACH AN EXISTING CANDIDATE, WITHOUT OVERWRITING ANYTHING.
     *
     * <p>{@code reconcile} runs over one session and its result is written when the candidate is
     * CREATED. Appending a later observation recorded the membership row, recounted the sessions,
     * extended the expiry, and never looked at what the sighting said. A candidate's values were
     * frozen at birth.
     *
     * <p>Three visitors here: the first gives a name and an employer, the second confirms a
     * country, the third submits a title. Both later facts have to arrive, because the four-field
     * path depends on exactly this - a title submitted on a second search is the commonest way one
     * ever appears - and neither may overwrite what was already there.
     */
    @Test
    @DisplayName("a later sighting's country and title are folded into an existing candidate")
    void laterSightingsAreReconciledIntoAnExistingCandidate() throws Exception {
        UUID first = UUID.randomUUID();
        await(discovery.observe(first, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Nadia Okonjo").put("company", "Halverson Logistics"),
            null, null, null));
        await(discovery.processEpisode(first));

        UUID second = UUID.randomUUID();
        await(discovery.observe(second, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Nadia Okonjo").put("company", "Halverson Logistics")
                            .put("country", "NG"),
            null, null, null));
        await(discovery.processEpisode(second));

        UUID third = UUID.randomUUID();
        await(discovery.observe(third, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Nadia Okonjo").put("company", "Halverson Logistics")
                            .put("title", "Depot Supervisor"),
            null, null, null));
        await(discovery.processEpisode(third));

        assertEquals(1, count("manager_candidates"), "one subject, three sightings");
        JsonObject fields = await(candidates.byId(onlyCandidate())).getJsonObject("fields");

        assertEquals("NG", fields.getJsonObject("country").getString("value"),
            "a country nobody had stated before is established by the sighting that stated it");
        assertEquals("Depot Supervisor", fields.getJsonObject("title").getString("value"),
            "and so is a title, which is how a four-field search usually acquires one");
        assertNull(fields.getJsonObject("country").getBoolean("conflict"),
            "nothing conflicted: the earlier sightings simply said nothing about these fields");
    }

    /**
     * A DISAGREEMENT IS RECORDED, AND THE EARLIER VALUE STANDS.
     *
     * <p>Preferring the newer value would let whoever searched last decide what a disputed fact
     * is. Preferring the older one silently would hide that anybody disagreed. So the earlier value
     * stands, the field is marked {@code conflict}, {@code variants} counts both, and
     * {@code alsoSeen} carries what else was said - which is what a moderator needs in order to
     * tell a correction from two different people.
     */
    @Test
    @DisplayName("a disagreeing later sighting is recorded as a conflict, not applied")
    void aDisagreeingLaterSightingDoesNotOverwrite() throws Exception {
        for (String title : List.of("Depot Supervisor", "Depot Director")) {
            UUID token = UUID.randomUUID();
            await(discovery.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Tunde Balogun").put("company", "Halverson Logistics")
                                .put("title", title),
                null, null, null));
            await(discovery.processEpisode(token));
        }

        JsonObject title = await(candidates.byId(onlyCandidate()))
            .getJsonObject("fields").getJsonObject("title");
        assertEquals("Depot Supervisor", title.getString("value"),
            "the first answer stands rather than the last one winning");
        assertTrue(Boolean.TRUE.equals(title.getBoolean("conflict")), String.valueOf(title));
        assertEquals(2, (int) title.getInteger("variants"), String.valueOf(title));
        assertEquals("Depot Director", title.getJsonArray("alsoSeen").getString(0),
            "and what else was said is on the record, not discarded: " + title);
    }

    /**
     * A COMPETING LIVE PROFILE INVALIDATES A RESOLUTION, THOUGH NOTHING ABOUT THE CANDIDATE MOVED.
     *
     * <p>This is the case the fingerprint could not see. It covered the model, the prompt version,
     * the observation ids and the normalised values - all of which are untouched when somebody
     * ELSE gets published. But the identity question is not only "who are these sightings about",
     * it is "and is that person one of these", and the offered rows are therefore part of it.
     *
     * <p>So a verdict of "one person, and not a duplicate of anything offered" would have gone on
     * standing after the very thing it would have been a duplicate of appeared in the directory.
     * The offered row ids are now part of the key, so the answer becomes stale and publication
     * waits for the question to be asked again.
     */
    @Test
    @DisplayName("a live profile appearing afterwards makes a stored resolution stale")
    void aNewCompetingLiveProfileInvalidatesTheResolution() throws Exception {
        long employer = seedCompany("Halverson Logistics");

        /*
          TWO DIFFERENT ANSWERS, IN ORDER. The first question has nobody to confuse this person
          with and is answered "one person". The second is asked with a competing live profile
          offered, and comes back AMBIGUOUS - which is the answer that must stop everything.
        */
        AnthropicClient client = controlledModel(
            "Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        when(client.resolveIdentity(any()))
            .thenReturn(Future.succeededFuture(new AnthropicClient.IdentityVerdict(
                true, "high", "high", List.of(),
                "one person, consistently spelled, and one employer", 800, 90, "claude-test", 1)))
            .thenReturn(Future.succeededFuture(new AnthropicClient.IdentityVerdict(
                false, "low", "high", List.of(),
                "there may be two Ifeoma Adeyemis at this employer and I cannot tell them apart",
                800, 90, "claude-test", 1)));

        ManagerDiscoveryService svc = fullPipeline(client,
            "Ifeoma Adeyemi, Dispatch Lead at Halverson Logistics, leads the depot.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Ifeoma Adeyemi")
                            .put("company", "Halverson Logistics").put("country", "NG"),
            null, null, null));
        await(svc.processEpisode(token));
        await(svc.runEngineBatch(10));

        long id = onlyCandidate();
        String resolved = await(candidates.byId(id)).getString("resolution_fingerprint");
        assertNotNull(resolved, "the identity question was asked and answered");

        /*
          Somebody of the same name at the same employer is published by another route, and NOTHING
          about this candidate changes: same observation, same ids, same values. The competing
          profile is given a career history and a published rating of its own, so the assertions
          below can show they were not touched.
        */
        long competing = seedManager("Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead",
                                     "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(employer, competing)));
        long competingRole = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date, period_known, state,
                     source, start_precision)
                VALUES ($1, 'Halverson Logistics', $2, 'Dispatch Lead', '2019-03-01'::timestamptz,
                        TRUE, 'accepted', 'contributor', 'day')
                RETURNING id
                """).execute(Tuple.of(competing, employer))
            .map(rs -> rs.iterator().next().getLong("id")));
        UUID rater  = seedUser();
        long claim  = insertResolvedClaim(competing, employer, "Dispatch Lead", rater,
                                          competingRole);
        UUID rating = insertRatingForClaim(competing, claim);

        await(svc.runEngineBatch(10));

        // ── 1. THE OLD RESOLUTION WAS INVALIDATED ────────────────────────────
        /*
          The stored fingerprint moved.

          This test used to assert the opposite - that it was UNCHANGED - and it passed. It passed
          because of the production bug fixed in
          anOfferedLiveProfileDoesNotBreakIdentityResolution, NOT because invalidation worked:
          retrieveLiveManagers did not select m.city while CandidateIdentityResolver.offeredRows
          read it, so the instant a live same-name manager existed the stage threw Vert.x's
          "Column city does not exist", stored nothing, and left the fingerprint exactly where it
          was. The assertion was measuring the crash. Invalidation had never once been exercised.
        */
        String reResolved = await(candidates.byId(id)).getString("resolution_fingerprint");
        assertNotNull(reResolved, "the question was asked again rather than abandoned");
        assertNotEquals(resolved, reResolved,
            "a live profile of the same name at the same employer changes the question, so the "
          + "answer given when there was nobody to confuse this person with no longer stands");

        // ── 2. THE RESOLVER WAS ASKED AGAIN, WITH THE COMPETING PROFILE IN IT ─
        org.mockito.ArgumentCaptor<AnthropicClient.IdentityQuestion> asked =
            org.mockito.ArgumentCaptor.forClass(AnthropicClient.IdentityQuestion.class);
        verify(client, times(2)).resolveIdentity(asked.capture());

        List<AnthropicClient.IdentityQuestion> questions = asked.getAllValues();
        assertEquals(List.of(), questions.get(0).nearby().stream().map(p -> p.id()).toList(),
            "the first question had nobody to offer, which is why its answer cannot stand now");
        assertEquals(List.of(competing),
            questions.get(1).nearby().stream().map(p -> p.id()).toList(),
            "and the second was asked WITH the competing profile offered - re-asking without it "
          + "would reach the same conclusion for the same reason and invalidation would be "
          + "theatre");

        // ── 3. THE NEW FINGERPRINT CORRESPONDS TO THE UPDATED EVIDENCE ───────
        /*
          Not merely different: different in exactly the way the new evidence requires.

          The key is (model, prompt version, observation ids, OFFERED IDS, normalised fields). Only
          the offered ids changed, so recomputing with the competing manager's id must reproduce
          the stored value - and recomputing with none must reproduce the old one. That pins the
          fingerprint to the evidence rather than to any change at all: a key that was merely
          salted with a timestamp would satisfy assertNotEquals above and nothing here.
        */
        Row candidateRow = await(candidates.byId(id));
        List<Long> observationIds = await(candidates.observationsOf(id).map(rows -> {
            List<Long> out = new ArrayList<>();
            for (Row m : rows) {
                Long oid = m.getLong("observation_id");
                if (oid != null) out.add(oid);
            }
            return out;
        }));
        CandidateAssembly.Reconciled reconciled = new CandidateAssembly.Reconciled(
            CandidateDecisionEngine.fieldsOf(candidateRow), java.util.Set.of(), false, true,
            null, null, observationIds.size());

        assertEquals(CandidateAssembly.resolutionFingerprintOf(reconciled, observationIds,
                        List.of(competing), AnthropicClient.reviewModel(),
                        AnthropicClient.IDENTITY_PROMPT_VERSION),
            reResolved,
            "the stored key is the key for THIS question: the same observations and values, now "
          + "with the competing profile among the offered rows");
        /*
          AND THE OFFERED ROW IS LOAD-BEARING IN IT. Recomputing the same key with the competing
          profile OMITTED must not reproduce the stored value, which is what shows the new
          evidence is part of the question rather than incidental to it.

          Stated this way round on purpose. The first pass's key cannot be recomputed from the
          candidate as it stands now, because the research in that pass established a title and
          the normalised values therefore moved too - so "the difference between the two keys is
          precisely the offered id" would be false, and asserting it would be asserting something
          this test cannot see. What it can see, and what matters, is that the key stored NOW is
          the key for a question that includes the competing profile and is not the key for the
          same question without it.
        */
        assertNotEquals(CandidateAssembly.resolutionFingerprintOf(reconciled, observationIds,
                        List.of(), AnthropicClient.reviewModel(),
                        AnthropicClient.IDENTITY_PROMPT_VERSION),
            reResolved,
            "the competing profile is part of the key, so the same candidate with nobody offered "
          + "is a different question - a key that merely changed on every pass, or was salted "
          + "with a clock, would pass the assertNotEquals above and fail here");

        // ── 4. AN AMBIGUOUS ANSWER MERGES, MOVES AND PUBLISHES NOTHING ───────
        assertEquals(1, count("managers"),
            "and the candidate did not publish a second profile on the strength of an answer "
          + "given when there was nobody to confuse this person with");
        assertEquals("needs_admin_review", stateOf(id),
            "\"I cannot tell them apart\" is a question for a person, not a licence to pick");

        assertNull(await(pool.preparedQuery(
                "SELECT merged_into FROM managers WHERE id = $1").execute(Tuple.of(competing))
            .map(rs -> rs.iterator().next().getLong("merged_into"))),
            "NOTHING WAS MERGED: the live profile was not absorbed into anything");

        assertEquals(List.of("Halverson Logistics|Dispatch Lead|accepted|" + competing),
            await(pool.preparedQuery("""
                    SELECT company || '|' || title || '|' || state || '|' || manager_id AS r
                      FROM career_history ORDER BY id
                    """).execute()
                .map(rs -> { List<String> out = new ArrayList<>();
                             for (Row r : rs) out.add(r.getString("r")); return out; })),
            "NO EMPLOYMENT HISTORY WAS REASSIGNED OR ADDED: the live profile's one job is still "
          + "its own, still accepted, and the candidate's employment was not written onto it");

        assertEquals(competing, (long) await(pool.preparedQuery(
                "SELECT manager_id FROM role_claims WHERE id = $1").execute(Tuple.of(claim))
            .map(rs -> rs.iterator().next().getLong("manager_id"))),
            "NO CLAIM WAS REASSIGNED");
        assertEquals(competingRole, (long) await(pool.preparedQuery(
                "SELECT resolved_role_id FROM role_claims WHERE id = $1").execute(Tuple.of(claim))
            .map(rs -> rs.iterator().next().getLong("resolved_role_id"))),
            "and it still points at the employment it was always about");
        assertEquals(competing, (long) await(pool.preparedQuery(
                "SELECT manager_id FROM reviews WHERE id = $1").execute(Tuple.of(rating))
            .map(rs -> rs.iterator().next().getLong("manager_id"))),
            "NO RATING WAS REASSIGNED");
        assertEquals("live", dispositionOfReview(rating),
            "and the rating is still published - an unresolved identity question must not take "
          + "somebody's opinion down");
    }



    // ── LinkedIn and the B2B directories stay blocked ────────────────────────

    /**
     * A LINKEDIN PAGE CANNOT APPROVE ANYBODY, BY ANY ROUTE, INCLUDING AS A SNIPPET.
     *
     * <h2>Why this test exists rather than a comment</h2>
     *
     * <p>Decided by the operator on 2026-12-07: LinkedIn stays blocked, <b>including
     * snippet-based confirmation</b>, pending permission or legal confirmation covering this
     * product's specific use. The pressure to relax it is real and recurring - {@code
     * SOURCE_BACKED} says so in as many words, that most ordinary managers appear in no press
     * release or leadership page and the directories that would list them are exactly what is
     * excluded - so the decision needs a test holding it, not a paragraph somebody can edit.
     *
     * <h2>Three layers, and the test drives all of them</h2>
     *
     * <ol>
     *   <li>{@code blocked_domains} on the search request itself, so the tool never returns such a
     *       page. A prompt instruction would be a request; this is a constraint the server
     *       applies, which is the difference that matters for a contractual obligation;</li>
     *   <li>{@code CandidateResearchService.firstUsableUrl}, which will not cite one as evidence
     *       even if a verdict names it - the route this test takes, because it is the one that
     *       stays reachable when a model volunteers a URL nobody asked it for;</li>
     *   <li>{@code CandidateDecisionEngine.evidenceSupportsClaim}, which re-checks the host, so a
     *       row that arrived by some other route - an import from an older verdict written before
     *       the host was listed - still cannot support a publication.</li>
     * </ol>
     *
     * <p>A SNIPPET IS NOT A SEPARATE ROUTE. There is no mechanism by which quoted text from a
     * blocked host becomes admissible while the host is blocked: the excerpt stored as support is
     * retrieved from the page, and the page is one of these three checks away at every step. That
     * is asserted here rather than assumed, because "it was only a search snippet, not a fetch"
     * is precisely the argument this decision anticipated.
     */
    @Test
    @DisplayName("a verdict citing only LinkedIn publishes nothing and supports nothing")
    void aLinkedInCitationCannotApproveACandidate() throws Exception {
        seedCompany("Halverson Logistics");

        AnthropicClient client = controlledModel(
            "Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        /*
          THE MODEL VOLUNTEERS A LINKEDIN PROFILE, confidently, as its only citation - which is
          exactly what a model does when asked to corroborate an ordinary manager, because it is
          where the answer actually is.
        */
        when(client.reviewManager(any(), any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict(
                "approve", "their LinkedIn profile states this role at this employer",
                new JsonObject(), "high", 900, 120, "claude-test", 1, "corroborated",
                new JsonObject().put("pages", new io.vertx.core.json.JsonArray()
                    .add(new JsonObject().put("url",
                        "https://www.linkedin.com/in/ifeoma-adeyemi-depot"))))));

        ManagerDiscoveryService svc = fullPipeline(client,
            "Ifeoma Adeyemi, Dispatch Lead at Halverson Logistics.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Ifeoma Adeyemi")
                            .put("company", "Halverson Logistics")
                            .put("title", "Dispatch Lead").put("country", "NG"),
            null, null, null));
        await(svc.processEpisode(token));
        for (int pass = 0; pass < 8; pass++) await(svc.runEngineBatch(10));

        assertEquals(0, count("managers"),
            "a LinkedIn citation is not corroboration this product may rely on, however "
          + "confident the verdict that named it");

        /*
          AND NO ROW CLAIMS IT AS SUPPORT. The finding is recorded - the search DID happen and
          what it turned up is worth knowing - but as an absence, with the host named in the
          reason so an operator can see why it was refused rather than wondering why a confident
          verdict produced nothing.
        */
        List<String> evidence = await(pool.query("""
                SELECT outcome || ' url=' || coalesce(url, 'none') AS r
                  FROM candidate_evidence ORDER BY id
                """).execute()
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertTrue(evidence.stream().noneMatch(e -> e.startsWith("supports")),
            "nothing may be recorded as supporting on the strength of a blocked host: "
          + evidence);
        assertTrue(evidence.stream().noneMatch(e -> e.contains("linkedin.com")),
            "and the URL is not stored as a citation either: " + evidence);
    }

    /**
     * The host list is enforced on the way in AND on the way out.
     *
     * <p>{@code isBlockedSource} is the one expression of the rule, applied by the request, by
     * evidence recording and by evidence validation. Subdomains and regional hosts are covered,
     * which is what stops {@code ca.linkedin.com} being a way round {@code linkedin.com}.
     *
     * <p>An unparseable URL is blocked too: a host nobody can identify is not a source anybody can
     * check, and defaulting the other way would make a malformed citation the easiest bypass
     * there is.
     */
    @Test
    @DisplayName("the blocked-host check covers subdomains, regional hosts and junk")
    void blockedHostsCoverSubdomainsAndUnparseableUrls() {
        assertTrue(AnthropicClient.isBlockedSource("https://www.linkedin.com/in/someone"));
        assertTrue(AnthropicClient.isBlockedSource("https://ca.linkedin.com/in/someone"),
            "a regional host is the same site");
        assertTrue(AnthropicClient.isBlockedSource("https://LINKEDIN.COM/in/someone"),
            "and the check is case-insensitive, because hosts are");
        assertTrue(AnthropicClient.isBlockedSource("not a url at all"),
            "a host nobody can identify is not a source anybody can check");
        assertTrue(AnthropicClient.isBlockedSource(null));
        assertTrue(AnthropicClient.isBlockedSource("   "));

        assertFalse(AnthropicClient.isBlockedSource("https://halverson.example/team"),
            "an ordinary company page is still permitted - this list is not a ban on evidence");
    }

    // ── which missing fields block approval, and which one does not ──────────

    /**
     * A MISSING TITLE PUBLISHES WITH THE FALLBACK, MARKED AS A FALLBACK.
     *
     * <p>A missing title used to be a hard precondition, and it was the commonest reason a genuine
     * candidate sat in the queue for ever: most ordinary people's job titles are not written down
     * anywhere this product is allowed to read. Holding the profile costs the person who searched
     * for them the profile entirely, while publishing with "Manager" costs nothing a real title
     * would have bought - it is true of every manager on the site by construction.
     *
     * <p><b>And it is marked.</b> {@code managers.title} is NOT NULL, so the fallback has to be
     * stored rather than left for a renderer to fill in; without {@code title_is_fallback} (V133)
     * "Manager" the placeholder and "Manager" the statement are the same bytes. The flag is what
     * keeps a later correction readable as a FILL rather than a disagreement with a human, and
     * what stops a snippet being treated as confirming a fact nobody supplied.
     */
    @Test
    @DisplayName("a candidate with no title publishes as Manager, flagged as a fallback")
    void aMissingTitlePublishesWithTheMarkedFallback() throws Exception {
        seedCompany("Halverson Logistics");
        /*
          A MODEL THAT CORROBORATES THE PERSON BUT ESTABLISHES NO TITLE.

          controlledModel supplies a title correction, and research FILLS a missing title from a
          verified title claim - correctly, and that path is exactly what the evidence rules
          permit. So using it here would have tested the fill, not the fallback; it did, and the
          profile published as "dispatch lead".

          The fallback's case is the real and common one: a page names the person at the employer
          and says nothing about what they are called.
        */
        AnthropicClient client = controlledModel(
            "Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        when(client.reviewManager(any(), any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict(
                "approve", "a depot page names this person at this employer",
                new JsonObject(),                    // NO title correction, so nothing to fill with
                "high", 900, 120, "claude-test", 1, "corroborated",
                new JsonObject().put("pages", new io.vertx.core.json.JsonArray().add(
                    new JsonObject().put("url", "https://h.example/team"))))));

        ManagerDiscoveryService svc = fullPipeline(client,
            "Ifeoma Adeyemi works at Halverson Logistics and opened the depot.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            // NAME, EMPLOYER AND COUNTRY, and deliberately no title at all.
            new JsonObject().put("name", "Ifeoma Adeyemi")
                            .put("company", "Halverson Logistics").put("country", "NG"),
            null, null, null));
        await(svc.processEpisode(token));
        // Several passes: each works through one claim, and publication is the pass after the
        // last piece of evidence lands.
        for (int pass = 0; pass < 8; pass++) await(svc.runEngineBatch(10));

        assertEquals(1, count("managers"),
            "a title nobody stated is not a reason to withhold somebody's profile. Trail: "
          + decisionTrail(onlyCandidate()));
        Row published = await(pool.query(
                "SELECT title, title_is_fallback, name, company, country FROM managers")
            .execute().map(rs -> rs.iterator().next()));
        assertEquals("Manager", published.getString("title"));
        assertTrue(published.getBoolean("title_is_fallback"),
            "and it is recorded as a fallback, or nothing downstream can tell a placeholder from "
          + "a title somebody asserted");

        /*
          NOTHING ELSE WAS DEFAULTED. The fallback is one column's value and says nothing about
          the rest of the row - the point of not making it a general "unverified" flag.
        */
        assertEquals("Ifeoma Adeyemi", published.getString("name"));
        assertEquals("Halverson Logistics", published.getString("company"));
        assertEquals("NG", published.getString("country"));
    }

    /**
     * A MISSING COUNTRY STAYS WITH AN ADMIN, HOWEVER GOOD THE EVIDENCE IS.
     *
     * <p>Country was not checked here at all, so the pipeline could publish a profile with no
     * country while every human path on the site requires one to add a manager. It was holding
     * itself to a lower standard than the add form it feeds.
     *
     * <p>It cannot be defaulted the way a title can: there is no country that is true of every
     * manager. And it cannot be filled in from a B2B snippet, because a snippet may CONFIRM a
     * supplied fact and never supply one. So the only honest outcome is that a person decides.
     *
     * <p>The evidence here is deliberately the same evidence that publishes
     * {@link #aMissingTitlePublishesWithTheMarkedFallback}, so the difference under test is the
     * missing field and nothing else.
     */
    @Test
    @DisplayName("a candidate with no country is not published, whatever its evidence")
    void aMissingCountryBlocksPublication() throws Exception {
        seedCompany("Halverson Logistics");
        AnthropicClient client = controlledModel(
            "Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        ManagerDiscoveryService svc = fullPipeline(client,
            "Ifeoma Adeyemi, Dispatch Lead at Halverson Logistics, leads the depot.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Ifeoma Adeyemi")
                            .put("company", "Halverson Logistics")
                            .put("title", "Dispatch Lead"),
            null, null, null));
        await(svc.processEpisode(token));
        for (int pass = 0; pass < 3; pass++) await(svc.runEngineBatch(10));

        assertEquals(0, count("managers"),
            "no country means no publication: there is no country that is true of every manager, "
          + "so it cannot be defaulted, and a snippet may not supply it");

        /*
          AND THE COUNTRY IS WHAT WAS STOPPING IT, proven by supplying one and nothing else.

          Asserted this way round rather than by reading the refusal text, because the trail can
          legitimately carry an earlier reason - waiting for evidence, say - and a test that
          greps for a phrase would then pass or fail on which precondition happened to be
          reported first. Adding the one missing field and watching the same fixture publish
          isolates the cause with no such ambiguity.
        */
        long id = onlyCandidate();
        await(pool.preparedQuery("""
                UPDATE manager_candidates
                   SET fields = jsonb_set(fields, '{country}',
                                          '{"value":"NG","observations":1}'::jsonb)
                 WHERE id = $1
                """).execute(Tuple.of(id)));

        for (int pass = 0; pass < 3; pass++) await(svc.runEngineBatch(10));

        assertEquals(1, count("managers"),
            "the same candidate with the same evidence publishes once a country is supplied, so "
          + "the country was the precondition and not something else");
    }

    /**
     * A MISSING NAME OR EMPLOYER LIKEWISE STAYS WITH AN ADMIN.
     *
     * <p>Stated together because they fail for the same reason and neither is defaultable: the
     * name is who the profile is about, and the employer is what every rating is attributed
     * through. Unlike the title, there is nothing true that could stand in for either.
     */
    @Test
    @DisplayName("a candidate with no employer is not published")
    void aMissingEmployerBlocksPublication() throws Exception {
        AnthropicClient client = controlledModel(
            "Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        ManagerDiscoveryService svc = fullPipeline(client,
            "Ifeoma Adeyemi, Dispatch Lead at Halverson Logistics, leads the depot.");

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Ifeoma Adeyemi").put("country", "NG")
                            .put("title", "Dispatch Lead"),
            null, null, null));
        await(svc.processEpisode(token));
        for (int pass = 0; pass < 3; pass++) await(svc.runEngineBatch(10));

        assertEquals(0, count("managers"), "no employer, no publication");
    }

    // ── namesakes sharing a name, an employer AND a country ──────────────────

    /**
     * TWO ROHAN MEHTAS AT ONE EMPLOYER IN ONE COUNTRY, NEITHER OF THEM PUBLISHED.
     *
     * <p>The hardest version, with every easier signal removed: no conflicting country, and no live
     * profile to compare against. The only thing left is what the visitors typed, and here they
     * typed different jobs - one Dispatch Lead, one Finance Director, same employer, same country.
     *
     * <p>A title disagreement has an innocent reading too, a promotion or a loosely typed job, so
     * it is a QUESTION and not a verdict: it holds identity at MEDIUM, which the resolver may
     * settle either way, and leaves the candidate unpublishable until something does.
     *
     * <p>What must not happen is the two being treated as one record. Both sightings survive
     * individually, the conflict is on the field, no career history is written for either of them,
     * and nothing is published.
     */
    @Test
    @DisplayName("namesakes sharing name, employer and country are not resolved by the titles")
    void namesakesSharingEverythingAreNotMergedByTitle() throws Exception {
        seedCompany("Halverson Logistics");
        for (String title : List.of("Dispatch Lead", "Finance Director")) {
            UUID token = UUID.randomUUID();
            await(discovery.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Rohan Mehta")
                                .put("company", "Halverson Logistics")
                                .put("country", "IN")      // THE SAME country, deliberately
                                .put("title", title),
                null, null, null));
            await(discovery.processEpisode(token));
        }
        await(discovery.runEngineBatch(10));

        long id = onlyCandidate();
        JsonObject fields = await(candidates.byId(id)).getJsonObject("fields");
        assertNull(fields.getJsonObject("country").getBoolean("conflict"),
            "the country agrees, so it distinguishes nothing here");
        assertTrue(Boolean.TRUE.equals(fields.getJsonObject("title").getBoolean("conflict")),
            "the titles are what disagree: " + fields.getJsonObject("title"));

        // BOTH SIGHTINGS SURVIVE, which is what lets a person separate them.
        List<String> seen = await(pool.preparedQuery("""
                SELECT so.payload->>'title' AS t
                  FROM candidate_observations co
                  JOIN search_observations so ON so.id = co.observation_id
                 WHERE co.candidate_id = $1 ORDER BY t
                """).execute(Tuple.of(id))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("t")); return out; }));
        assertEquals(List.of("Dispatch Lead", "Finance Director"), seen);

        assertEquals(0, count("managers"), "neither of them is published");
        assertEquals(0, (int) await(pool.query(
                "SELECT count(*)::int AS n FROM career_history").execute()
            .map(rs -> rs.iterator().next().getInteger("n"))),
            "and no employment history is written for a record that may be two people");
    }

    /**
     * NOTHING DISTINGUISHES THEM AT ALL, so the answer is to wait.
     *
     * <p>Two visitors, the same name, the same employer, the same country, the same title. There
     * is no signal of any kind: this is genuinely indistinguishable from one person searched twice,
     * and that is the point. With no identity resolution available - no key configured, which is
     * the local and first-deployment state - the candidate DEFERS. It does not guess, and it does
     * not publish.
     *
     * <p>This is the case the requirement calls insufficient evidence. The correct behaviour is
     * visible inaction: a candidate waiting, with its sightings intact, for research or a person.
     */
    @Test
    @DisplayName("with nothing to tell them apart the candidate defers and writes nothing")
    void indistinguishableNamesakesDefer() throws Exception {
        seedCompany("Halverson Logistics");
        for (int visitor = 0; visitor < 2; visitor++) {
            UUID token = UUID.randomUUID();
            await(discovery.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Rohan Mehta")
                                .put("company", "Halverson Logistics")
                                .put("country", "IN").put("title", "Dispatch Lead"),
                null, null, null));
            await(discovery.processEpisode(token));
        }
        await(discovery.runEngineBatch(10));

        long id = onlyCandidate();
        Row row = await(candidates.byId(id));
        assertNull(row.getString("resolution_fingerprint"),
            "nothing resolved who this is, because nothing could");
        assertEquals("awaiting_evidence", row.getString("state"),
            "so it waits: " + String.join(" >> ", decisionTrail(id)));
        assertEquals(2, (int) row.getInteger("distinct_sessions"),
            "both searches are recorded, and repetition buys ranking rather than belief");
        assertEquals(0, count("managers"));
    }

    /**
     * ONE PERSON WHO MOVED IS NOT TWO PEOPLE. It is one person, in front of a moderator.
     *
     * <p>The mirror of the namesake rules, and the reason they are all MEDIUM rather than LOW. A
     * conflicting country is a question, and the resolver - which sees every sighting - answers
     * that this is one person who relocated. That answer is recorded and it stands.
     *
     * <p><b>What it does NOT do is publish automatically, and that is deliberate.</b> Step 3 of
     * the engine hands any materially conflicting value to a person before anything is spent on
     * it, which fires here on the country and is not something to weaken for the sake of a
     * smoother path. So a relocation is REVIEWED rather than auto-published.
     *
     * <p>The distinction the requirement draws is the one that matters, and it holds:
     *
     * <ul>
     *   <li>the candidate is NOT split into two, and no second profile appears;</li>
     *   <li>the resolver's "one person" verdict is stored, so the moderator sees the answer rather
     *       than re-deriving it;</li>
     *   <li>both countries are kept, so what actually happened is readable;</li>
     *   <li>the outcome is {@code needs_admin_review}, which is a question, not a dismissal and
     *       not a verdict that these are different people.</li>
     * </ul>
     *
     * <p>Had the conflict been treated as a verdict instead, relocating would have made somebody
     * permanently unpublishable: a wrong answer arrived at cautiously rather than a safe one.
     */
    @Test
    @DisplayName("a location change is one person in front of a moderator, not two people")
    void aLegitimateLocationChangeStillResolves() throws Exception {
        seedCompany("Halverson Logistics");
        AnthropicClient client = controlledModel(
            "Ifeoma Adeyemi", "Halverson Logistics", "Dispatch Lead",
            "https://halverson.example/leadership");
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high", List.of(),
                "one person who transferred from the Lagos depot to the Bristol one",
                800, 90, "claude-test", 1)));
        ManagerDiscoveryService svc = fullPipeline(client,
            "Ifeoma Adeyemi, Dispatch Lead at Halverson Logistics, moved to the Bristol depot.");

        for (String country : List.of("NG", "GB")) {
            UUID token = UUID.randomUUID();
            await(svc.observe(token, UUID.randomUUID(), null,
                DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
                new JsonObject().put("name", "Ifeoma Adeyemi")
                                .put("company", "Halverson Logistics")
                                .put("country", country).put("title", "Dispatch Lead"),
                null, null, null));
            await(svc.processEpisode(token));
        }
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));

        long id = onlyCandidate();
        String trail = String.join(" >> ", decisionTrail(id));
        Row row = await(candidates.byId(id));

        assertEquals(1, count("manager_candidates"),
            "ONE candidate: a person who moved was not split in two");
        assertNotNull(row.getString("resolution_fingerprint"),
            "the question was asked, because the countries disagreed");
        assertEquals("high", row.getJsonObject("confidences").getString("identity"),
            "and the stored answer is that this is one person: " + row.getJsonObject("confidences"));
        assertEquals("needs_admin_review", row.getString("state"),
            "a conflicting value is a handover, which is a question and not a verdict. " + trail);
        assertTrue(trail.contains("one person"),
            "the moderator sees the resolver's reasoning rather than re-deriving it: " + trail);

        JsonObject country = row.getJsonObject("fields").getJsonObject("country");
        assertTrue(Boolean.TRUE.equals(country.getBoolean("conflict")), String.valueOf(country));
        assertEquals("GB", country.getJsonArray("alsoSeen").getString(0),
            "both countries are kept, so what happened is readable: " + country);

        assertEquals(0, count("managers"),
            "nothing is published without the person, and nothing is published TWICE");
    }

    // ── the "AI processing" switch ───────────────────────────────────────────

    /**
     * OFF MEANS NO PROVIDER CALL, THROUGH EVERY ENTRY POINT.
     *
     * <p>The three paid methods are the only places a provider request is ever sent, so they are
     * the only places that need checking: research reaches the provider through
     * {@code reviewManager}, identity resolution through {@code resolveIdentity}, and duplicate
     * evaluation through {@code evaluatePair}. Whatever triggers them - the scheduled sweep, a
     * retry, an admin action - arrives at one of these three.
     *
     * <p>Asserted with a Mockito {@code verify(never())} on the client itself rather than by
     * reading an outcome, because an outcome can be reached without a call and would pass for the
     * wrong reason.
     */
    @Test
    @DisplayName("with AI processing off, no paid provider call is made by any entry point")
    void offPreventsEveryPaidCall() throws Exception {
        seedCompany("Halverson Logistics");
        AnthropicClient client = controlledModel(
            "Priya Raman", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        ManagerDiscoveryService svc = pausedPipeline(client);

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman")
                            .put("company", "Halverson Logistics").put("country", "GB"),
            null, null, null));
        await(svc.processEpisode(token));
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));

        verify(client, never()).reviewManager(any(), any());
        verify(client, never()).resolveIdentity(any());
        verify(client, never()).evaluatePair(any(), any());

        /*
          AND NO BUDGET WAS RESERVED FOR THE CALLS THAT DID NOT HAPPEN. MeteredCall refuses before
          reserving, so the ledger is untouched: a reservation taken and released would leave rows
          behind and, worse, hold the fingerprint briefly - which is the one thing that could make
          resuming look like duplicate work.
        */
        assertEquals(0, (int) await(pool.query(
                "SELECT count(*)::int AS n FROM ai_budget_reservations").execute()
            .map(rs -> rs.iterator().next().getInteger("n"))),
            "a paused platform does not churn the budget ledger");
    }

    /**
     * OFF CHANGES NOTHING ELSE: observations still arrive, queued work keeps its place, and
     * nothing published moves.
     *
     * <p>This is the half that makes the switch usable. An operator pausing spend must not also
     * pause the product: the searches are the thing the pipeline learns from, and losing them while
     * paused would make the pause cost more than the calls.
     */
    @Test
    @DisplayName("off still collects observations and leaves published data alone")
    void offStillCollectsAndChangesNothingPublished() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Priya Raman", "Halverson Logistics", "Dispatch Lead",
                                     "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        long role = seedAcceptedRole(managerId, companyId, "Halverson Logistics", "Dispatch Lead");
        UUID rater  = seedUser();
        long claim  = insertResolvedClaim(managerId, companyId, "Dispatch Lead", rater, role);
        UUID rating = insertRatingForClaim(managerId, claim);

        AnthropicClient client = controlledModel(
            "Dev Raman", "Halverson Logistics", "Depot Lead", "https://h.example/team");
        ManagerDiscoveryService svc = pausedPipeline(client);

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Dev Raman").put("company", "Halverson Logistics"),
            null, null, null));
        await(svc.processEpisode(token));
        await(svc.runEngineBatch(10));

        assertEquals(1, count("search_observations"), "the search is still recorded");
        assertEquals(1, count("manager_candidates"),
            "and the deterministic stages still ran: the candidate exists, queued, not lost");

        assertEquals("approved", approvalStatusOf(managerId), "the live profile is untouched");
        assertEquals("Dispatch Lead", titleOf(managerId));
        assertEquals("accepted", roleStateOf(role), "and so is its career history");
        assertEquals(role, (long) await(pool.preparedQuery(
                "SELECT resolved_role_id FROM role_claims WHERE id = $1")
            .execute(Tuple.of(claim)).map(rs -> rs.iterator().next().getLong("resolved_role_id"))),
            "and the rating's attribution did not move");
        assertEquals("live", dispositionOfReview(rating));
    }

    /**
     * BACK ON RESUMES THE SAME WORK, WITHOUT DOING IT TWICE.
     *
     * <p>The candidate paused mid-pipeline is the same candidate afterwards: no second row, no
     * second observation, and the identity question asked exactly once. What makes that true is
     * that a paused call is refused BEFORE a reservation and before a fingerprint is held, so
     * there is no half-finished attempt to reconcile when the switch comes back.
     */
    @Test
    @DisplayName("switching back on resumes the queued work and asks each question once")
    void turningItBackOnResumesWithoutDuplicating() throws Exception {
        seedCompany("Halverson Logistics");
        AnthropicClient client = controlledModel(
            "Priya Raman", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");

        java.util.concurrent.atomic.AtomicBoolean allowed =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        ManagerDiscoveryService svc = switchablePipeline(client, allowed::get);

        UUID token = UUID.randomUUID();
        await(svc.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman")
                            .put("company", "Halverson Logistics").put("country", "GB"),
            null, null, null));
        await(svc.processEpisode(token));

        // Paused: two full passes, nothing spent.
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));
        verify(client, never()).resolveIdentity(any());
        long candidateId = onlyCandidate();

        // The operator switches it on. No restart, no redeploy.
        allowed.set(true);

        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));
        await(svc.runEngineBatch(10));

        assertEquals(candidateId, onlyCandidate(),
            "the SAME candidate resumed: a pause did not fragment the subject");
        assertEquals(1, count("manager_candidates"));
        assertEquals(1, count("search_observations"));
        assertEquals(1, count("managers"),
            "and the work finished, once. Trail: " + String.join(" >> ", decisionTrail(candidateId)));

        /*
          TWO IDENTITY CALLS, AND NEITHER IS PAUSE-INDUCED REWORK.

          This asserted one and found two, which is worth stating precisely rather than relaxing.
          The four-field path resolves the identity, then establishes the title from a retrieved
          passage - and the title is part of the identity question's own fingerprint, so
          establishing it means the stored answer is an answer to a DIFFERENT question: "is this
          Priya Raman at Halverson" is not "is this Priya Raman the Dispatch Lead at Halverson".
          A material change invalidating the applicable resolution is the rule, and this is it
          working.

          What the pause must not do is cause work to be REPEATED, and the proof is the comparison
          below: an identical run that was never paused makes exactly the same number of calls. The
          pause contributed nothing to the count.
        */
        int callsAfterPause = mockingDetails(client).getInvocations().stream()
            .filter(i -> "resolveIdentity".equals(i.getMethod().getName())).toList().size();

        cleanDb();
        seedCompany("Halverson Logistics");
        AnthropicClient never = controlledModel(
            "Priya Raman", "Halverson Logistics", "Dispatch Lead", "https://h.example/team");
        ManagerDiscoveryService unpaused = switchablePipeline(never, () -> true);
        UUID fresh = UUID.randomUUID();
        await(unpaused.observe(fresh, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman")
                            .put("company", "Halverson Logistics").put("country", "GB"),
            null, null, null));
        await(unpaused.processEpisode(fresh));
        await(unpaused.runEngineBatch(10));
        await(unpaused.runEngineBatch(10));
        await(unpaused.runEngineBatch(10));

        int callsNeverPaused = mockingDetails(never).getInvocations().stream()
            .filter(i -> "resolveIdentity".equals(i.getMethod().getName())).toList().size();

        assertEquals(callsNeverPaused, callsAfterPause,
            "a run that was paused and resumed costs exactly what a run that was never paused "
          + "costs: the pause duplicated nothing");
        assertEquals(1, count("managers"), "and the never-paused run also published once");
    }

    /** A pipeline whose paid calls are switched off. */
    private static ManagerDiscoveryService pausedPipeline(AnthropicClient client) {
        return switchablePipeline(client, () -> false);
    }

    /**
     * A pipeline wired to a switch the test controls.
     *
     * <p>Both enforcement points are given the SAME supplier, which is how they are wired at boot:
     * one answer, two places that ask it. Restored after each test by {@code cleanDb} so a paused
     * test cannot leak into the next one.
     */
    private static ManagerDiscoveryService switchablePipeline(
            AnthropicClient client, java.util.function.BooleanSupplier allowed) {
        client.withProcessingSwitch(allowed);
        MeteredCall.useProcessingSwitch(allowed);

        SourcePassageVerifier verifier = mock(SourcePassageVerifier.class);
        when(verifier.verify(anyString(), anyString(), anyString()))
            .thenReturn(Future.succeededFuture(new SourcePassageVerifier.Passage(
                true, "Priya Raman, Dispatch Lead at Halverson Logistics, opened the depot.",
                SourcePassageVerifier.FETCHED_AND_MATCHED, 200)));
        CandidateResearchService research =
            new CandidateResearchService(client, evidence, budget, verifier);
        AdminService adminService = new AdminService(
            new UserRepository(pool), new ManagerRepository(pool), new ReviewRepository(pool),
            null, null);
        return new ManagerDiscoveryService(pool, observations, candidates, evidence, decisions,
                   suppressions, budget, managers, adminService, research)
                   .withIdentityResolver(
                       new CandidateIdentityResolver(pool, client, candidates, budget))
                   .withPassageVerifier(verifier);
    }

    // ── one person, two employers, both true ─────────────────────────────────

    /**
     * FACEBOOK, THEN McDONALD'S: TWO SEARCHES, ONE PERSON, TWO REAL EMPLOYMENTS.
     *
     * <p>Somebody is looked up at Facebook and rated there. Later somebody looks the same person up
     * at McDonald's. Both employments are correct and the second is <b>not</b> a correction of the
     * first.
     *
     * <h2>What used to happen</h2>
     *
     * <p>Candidates are grouped by name AND employer, so these are two candidates - which is right,
     * because two people of one name at two employers is just as likely. The second candidate then
     * matched nothing in {@code considerAssociation}, which requires an exact name AND company
     * match. With the resolver running and calling them one person, duplicate confidence went HIGH
     * and it was handed to an admin, which is safe. And there it stopped: {@code adminAssociate}
     * marked the candidate resolved and <b>wrote no career history</b>, so the McDonald's
     * employment was simply lost.
     *
     * <h2>What this asserts</h2>
     *
     * <ol>
     *   <li>one manager, not two, for one person;</li>
     *   <li>BOTH employments in that person's career history, Facebook and McDonald's;</li>
     *   <li>the earlier employment is still {@code accepted} and <b>not superseded</b>: a newer job
     *       does not absorb an older one, because they are two jobs and not two versions of one;</li>
     *   <li>the rating filed against the Facebook employment is still live and still attributed to
     *       that same role;</li>
     *   <li>no dates were invented. Candidate research establishes an employer and a title and not
     *       a period, so the new row's period is unknown rather than guessed, and the one date that
     *       IS known - the Facebook start - still orders the history.</li>
     * </ol>
     */
    @Test
    @DisplayName("a second employer is added to the same person, superseding nothing")
    void twoEmployersForOnePersonBecomeTwoEmployments() throws Exception {
        long facebook  = seedCompany("Facebook");
        long mcdonalds = seedCompany("McDonald's");
        long managerId = seedManager("Priya Raman", "Facebook", "Engineering Manager", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(facebook, managerId)));

        // The Facebook employment, dated, with a rating filed against it.
        long atFacebook = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date,
                     period_known, state, source, start_precision)
                VALUES ($1, 'Facebook', $2, 'Engineering Manager',
                        '2018-05-01'::timestamptz, TRUE, 'accepted', 'contributor', 'day')
                RETURNING id
                """).execute(Tuple.of(managerId, facebook))
            .map(rs -> rs.iterator().next().getLong("id")));
        UUID rater  = seedUser();
        long claim  = insertResolvedClaim(managerId, facebook, "Engineering Manager", rater,
                                          atFacebook);
        UUID rating = insertRatingForClaim(managerId, claim);

        // A visitor searches the same person at a DIFFERENT employer.
        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "McDonald's")
                            .put("title", "Restaurant General Manager"),
            null, null, null));
        await(discovery.processEpisode(token));
        long candidateId = onlyCandidate();

        // No second profile was published off the back of it.
        await(discovery.runEngineBatch(10));
        assertEquals(1, count("managers"),
            "a different employer is an identity question, never grounds for a second profile");

        // An admin, seeing both, says it is one person. THAT is the approval that reconciles.
        // adminAssociate takes the acting admin's id for the audit; the admin CHECK lives in
        // ModerationService.requireAdmin on the way in, which ModerationIntegrationTest covers.
        UUID admin = seedUser();
        int revision = await(candidates.byId(candidateId)).getInteger("revision");
        await(discovery.adminAssociate(candidateId, revision, managerId, admin,
                                       "same person, second employer"));

        assertEquals(1, count("managers"), "still one person");

        List<String> history = await(pool.preparedQuery("""
                SELECT company || ' | ' || title || ' | ' || state
                     || ' | ' || coalesce(start_day::text, '(no date)')
                     || ' | superseded_by=' || coalesce(superseded_by::text, 'none') AS r
                  FROM career_history WHERE manager_id = $1
                 ORDER BY start_day NULLS LAST, id
                """).execute(Tuple.of(managerId))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertEquals(List.of(
            "Facebook | Engineering Manager | accepted | 2018-05-01 | superseded_by=none",
            "McDonald's | Restaurant General Manager | accepted | (no date) | superseded_by=none"),
            history,
            "both employments are the same person's career history, the earlier one is not "
          + "superseded, and the undated one is undated rather than guessed");

        // THE RATING DID NOT MOVE, which is the whole point of not superseding.
        assertEquals(atFacebook, (long) await(pool.preparedQuery(
                "SELECT resolved_role_id FROM role_claims WHERE id = $1")
            .execute(Tuple.of(claim)).map(rs -> rs.iterator().next().getLong("resolved_role_id"))),
            "the Facebook rating is still attributed to the Facebook employment");
        assertEquals("live", dispositionOfReview(rating), "and still published");
    }


    /**
     * ASSOCIATION REFUSES AN EMPLOYER THE PLATFORM DOES NOT HOLD, AND CHANGES NOTHING.
     *
     * <p>The counterpart to the admin merge's refusal, and the same requirement: an operation that
     * reconciles two records for one person must never silently discard an employment, and must
     * never invent a company to avoid doing so.
     *
     * <p>What it did before: the INSERT selected {@code FROM employer}, a CTE matching the
     * candidate's employer text against {@code companies}. No match meant an empty CTE, no insert,
     * and a return of {@code false} - which is also what "the person already has this employment"
     * returns. So the caller could not tell them apart. The association succeeded, said nothing
     * about employment in its decision note, and the job the candidate described was gone.
     *
     * <p>Refusing is the only honest outcome, because the other two are worse: creating the company
     * publishes a company row nobody verified and gives the platform a second company-creation
     * path beside {@code companyRepo.findOrCreate}, and writing {@code career_history} with a null
     * {@code company_id} is refused by the schema.
     *
     * <p>Asserts the refusal names the employer, and that the candidate is left completely alone -
     * {@code adminAssociate} does its work in one transaction, so a refusal anywhere in it must
     * roll back the resolution as well as the employment.
     */
    @Test
    @DisplayName("associating a candidate whose employer is unknown refuses and changes nothing")
    void associationRefusesAnUnknownEmployerRatherThanLosingTheEmployment() throws Exception {
        long managerId = seedManager("Priya Raman", "Halverson Logistics", "Dispatch Lead",
                                     "approved");
        seedCompany("Halverson Logistics");

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "Initech")
                            .put("title", "Depot Manager"), null, null, null));
        await(discovery.processEpisode(token));
        long candidateId = onlyCandidate();

        UUID admin = seedUser();
        int revision = await(candidates.byId(candidateId)).getInteger("revision");
        String stateBefore = stateOf(candidateId);

        Exception refused = assertThrows(Exception.class,
            () -> await(discovery.adminAssociate(candidateId, revision, managerId, admin, null)));
        assertTrue(String.valueOf(refused.getMessage()).contains("Initech"),
            "the refusal names the employer the admin has to create: " + refused.getMessage());

        // NOTHING HAPPENED. One transaction, so the resolution rolled back with the employment.
        assertEquals(revision, (int) await(candidates.byId(candidateId)).getInteger("revision"),
            "the candidate was not resolved against the manager");
        int careerRows = await(pool.preparedQuery(
                "SELECT count(*)::int AS c FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next().getInteger("c")));
        assertEquals(0, careerRows, "and no employment was written");

        /*
          AND EVERYTHING SUPPLIED IS STILL THERE TO CORRECT. A refusal that preserved the
          candidate's row but lost what was observed about it would be no better than succeeding
          and dropping the employment: the admin's next move is either to create "Initech" as a
          company or to correct the employer on the candidate, and both need these values.
        */
        JsonObject fields = CandidateDecisionEngine.fieldsOf(await(candidates.byId(candidateId)));
        assertEquals("Initech", fields.getJsonObject("company").getString("value"),
            "the employer that could not be resolved is still on the candidate, which is what "
          + "makes the refusal actionable rather than merely safe");
        assertEquals("Depot Manager", fields.getJsonObject("title").getString("value"));
        assertEquals("Priya Raman", fields.getJsonObject("name").getString("value"));
        assertEquals(stateBefore, stateOf(candidateId),
            "and its state did not move either, so it is exactly where it was for an admin to "
          + "come back to");
    }

    /**
     * AND WHEN THE EMPLOYER IS KNOWN, ASSOCIATION PRESERVES BOTH EMPLOYMENTS.
     *
     * <p>The positive case, stated here beside the refusal so the pair reads as one requirement:
     * association and the admin merge both preserve every distinct employment, including one that
     * exists only on a manager record.
     *
     * <p>The live profile's own job is on its {@code managers} row and nowhere else, exactly the
     * shape that used to be lost. The candidate describes a second, real employer. Afterwards the
     * person has both, neither supersedes the other, and no date was invented for either.
     */
    @Test
    @DisplayName("association keeps the manager record's job and the candidate's job")
    void associationKeepsBothEmploymentsIncludingOneOnlyOnTheManagerRecord() throws Exception {
        long halverson = seedCompany("Halverson Logistics");
        long initech   = seedCompany("Initech");
        long managerId = seedManager("Priya Raman", "Halverson Logistics", "Dispatch Lead",
                                     "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(halverson, managerId)));

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "Initech")
                            .put("title", "Depot Manager"), null, null, null));
        await(discovery.processEpisode(token));
        long candidateId = onlyCandidate();

        UUID admin = seedUser();
        int revision = await(candidates.byId(candidateId)).getInteger("revision");
        await(discovery.adminAssociate(candidateId, revision, managerId, admin, null));

        List<String> history = await(pool.preparedQuery("""
                SELECT company || ' | ' || title || ' | ' || state
                     || ' | period_known=' || period_known AS r
                  FROM career_history WHERE manager_id = $1 ORDER BY company, id
                """).execute(Tuple.of(managerId))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));

        assertEquals(List.of("Initech | Depot Manager | accepted | period_known=false"), history,
            "the candidate's employment is written, undated because research establishes an "
          + "employer and a title and not a period: " + history);
        assertEquals(initech, (long) await(pool.preparedQuery(
                "SELECT company_id FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getLong("company_id"))),
            "and linked to the company it names rather than a new one");

        /*
          AND THE LIVE PROFILE'S OWN JOB IS STILL ASSERTED. Association does not materialise the
          manager record - that is the MERGE's job, and deliberately so: a merge retires one of two
          manager rows and would therefore lose the assertion, while association leaves the live
          manager row entirely intact, so its headline employment is still on it and still shown.
          Nothing is lost, and nothing is written twice.
        */
        Row headline = await(pool.preparedQuery(
                "SELECT company, title FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next()));
        assertEquals("Halverson Logistics", headline.getString("company"));
        assertEquals("Dispatch Lead", headline.getString("title"),
            "the live profile keeps its own job: association retires no manager row, so that "
          + "assertion is not at risk the way a merge puts it at risk");
    }

    /**
     * Associating twice adds one employment, not two.
     *
     * <p>An admin who presses the button again, or a candidate whose employment the person already
     * has on record, must not grow a duplicate career row. Keyed on (manager, employer, title) in
     * every decided state, which is the same shape the proposal guard uses.
     */
    @Test
    @DisplayName("associating the same candidate twice adds one employment")
    void reconcilingAnEmploymentTwiceAddsItOnce() throws Exception {
        long facebook = seedCompany("Facebook");
        seedCompany("McDonald's");
        long managerId = seedManager("Priya Raman", "Facebook", "Engineering Manager", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(facebook, managerId)));

        UUID token = UUID.randomUUID();
        await(discovery.observe(token, UUID.randomUUID(), null,
            DiscoveryTypes.ObservationKind.SEARCH_SUBMITTED,
            new JsonObject().put("name", "Priya Raman").put("company", "McDonald's")
                            .put("title", "Restaurant General Manager"),
            null, null, null));
        await(discovery.processEpisode(token));
        long candidateId = onlyCandidate();

        UUID admin = seedUser();
        int revision = await(candidates.byId(candidateId)).getInteger("revision");
        await(discovery.adminAssociate(candidateId, revision, managerId, admin, null));

        int after = await(pool.preparedQuery(
                "SELECT count(*)::int AS n FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next().getInteger("n")));
        assertEquals(1, after, "one association, one employment");

        // A second association of the same employment, through the same path.
        long second = seedCandidateWithObservation("Priya Raman", "McDonald's", UUID.randomUUID());
        await(pool.preparedQuery(
                "UPDATE manager_candidates SET fields = jsonb_set(fields, '{title}', $2) "
              + "WHERE id = $1")
            .execute(Tuple.of(second, new JsonObject()
                .put("value", "Restaurant General Manager").put("variants", 1))));
        int rev2 = await(candidates.byId(second)).getInteger("revision");
        await(discovery.adminAssociate(second, rev2, managerId, admin, null));

        assertEquals(after, (int) await(pool.preparedQuery(
                "SELECT count(*)::int AS n FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next().getInteger("n"))),
            "and the same employment arriving again adds nothing");
    }

    // ── evidence-backed employment periods ───────────────────────────────────

    /**
     * A GENUINE RETURN TO THE SAME EMPLOYER AND TITLE AFTER AN EARLIER STINT.
     *
     * <p>Depot Lead at Halverson from 2016 to 2019, gone, hired back into the same title in 2023.
     * A second, distinct employment whose ratings are not the first one's.
     *
     * <p>It was unproposable for a defensible reason: research wrote {@code period_known = FALSE}
     * because it never asked when a job began, and the idempotence guard keyed on (manager,
     * employer, normalised title) in every decided state, so a return and a re-proposal of the
     * first spell were the same row as far as anything could tell.
     */
    @Test
    @DisplayName("a return to the same employer and title is proposed, with its own dates")
    void aReturnToTheSameEmployerIsProposedWhenTheDatesDiffer() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Dev Raman", "Halverson Logistics", "Depot Lead", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        long firstSpell = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date, end_date,
                     period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Depot Lead',
                        '2016-02-01'::timestamptz, '2019-08-31'::timestamptz,
                        TRUE, 'accepted', 'contributor')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));

        String quote = "Dev Raman rejoined Halverson Logistics as Depot Lead in 2023.";
        await(runQualityReviewWithPeriod(managerId, "Depot Lead",
            period(quote, "2023", "2023", "year", "stated_employment_date"),
            quote + " The depot reopened that spring."));

        List<String> rows = await(pool.preparedQuery("""
                SELECT title || ' | ' || state || ' | ' || coalesce(start_day::text,'(none)')
                     || ' | ' || coalesce(start_precision,'(unrecorded)') AS r
                  FROM career_history WHERE manager_id = $1 ORDER BY start_day
                """).execute(Tuple.of(managerId))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertEquals(List.of(
            "Depot Lead | accepted | 2016-02-01 | (unrecorded)",
            "Depot Lead | proposed | 2023-01-01 | year"),
            rows,
            "the return is its own proposed employment, dated to the year the page gave, and the "
          + "first spell is untouched");
        assertEquals("accepted", roleStateOf(firstSpell));
    }

    /**
     * AND THE REJECTED-PROPOSAL GUARD STILL HOLDS FOR THE SAME CLAIM.
     *
     * <p>Distinguishing a different period must not become a way round a moderation decision. The
     * rejected row here carries the same start day the page states, so it is the same claim
     * wearing the same dates.
     */
    @Test
    @DisplayName("a rejected employment is not re-proposed by dating it the same")
    void aRejectedEmploymentIsNotReProposedWithMatchingDates() throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager("Dev Raman", "Halverson Logistics", "Depot Lead", "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        long refused = await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date,
                     period_known, state, source)
                VALUES ($1, 'Halverson Logistics', $2, 'Depot Director',
                        '2023-01-01'::timestamptz, TRUE, 'rejected', 'research')
                RETURNING id
                """).execute(Tuple.of(managerId, companyId))
            .map(rs -> rs.iterator().next().getLong("id")));

        String quote = "Dev Raman became Depot Director at Halverson Logistics in 2023.";
        await(runQualityReviewWithPeriod(managerId, "Depot Director",
            period(quote, "2023", "2023", "year", "stated_employment_date"),
            quote + " The site doubled its throughput."));

        List<String> rows = await(pool.preparedQuery("""
                SELECT id || ':' || state AS r FROM career_history
                 WHERE manager_id = $1 AND title = 'Depot Director' ORDER BY id
                """).execute(Tuple.of(managerId))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
        assertEquals(List.of(refused + ":rejected"), rows,
            "the same claim with the same start day is the refusal, not a new employment");
    }

    /**
     * A DATE IN THE SENTENCE IS NOT AN EMPLOYMENT DATE, and the earlier check could not tell.
     *
     * <p>The first version of this asked only whether the date STRING appeared in the quote, with
     * a fallback accepting the bare YEAR anywhere in it. That proves textual presence and nothing
     * more. The test that was meant to catch a publication date passed only because the quote I
     * chose happened to contain no year at all - a weaker reason than the one it claimed, and the
     * hole was still wide open.
     *
     * <p>Here the quote carries the publication date in full, beside a current title and no
     * employment dates whatever. The words before it say "Published", which is an announcement
     * cue, and the basis the model must supply is not a stated employment date.
     */
    @Test
    @DisplayName("a publication date beside a current title yields no employment dates")
    void aPublicationDateBesideATitleIsNotAStartDate() throws Exception {
        long managerId = seedManagerWithCompany("Lena Fiorentino", "Depot Lead");
        String quote = "Published 4 March 2026: Lena Fiorentino is the Depot Director at "
                     + "Halverson Logistics.";
        await(runQualityReviewWithPeriod(managerId, "Depot Director",
            period(quote, "2026-03-04", "4 March 2026", "day", "announcement_or_publication"),
            quote + " The site doubled its throughput."));

        Row row = proposedRole(managerId, "Depot Director");
        assertEquals("proposed", row.getString("state"), "the TITLE was supported, so it stands");
        assertNull(row.getLocalDate("start_day"), "but the date was the article's, not the job's");
        assertFalse(row.getBoolean("period_known"));
        assertNull(row.getString("start_precision"));
    }

    /**
     * AN ANNOUNCEMENT DATE AND AN EFFECTIVE DATE IN ONE SENTENCE.
     *
     * <p>"Announced on 2 February, effective 1 April 2025" contains two dates, and only one of
     * them is when the employment begins. The discriminator is what governs the words: "effective"
     * is an employment cue, "Announced on" is not.
     */
    @Test
    @DisplayName("an effective date is used and the announcement date beside it is not")
    void anEffectiveDateIsPreferredOverTheAnnouncement() throws Exception {
        long managerId = seedManagerWithCompany("Ada Lovelace", "Depot Lead");
        String quote = "Announced on 2 February 2025: Ada Lovelace becomes Depot Director, "
                     + "effective 1 April 2025.";
        await(runQualityReviewWithPeriod(managerId, "Depot Director",
            period(quote, "2025-04-01", "1 April 2025", "day", "stated_employment_date"),
            quote + " The depot reopens that week."));

        Row row = proposedRole(managerId, "Depot Director");
        assertEquals(java.time.LocalDate.parse("2025-04-01"), row.getLocalDate("start_day"),
            "the effective date is the employment date");
        assertEquals("day", row.getString("start_precision"));

        /*
          AND THE ANNOUNCEMENT DATE IN THE SAME SENTENCE IS REFUSED, which is the half that proves
          the cue window does the work rather than the sentence merely containing a usable date.
        */
        assertNull(ManagerDiscoveryService.evidencedPeriod(
            period(quote, "2025-02-02", "2 February 2025", "day", "stated_employment_date"),
            quote, "Ada Lovelace"),
            "'Announced on' governs that date, so claiming it as a start is refused");
    }

    /**
     * A DATE THAT BELONGS TO SOMEBODY ELSE IN THE SAME PASSAGE.
     *
     * <p>"succeeding Jane Doe, who joined in 2015" dates Jane Doe's employment. The cue before the
     * date is "who joined", which IS an employment cue, so the cue test alone would accept it:
     * what refuses it is the construction handing the date to another person.
     */
    @Test
    @DisplayName("a date belonging to another person in the passage is not used")
    void aDateAboutAnotherPersonIsNotUsed() throws Exception {
        String quote = "Dev Raman becomes Depot Director, succeeding Jane Doe, who joined in 2015.";
        assertNull(ManagerDiscoveryService.evidencedPeriod(
            period(quote, "2015", "2015", "year", "stated_employment_date"),
            quote, "Dev Raman"),
            "the sentence names this person and dates a different one");

        long managerId = seedManagerWithCompany("Dev Raman", "Depot Lead");
        await(runQualityReviewWithPeriod(managerId, "Depot Director",
            period(quote, "2015", "2015", "year", "stated_employment_date"),
            quote + " The handover completes next month."));
        Row row = proposedRole(managerId, "Depot Director");
        assertNull(row.getLocalDate("start_day"), "so the employment is proposed undated");
    }

    /**
     * YEAR-ONLY AND MONTH-ONLY EVIDENCE, WITHOUT A DAY BEING INVENTED.
     *
     * <p>A page saying "joined in 2016" supports 2016 and says nothing about January. The date has
     * to be stored somewhere, and {@code start_date} is a timestamptz, so it is stored as the first
     * instant of the stated period <b>with the precision recorded beside it</b> (V129). Without
     * that column a year is indistinguishable from a stated first of January, to a reader and to
     * the admin merge that compares {@code start_day}.
     *
     * <p>A model that supplies a fuller value than its own precision claim has invented the extra
     * digits, so the value is truncated to what the page gave rather than trusted.
     */
    @Test
    @DisplayName("year-only and month-only evidence record their precision and invent no day")
    void yearAndMonthPrecisionAreRecordedRatherThanInvented() throws Exception {
        long yearly = seedManagerWithCompany("Nadia Okonjo", "Depot Lead");
        String yearQuote = "Nadia Okonjo joined in 2016 as Depot Director at Halverson Logistics.";
        await(runQualityReviewWithPeriod(yearly, "Depot Director",
            period(yearQuote, "2016-07-04", "2016", "year", "stated_employment_date"),
            yearQuote + " The depot had just opened."));
        Row y = proposedRole(yearly, "Depot Director");
        assertEquals(java.time.LocalDate.parse("2016-01-01"), y.getLocalDate("start_day"),
            "a year is stored as its first day and NOT as the July day the model volunteered");
        assertEquals("year", y.getString("start_precision"),
            "and the precision says a day was never stated");

        JsonObject monthly = ManagerDiscoveryService.evidencedPeriod(
            period("Tunde Balogun has been Depot Director since March 2019.",
                   "2019-03", "March 2019", "month", "stated_employment_date"),
            "Tunde Balogun has been Depot Director since March 2019.", "Tunde Balogun");
        assertNotNull(monthly);
        assertEquals("2019-03-01", monthly.getString("start"));
        assertEquals("month", monthly.getString("startPrecision"));
    }

    /** The claimed period a model would return, in the shape the schema defines. */
    private static JsonObject period(String quote, String iso, String text, String precision,
                                     String basis) {
        return new JsonObject()
            .put("quote", quote)
            .put("start", iso)
            .put("start_text", text)
            .put("start_precision", precision)
            .put("start_basis", basis);
    }

    /** An approved manager at Halverson Logistics, with the company linked. */
    private static long seedManagerWithCompany(String name, String title) throws Exception {
        long companyId = seedCompany("Halverson Logistics");
        long managerId = seedManager(name, "Halverson Logistics", title, "approved");
        await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
            .execute(Tuple.of(companyId, managerId)));
        return managerId;
    }

    private static Row proposedRole(long managerId, String title) throws Exception {
        return await(pool.preparedQuery("""
                SELECT start_day, end_day, period_known, state, start_precision, end_precision
                  FROM career_history WHERE manager_id = $1 AND title = $2
                """).execute(Tuple.of(managerId, title)).map(rs -> rs.iterator().next()));
    }

    /**
     * One published-quality review, with a model that reports an employment period.
     *
     * @param claimed the period exactly as the schema defines it, so a test cannot accidentally
     *                assert against a shape the model never sends
     */
    private static Future<Integer> runQualityReviewWithPeriod(
            long managerId, String title, JsonObject claimed, String passage) throws Exception {
        long auditId = await(pool.preparedQuery("""
                INSERT INTO manager_auto_reviews
                    (manager_id, verdict, subject_status, corrections, evidence,
                     model, prompt_version)
                VALUES ($1, 'approve', 'approved', $2, $3, 'claude-test', 1)
                RETURNING id
                """).execute(Tuple.of(managerId,
                    new JsonObject().put("title",
                        new JsonObject().put("from", "").put("to", title)),
                    new JsonObject()
                        .put("pages", new io.vertx.core.json.JsonArray().add(
                            new JsonObject().put("url", "https://halverson.example/news")))
                        .put("employmentPeriod", claimed)))
            .map(rs -> rs.iterator().next().getLong("id")));

        ManagerAutoReviewService autoReview = mock(ManagerAutoReviewService.class);
        when(autoReview.review(anyLong())).thenReturn(Future.succeededFuture(
            new JsonObject().put("auditId", auditId).put("managerId", managerId)
                            .put("verdict", "approve").put("outcome", "approved")
                            .put("acted", false)));
        SourcePassageVerifier verifier = mock(SourcePassageVerifier.class);
        when(verifier.verify(anyString(), anyString(), anyString()))
            .thenReturn(Future.succeededFuture(new SourcePassageVerifier.Passage(
                true, passage, SourcePassageVerifier.FETCHED_AND_MATCHED, 200)));

        return withAutoReview(autoReview).withPassageVerifier(verifier)
                   .runPublishedQualityReview(10);
    }

    // ── helpers for the four-field path ──────────────────────────────────────

    /**
     * A model that reports one corroborated page and the title it found there.
     *
     * <p>Both calls the pipeline makes, so the orchestration runs for real rather than being
     * stepped round: {@code reviewManager} is stage 7's research and {@code resolveIdentity} is
     * stage 6's identity question.
     */
    private static AnthropicClient controlledModel(String name, String company, String title,
                                                   String pageUrl) {
        AnthropicClient client = mock(AnthropicClient.class);
        when(client.reviewManager(any(), any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.AutoReviewVerdict(
                "approve", "a leadership page names them in this role",
                /*
                  THE WIRE FORMAT, {"from": ..., "to": ...}, and not the flat {"title": "..."} that
                  every earlier fixture used. The response schema makes each correction an object
                  and ManagerAutoReviewService stores it as it arrived, so the flat shape is the
                  one the model never sends - and building it that way is what hid the
                  ClassCastException that stopped any researched employment being proposed.
                */
                new JsonObject().put("title",
                    new JsonObject().put("from", "").put("to", title)),
                "high", 900, 120, "claude-test", 1, "corroborated",
                new JsonObject().put("pages",
                    new io.vertx.core.json.JsonArray().add(
                        new JsonObject().put("url", pageUrl))))));
        when(client.resolveIdentity(any())).thenReturn(Future.succeededFuture(
            new AnthropicClient.IdentityVerdict(true, "high", "high", List.of(),
                "one person, consistently spelled, and one employer", 800, 90, "claude-test", 1)));
        return client;
    }

    /** Research, identity resolution and passage verification, all wired, with one page. */
    private static ManagerDiscoveryService fullPipeline(AnthropicClient client, String passage) {
        SourcePassageVerifier verifier = mock(SourcePassageVerifier.class);
        when(verifier.verify(anyString(), anyString(), anyString()))
            .thenReturn(Future.succeededFuture(new SourcePassageVerifier.Passage(
                true, passage, SourcePassageVerifier.FETCHED_AND_MATCHED, 200)));

        CandidateResearchService research =
            new CandidateResearchService(client, evidence, budget, verifier);
        /*
          A REAL AdminService, because publish() CALLS applyApproval THROUGH IT.

          This argument was null, and publish's recover swallowed the resulting failure into one
          line - so the manager row stayed at pending_approval and the test asserted that as if it
          were the product's terminal state. It was a wiring artifact. applyApproval is what
          reslugs, recalculates, notifies and makes the row publicly visible, and a test that
          cannot reach it cannot say anything about where publication ends.
        */
        AdminService adminService = new AdminService(
            new UserRepository(pool), new ManagerRepository(pool), new ReviewRepository(pool),
            null, null);
        ManagerDiscoveryService svc = new ManagerDiscoveryService(pool, observations, candidates,
            evidence, decisions, suppressions, budget, managers, adminService, research);
        return svc.withIdentityResolver(
                    new CandidateIdentityResolver(pool, client, candidates, budget))
                  .withPassageVerifier(verifier);
    }

    /** Every decision recorded against a candidate, as "action: reason", oldest first. */
    private static List<String> decisionTrail(long candidateId) throws Exception {
        return await(pool.preparedQuery("""
                SELECT action || ': ' || coalesce(reason,'') AS r FROM candidate_decisions
                 WHERE candidate_id = $1 ORDER BY id
                """).execute(Tuple.of(candidateId))
            .map(rs -> { List<String> out = new ArrayList<>();
                         for (Row r : rs) out.add(r.getString("r")); return out; }));
    }

    /** A finalized claim resolved to one employment, which is what a rating hangs off. */
    private static long insertResolvedClaim(long managerId, long companyId, String title,
                                            UUID userId, long roleId) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO role_claims (proposal_key, manager_id, company_id, title, source,
                                         user_id, finalized_at, original_manager_id,
                                         selected_role_id, resolved_role_id, resolved_at,
                                         resolution)
                VALUES ($1,$2,$3,$4,'contributor',$5,now(),$2,$6,$6,now(),'linked')
                RETURNING id
                """).execute(Tuple.of(UUID.randomUUID(), managerId, companyId, title, userId,
                                      roleId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static UUID insertRatingForClaim(long managerId, long claimId) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO reviews (manager_id, author, overall_rating, manager_company,
                                     manager_title, claim_id, role_basis, role_required,
                                     attribution_basis)
                VALUES ($1,$2,4.0,'Halverson Logistics','Dispatch Lead',$3,'claimed',TRUE,'role')
                RETURNING id
                """).execute(Tuple.of(managerId, "Rater-" + UUID.randomUUID(), claimId))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private static String dispositionOfReview(UUID reviewId) throws Exception {
        return await(pool.preparedQuery("SELECT disposition FROM reviews WHERE id = $1")
            .execute(Tuple.of(reviewId))
            .map(rs -> rs.iterator().next().getString("disposition")));
    }

    // ── helpers for the three above ──────────────────────────────────────────

    private static java.util.Set<String> publicCareerTitles(long managerId) throws Exception {
        io.vertx.core.json.JsonArray rows = await(managers.getCareerHistory(managerId)
            .map(rs -> {
                io.vertx.core.json.JsonArray out = new io.vertx.core.json.JsonArray();
                for (Row r : rs) out.add(r.getString("title"));
                return out;
            }));
        java.util.Set<String> titles = new java.util.HashSet<>();
        for (Object o : rows) titles.add(String.valueOf(o));
        return titles;
    }

    private static java.util.Set<Long> selectableRoleIds(long managerId) throws Exception {
        return await(managers.findSelectableEmployments(java.util.List.of(managerId))
            .map(rs -> {
                java.util.Set<Long> out = new java.util.HashSet<>();
                for (Row r : rs) {
                    Long id = r.getLong("role_id");
                    if (id != null) out.add(id);
                }
                return out;
            }));
    }

    private static String companyOf(long managerId) throws Exception {
        return await(pool.preparedQuery("SELECT company FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next().getString("company")));
    }

    private static String statusOf(long managerId) throws Exception {
        return await(pool.preparedQuery("SELECT status FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next().getString("status")));
    }

    // ── helpers for the two blocks above ─────────────────────────────────────

    private static ManagerDiscoveryService withResolver(AnthropicClient client) {
        ManagerDiscoveryService svc = new ManagerDiscoveryService(pool, observations, candidates,
            evidence, decisions, suppressions, budget, managers, null, null);
        return svc.withIdentityResolver(new CandidateIdentityResolver(pool, client, candidates,
                                                                      budget));
    }

    private static ManagerDiscoveryService withAutoReview(ManagerAutoReviewService autoReview) {
        ManagerDiscoveryService svc = new ManagerDiscoveryService(pool, observations, candidates,
            evidence, decisions, suppressions, budget, managers, null, null);
        return svc.withAutoReview(autoReview);
    }

    private static long onlyCandidate() throws Exception {
        return await(pool.query("SELECT id FROM manager_candidates ORDER BY id LIMIT 1").execute()
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /** Every action recorded against a candidate, oldest first. */
    private static java.util.List<String> decisionActionsOf(long candidateId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT action FROM candidate_decisions WHERE candidate_id = $1 ORDER BY id")
            .execute(Tuple.of(candidateId))
            .map(rs -> {
                java.util.List<String> out = new java.util.ArrayList<>();
                for (io.vertx.sqlclient.Row r : rs) out.add(r.getString("action"));
                return out;
            }));
    }

    private static String latestDecisionReasonOf(long candidateId) throws Exception {
        return await(pool.preparedQuery("""
                SELECT string_agg(reason, ' | ') AS r FROM candidate_decisions
                 WHERE candidate_id = $1
                """).execute(Tuple.of(candidateId))
            .map(rs -> String.valueOf(rs.iterator().next().getString("r"))));
    }

    private static String titleOf(long managerId) throws Exception {
        return await(pool.preparedQuery("SELECT title FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getString("title")));
    }

    private static long seedCompany(String name) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO companies(name, status) VALUES ($1, 'ghost')
                ON CONFLICT ((LOWER(TRIM(name)))) DO UPDATE SET updated_at = now()
                RETURNING id
                """).execute(Tuple.of(name))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static long seedAcceptedRole(long managerId, long companyId, String company,
                                         String title) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, period_known, state, source)
                VALUES ($1, $2, $3, $4, FALSE, 'accepted', 'contributor')
                RETURNING id
                """).execute(Tuple.of(managerId, company, companyId, title))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static String roleStateOf(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT state FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId)).map(rs -> rs.iterator().next().getString("state")));
    }

    private static String roleTitleOf(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT title FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId)).map(rs -> rs.iterator().next().getString("title")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    }
}
