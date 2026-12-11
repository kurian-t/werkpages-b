package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.*;
import org.werkpages.service.ManagerService;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WHICH JOBS A REVIEW FORM MAY OFFER, for a manager the contributor has already opened.
 *
 * <p><b>What was broken.</b> The review form on a manager's profile asked for the title and the
 * employer as FREE TEXT, and offered a role dropdown only when {@code manager.careerHistory} held
 * MORE THAN ONE entry. So on the ordinary profile - one job, or a search-created manager with no
 * employment record at all - there was no way to say which job the opinion was about, and no way
 * to say the job was missing. The rating carried a remembered string, and
 * {@code legacy_rating_employer} was left to match that string back to an employer by name.
 *
 * <p><b>Why the career editor's endpoint could not be reused.</b> {@code GET
 * /api/managers/:id/employments} returns rows that exist in {@code career_history}. A
 * search-created manager has none, so it answers "nothing" for exactly the profiles where a
 * contributor most needs something to pick. {@code findSelectableEmployments} adds the manager's
 * own current job as a row with a null {@code role_id}, and that synthetic row is the whole reason
 * this read exists separately.
 *
 * <p>These tests are about the SHAPE and the FILTERING, because that is what a picker depends on:
 * a row it cannot send, a row it must warn about, and a row it must not show at all.
 */
@Testcontainers
class SelectableEmploymentsIntegrationTest {

    /* ONE shared container per image, one database per class. See SharedPostgres. */
    static SharedPostgres.Db postgres = SharedPostgres.databaseFor(SelectableEmploymentsIntegrationTest.class);

    static Pool pool;
    static ManagerService service;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")   // Werkpages owns the migration stream
            .load().migrate();

