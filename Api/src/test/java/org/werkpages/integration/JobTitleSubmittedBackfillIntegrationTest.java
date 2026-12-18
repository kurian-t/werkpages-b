package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V138's backfill of {@code title_submitted}, against data that looks like production's.
 *
 * <h2>Why this test exists and why it is shaped like this</h2>
 *
 * <p>Every other migration test in this suite builds a database from V1 in one go, so V138's
 * backfill runs over empty cleanup logs and reports zero recovered. On the real database those logs
 * hold thousands of rows, so the branch that matters had never been executed anywhere.
 *
 * <p>This migrates to <b>137 only</b>, seeds managers and all three cleanup logs the way three
 * earlier passes left them, and then migrates to 138. That is the actual historical shape:
 * {@code managers.title} already holds the housed text, and the log holds what it replaced.
 *
 * <h2>What NULL means afterwards, which is narrower than it looks</h2>
 *
 * <p>A null is <b>unknown</b>, never "unchanged". V120 houses a title on INSERT and records
 * nothing, so a row written after V120 may have been rewritten with no trace of what was typed.
 * The logs cover only the one-off backfills those three migrations performed over the rows that
 * existed when each of them ran. {@link #aRowNoPassEverTouchedKeepsNull} asserts the null; it
 * deliberately does not assert that the stored title was what somebody typed, because that is not
 * knowable.
 */
@Testcontainers
class JobTitleSubmittedBackfillIntegrationTest {

    /*
      EMPTY, not the migrated template. databaseFor clones a database that is already at head, so
      Flyway's target("137") would find the history complete and do nothing - and the seed rows
      would then be written through V138's own trigger, which is exactly the thing under test
      populating its own fixture. The first run of this class failed that way on all eight
      assertions, with title_submitted equal to the stored title even for the row no pass ever
      touched.
    */
    static SharedPostgres.Db postgres =
        SharedPostgres.emptyDatabaseFor(JobTitleSubmittedBackfillIntegrationTest.class);

    static Pool pool;

    static long inV119Only;
    static long inV119AndV120;
    static long inV120Only;
    static long inV137Only;
    static long inNoLog;
    static UUID interviewInV120;

    @BeforeAll
    static void migrateSeedAndFinish() throws Exception {
        /* 1. Everything up to and including V137, which is where production is heading. */
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .target(org.flywaydb.core.api.MigrationVersion.fromVersion("137"))
            .load()
            .migrate();

        pool = PgPool.pool(new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(5));

        /*
          2. The rows as the three passes left them. managers.title carries the HOUSED text, which
             is what V120's trigger would have written, and the log carries what it replaced.
        */
        inV119Only    = insertManager("Vice President of Sales");
        inV119AndV120 = insertManager("Senior Engineering Manager");
        inV120Only    = insertManager("Chief Executive Officer");
        inV137Only    = insertManager("General Manager");
        inNoLog       = insertManager("Head Nurse");

        logV119("manager", inV119Only,    "VP Sales",      "Vice President of Sales");
        /*
          THE ORDERING CASE. V119 ran, then V120 ran over its output, so this row appears twice and
          only V119's entry is close to what was typed. The backfill takes the earliest.
        */
        logV119("manager", inV119AndV120, "Sr Eng Mgr",    "Senior Engineering Manager");
        logV120("manager", inV119AndV120, "senior engineering manager",
                                          "Senior Engineering Manager");
        logV120("manager", inV120Only,    "ceo",           "Chief Executive Officer");
        logV137("manager", inV137Only,    "General Manger", "General Manager");

        long companyId = insertCompany();
        interviewInV120 = insertInterview(companyId, "Software Engineer");
        logV120("interview_review", interviewInV120, "software enginer", "Software Engineer");

        /* 3. And now the migration under test. */
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void recoversTheOriginalFromTheV119Log() throws Exception {
        assertEquals("VP Sales", submittedOf(inV119Only));
        assertEquals("Vice President of Sales", titleOf(inV119Only),
            "the stored title is untouched; only the new column is written");
    }

    @Test
    void takesTheEarliestOriginalWhenTwoPassesRewroteTheSameRow() throws Exception {
        /*
          V119 ran before V120, so V119's old_title is the closer of the two to what was typed.
          Taking V120's would record one machine's output as a person's input.
        */
        assertEquals("Sr Eng Mgr", submittedOf(inV119AndV120));
    }

    @Test
    void recoversTheOriginalFromTheV120Log() throws Exception {
        assertEquals("ceo", submittedOf(inV120Only));
    }

    @Test
    void recoversTheOriginalFromTheV137Log() throws Exception {
        assertEquals("General Manger", submittedOf(inV137Only));
    }

    @Test
    void recoversTheOriginalForAnInterviewRole() throws Exception {
        assertEquals("software enginer", await(pool.preparedQuery(
                "SELECT role_category_submitted AS s FROM interview_reviews WHERE id = $1")
            .execute(Tuple.of(interviewInV120))
            .map(rs -> rs.iterator().next().getString("s"))));
    }

    @Test
    void aRowNoPassEverTouchedKeepsNull() throws Exception {
        /*
          NULL IS "UNKNOWN", NOT "UNCHANGED". There is deliberately no assertion here that
          "Head Nurse" is what somebody typed. V120 houses on insert and records nothing, so a row
          outside every log may have been rewritten without a trace, and claiming otherwise is the
          exact wrong reading this column exists to prevent.
        */
        assertNull(submittedOf(inNoLog));
    }

    @Test
    void theBackfillDoesNotRehouseTheOriginalItRecovers() throws Exception {
        /*
          "VP Sales" and "ceo" are spellings house_job_title would rewrite on sight. They survive
          because the backfill updates title_submitted only, and the housing trigger is BEFORE
          UPDATE OF title. If somebody ever widens that trigger, these two assertions fail and say
          why.
        */
        assertEquals("VP Sales", submittedOf(inV119Only));
        assertEquals("ceo",      submittedOf(inV120Only));
    }

    @Test
    void theOriginalIsNotConfusedWithTheHousedTitle() throws Exception {
        /* Every recovered row differs from its stored title, which is the point of recovering it. */
        for (long id : new long[] { inV119Only, inV119AndV120, inV120Only, inV137Only }) {
            assertNotEquals(titleOf(id), submittedOf(id),
                "row " + id + " recovered an original identical to its stored title");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static void logV119(String source, Object rowId, String oldT, String newT)
            throws Exception {
        insertLog("job_title_cleanup_v119", source, rowId, oldT, newT);
    }

    private static void logV120(String source, Object rowId, String oldT, String newT)
            throws Exception {
        insertLog("job_title_cleanup_v120", source, rowId, oldT, newT);
    }

    private static void logV137(String source, Object rowId, String oldT, String newT)
            throws Exception {
        insertLog("job_title_typo_cleanup_v137", source, rowId, oldT, newT);
    }

    private static void insertLog(String table, String source, Object rowId,
                                  String oldT, String newT) throws Exception {
        await(pool.preparedQuery(
                "INSERT INTO " + table + " (source, row_id, old_title, new_title) "
              + "VALUES ($1,$2,$3,$4)")
            .execute(Tuple.of(source, String.valueOf(rowId), oldT, newT)));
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

    private static long insertCompany() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return await(pool.preparedQuery(
                "INSERT INTO companies(name, slug, status) VALUES ($1,$2,'approved') RETURNING id")
            .execute(Tuple.of("Co " + suffix, "co-" + suffix))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static UUID insertInterview(long companyId, String role) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UUID userId = await(pool.preparedQuery("""
                INSERT INTO users(auth0_id, email, username, first_name, last_name)
                VALUES ($1,$2,$3,'Test','User') RETURNING id
                """)
            .execute(Tuple.of("auth0|" + suffix, suffix + "@test.com", "user" + suffix))
            .map(rs -> rs.iterator().next().getUUID("id")));

        return await(pool.preparedQuery("""
                INSERT INTO interview_reviews
                    (company_id, user_id, overall_rating, outcome, interview_year, role_category)
                VALUES ($1,$2,4.0,'offer',2025,$3) RETURNING id
                """)
            .execute(Tuple.of(companyId, userId, role))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private static String titleOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("title")));
    }

    private static String submittedOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title_submitted FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("title_submitted")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