        PgConnectOptions opts = new PgConnectOptions()
            .setHost(postgres.getHost()).setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername()).setPassword(postgres.getPassword());

        pool    = PgPool.pool(opts, new PoolOptions().setMaxSize(5));
        service = new ManagerService(new ManagerRepository(pool), new ReviewRepository(pool),
                                     new UserRepository(pool), new EditRepository(pool),
                                     new ReportRepository(pool), pool);
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (pool != null) pool.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE managers, companies, users, career_history, reviews CASCADE").execute());
    }

    // ── the case that made the feature look absent ─────────────────────────────

    @Test
    @DisplayName("a manager with NO employment record still offers their current job")
    void currentJobIsOfferedWithoutACareerRow() throws Exception {
        long id = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "ghost");

        JsonArray out = employments(id);

        /*
          THE REGRESSION THIS NAMES. The old dropdown required careerHistory.length > 1 and the
          career editor's endpoint requires a career_history row, so both answered "nothing" here.
          A form with nothing to pick is why somebody could look at this and conclude the whole
          feature had never been built.
        */
        assertEquals(1, out.size(), "the manager's own current job must be offered");
        JsonObject e = out.getJsonObject(0);
        assertNull(e.getLong("roleId"), "there is no employment record, so there is no id");
        assertFalse(e.getBoolean("selectable"),
            "nothing for a claim to resolve to, so it must not be sent as a selection");
        assertTrue(e.getBoolean("isCurrentRoleWithoutRecord"),
            "the client needs this to route the choice into the add-the-job path");
        assertEquals("Manager", e.getString("title"));
        assertEquals("Avgtest Co", e.getString("company"));
    }

    @Test
    @DisplayName("one accepted employment is offered, and is selectable")
    void singleAcceptedEmploymentIsSelectable() throws Exception {
        long id = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "ghost");
        long roleId = insertCareer(id, "Avgtest Co", "Director of Operations", "accepted", "contributor");

        JsonObject e = onlyFor(id, roleId);

        assertTrue(e.getBoolean("selectable"), "an accepted employment is a real choice");
        assertEquals("accepted", e.getString("state"));
        assertEquals("Director of Operations", e.getString("title"));
    }

    // ── what the picker has to warn about, and what it must never show ────────

    @Test
    @DisplayName("a proposed employment is offered but still reads as proposed")
    void proposedEmploymentIsOfferedAndMarked() throws Exception {
        long id = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "ghost");
        long roleId = insertCareer(id, "Avgtest Co", "Regional Lead", "proposed", "contributor");

        JsonObject e = onlyFor(id, roleId);

        /*
          Offered, because somebody proposed this job and may well be the person rating it. Marked,
          because the rating attaches to an employment nobody has accepted yet and the form has to
          say so BEFORE the scores are filled in: "held for review" arriving afterwards reads as
          rejection.
        */
        assertEquals("proposed", e.getString("state"));
        assertTrue(e.getBoolean("selectable"));
    }

    @Test
    @DisplayName("rejected and superseded employments are not offered as career records")
    void withdrawnEmploymentsAreNotOffered() throws Exception {
        long id = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "ghost");
        long keep = insertCareer(id, "Avgtest Co", "Director of Operations", "accepted", "contributor");
        long refused = insertCareer(id, "Avgtest Co", "Rejected Title", "rejected", "contributor");
        long gone = insertCareer(id, "Avgtest Co", "Absorbed Title", "accepted", "contributor");
        // career_superseded_points: state = 'superseded' exactly when superseded_by is set.
        await(pool.preparedQuery(
                "UPDATE career_history SET state = 'superseded', superseded_by = $2 WHERE id = $1")
            .execute(Tuple.of(gone, keep)));

        JsonArray out = employments(id);

        /*
          WHAT THIS TEST ASSERTS, AND WHAT IT USED TO.

          It read `assertEquals(1, out.size())`, and that stopped being the contract when the
          UNION ALL branch was added to findSelectableEmployments: the manager's own current role
          has no career_history row - createAutoApproved, createSearchPending and
          createCapturedDraft write none - and is returned with a null roleId so the client can
          route the choice into the add-the-job path. Dana is a ghost at "Avgtest Co" as
          "Manager", which no career row matches, so there are TWO entries here and always should
          have been. Two other tests in this file assert that branch directly.

          Counting rows was never what this test was for. It is about which CAREER RECORDS may be
          offered, so that is what it now asserts, by id:

            * the rejected row is absent - offering an employment a moderator refused is the
              reuse that quietly undid a rejection;
            * the superseded row is absent - it is the SAME EMPLOYMENT as `keep`, and offering
              both would show one job twice, which is the duplicate a merge-driven supersession
              had just removed;
            * the surviving row is present and selectable;
            * the manager-record row is present, with a null roleId and not selectable.

          Absent from the PICKER is not unrateable. A selection naming the superseded row is
          redirected to surviving_role() rather than refused - see
          supersededSelectionIsRedirectedToItsSurvivor in RoleClaimIntegrationTest and V127.
        */
        java.util.Set<Long> offeredRoleIds = new java.util.HashSet<>();
        int withoutARecord = 0;
        for (int i = 0; i < out.size(); i++) {
            JsonObject e = out.getJsonObject(i);
            Long roleId = e.getLong("roleId");
            if (roleId == null) {
                withoutARecord++;
                assertTrue(e.getBoolean("isCurrentRoleWithoutRecord"),
                    "a null roleId is the manager record's own employment");
                assertFalse(e.getBoolean("selectable"),
                    "there is nothing for a claim to resolve to, so it is not a selection");
            } else {
                offeredRoleIds.add(roleId);
            }
        }

        assertEquals(java.util.Set.of(keep), offeredRoleIds,
            "only the surviving accepted employment may be offered as a career record");
        assertFalse(offeredRoleIds.contains(refused), "a moderator refused this one");
        assertFalse(offeredRoleIds.contains(gone), "this is the same job as the survivor");
        assertEquals(1, withoutARecord,
            "the manager's own current role at Avgtest Co has no career row, so it is offered "
          + "unselectable rather than hidden");
    }

    // ── the forward hook ─────────────────────────────────────────────────────

    @Test
    @DisplayName("the employment carries where it came from")
    void sourceIsCarried() throws Exception {
        long id = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "ghost");
        long roleId = insertCareer(id, "Avgtest Co", "Director of Operations", "accepted", "contributor");

        assertEquals("contributor", onlyFor(id, roleId).getString("source"),
            "a client that cannot see source cannot tell a person's account of a job from a "
            + "record written by something else");

        /*
          And the synthetic row says 'import', matching what materialiseManagerRecordEmployment
          writes when it turns the same assertion into a real row - so the value does not change
          under somebody just because the row became real.
        */
        long bare = seedManager("Ray Oyelaran", "Bareco", "Supervisor", "ghost");
        assertEquals("import", employments(bare).getJsonObject(0).getString("source"));
    }

    @Test
    @DisplayName("another manager's employments are never mixed in")
    void scopedToTheOneManager() throws Exception {
        long mine   = seedManager("Dana Whitfield", "Avgtest Co", "Manager", "ghost");
        long theirs = seedManager("Other Person", "Avgtest Co", "Manager", "ghost");
        insertCareer(mine,   "Avgtest Co", "Mine",   "accepted", "contributor");
        insertCareer(theirs, "Avgtest Co", "Theirs", "accepted", "contributor");

        JsonArray out = employments(mine);
        for (int i = 0; i < out.size(); i++) {
            assertNotEquals("Theirs", out.getJsonObject(i).getString("title"),
                "findSelectableEmployments takes a LIST of manager ids, so a caller passing one "
                + "must still get exactly one manager's jobs back");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private JsonArray employments(long managerId) throws Exception {
        JsonObject body = await(service.employmentsForManager(managerId));
        assertEquals(managerId, body.getLong("managerId"));
        return body.getJsonArray("employments");
    }

    /** The one employment with this role id, failing with a readable message when it is absent. */
    private JsonObject onlyFor(long managerId, long roleId) throws Exception {
        JsonArray out = employments(managerId);
        for (int i = 0; i < out.size(); i++) {
            JsonObject e = out.getJsonObject(i);
            if (e.getLong("roleId") != null && e.getLong("roleId") == roleId) return e;
        }
        return fail("no employment with roleId " + roleId + " in " + out.encode());
    }

    private long seedCompany(String name) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO companies (name, status) VALUES ($1, 'ghost')
                ON CONFLICT ((LOWER(TRIM(name)))) DO UPDATE SET updated_at = now()
                RETURNING id
                """).execute(Tuple.of(name))).iterator().next().getLong("id");
    }

    private long seedManager(String name, String company, String title, String approval)
            throws Exception {
        long companyId = seedCompany(company);
        Row r = await(pool.preparedQuery("""
                INSERT INTO managers (name, company, company_id, title, status, approval_status,
                                      country, slug, created_at, updated_at)
                VALUES ($1, $2, $3, $4, 'active', $5, 'Canada',
                        lower(regexp_replace($1 || '-' || $2, '[^a-zA-Z0-9]+', '-', 'g')), now(), now())
                RETURNING id
                """).execute(Tuple.of(name, company, companyId, title, approval))).iterator().next();
        return r.getLong("id");
    }

    private long insertCareer(long managerId, String company, String title,
                              String state, String source) throws Exception {
        long companyId = seedCompany(company);
        Row r = await(pool.preparedQuery("""
                INSERT INTO career_history (manager_id, company, company_id, title,
                                            start_date, period_known, state, source)
                VALUES ($1, $2, $3, $4, now(), FALSE, $5, $6)
                RETURNING id
                """).execute(Tuple.of(managerId, company, companyId, title, state, source)))
            .iterator().next();
        return r.getLong("id");
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    }
}
