package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.werkpages.repository.CompanyRepository;
import org.werkpages.repository.ConfidenceRepository;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.ProofChallengeRepository;
import org.werkpages.repository.ReviewRepository;
import org.werkpages.repository.RoleAliasRepository;
import org.werkpages.service.MaintenanceSweep;
import org.werkpages.service.RoleService;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The daily housekeeping: that it does its work, and that it ever starts.
 *
 * <p>The second half is the one that mattered. This was scheduled with the one-argument
 * {@code setPeriodic(86_400_000L, ...)}, which fires for the first time a <b>full period</b> after
 * boot. Every deploy restarts the process and resets that timer, so on a service deployed more
 * than once a day the sweep never ran - for as long as it had existed. Soft-deleted reviews were
 * never restored, expired placeholders were never cleared, and nothing anywhere reported it,
 * because a timer that has not fired looks exactly like a timer with nothing to do.
 */
@Testcontainers
class MaintenanceSweepIntegrationTest {

    /* ONE shared container per image, one database per class. See SharedPostgres. */
    static SharedPostgres.Db postgres = SharedPostgres.databaseFor(MaintenanceSweepIntegrationTest.class);

    static Pool             pool;
    static Vertx            vertx;
    static MaintenanceSweep sweep;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();

        vertx = Vertx.vertx();
        pool = PgPool.pool(vertx, new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()), new PoolOptions().setMaxSize(5));

        sweep = new MaintenanceSweep(
            new ReviewRepository(pool), new ManagerRepository(pool), new CompanyRepository(pool),
            new ProofChallengeRepository(pool), new ConfidenceRepository(pool));
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (pool != null)  pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE managers, companies, users CASCADE").execute());
    }

    /**
     * The first run happens shortly after scheduling, not a full period later.
     *
     * <p>This is the regression test for the outage. It schedules with a tiny initial delay and a
     * deliberately huge period: on the fixed three-argument form the sweep runs in milliseconds,
     * and on the one-argument form it would not run for an hour, so the latch times out and the
     * test fails. The gap between the two numbers is what makes the difference detectable.
     *
     * <p><b>Its observable is another step's side effect, which is a known weakness.</b> "The
     * sweep ran" is not directly visible, so this polls for a row the deletion step removes - and
     * that made this test fail against V108 for a reason that had nothing to do with scheduling:
     * the row the fixture built had become an example, which the deletion step correctly spares.
     * {@code productionDelays_startTheFirstRunPromptly} is the independent guard on the constants
     * themselves and needs no database at all, so a future change to the seed rules can break this
     * test without the scheduling regression going unguarded.
     */
    @Test
    void schedule_runsShortlyAfterStart_notAFullPeriodLater() throws Exception {
        long managerId = insertManagerWithExpiredPlaceholder();
        CountDownLatch swept = new CountDownLatch(1);

        // Poll for the effect rather than instrument the sweep: what matters is that it ran.
        vertx.setPeriodic(50, id -> countPlaceholders(managerId).onSuccess(n -> {
            if (n == 0) swept.countDown();
        }));

        sweep.schedule(vertx, 50L, 3_600_000L);

        assertTrue(swept.await(15, TimeUnit.SECONDS),
            "the sweep must run shortly after being scheduled - scheduled with only a period, "
          + "its first run is a whole period away and it never happens on a service that redeploys");
    }

    /** The production schedule must not defer the first run by anything like a full period. */
    @Test
    void productionDelays_startTheFirstRunPromptly() {
        assertTrue(MaintenanceSweep.INITIAL_DELAY_MS < MaintenanceSweep.PERIOD_MS / 10,
            "the initial delay is a grace period for startup, not another full cycle");
        assertTrue(MaintenanceSweep.INITIAL_DELAY_MS > 0,
            "some grace, so the sweep does not compete with the rest of boot");
    }

    /** runOnce is callable directly - the property that made any of this testable. */
    @Test
    void runOnce_clearsAnExpiredPlaceholder() throws Exception {
        long managerId = insertManagerWithExpiredPlaceholder();
        assertEquals(1L, await(countPlaceholders(managerId)), "precondition");

        await(sweep.runOnce());

        assertEquals(0L, await(countPlaceholders(managerId)),
            "an expired placeholder is removed, not merely ignored");
    }

    /**
     * One step failing does not take the next one with it.
     *
     * <p>This class's contract says every step is independent and swallows its own failure,
     * "because they are unrelated pieces of maintenance that happen to share a timer". The two
     * halves of the placeholder sweep did not honour it: {@code onFailure} only observes, so the
     * failed future reached {@code compose} and the deletion was skipped. The symptom was worse
     * than the skip - the second step logged the FIRST step's error message, about a statement it
     * had never executed, so a reader would hunt a bug in the deletion that was not there.
     *
     * <p>The failure is injected rather than provoked, because the point is the chaining and not
     * any particular way of breaking a query. A repository whose first call fails is exactly what
     * a lost connection looks like from here.
     */
    @Test
    void aFailureInTheReconciliationStepStillLetsTheDeletionRun() throws Exception {
        long managerId = insertManagerWithExpiredPlaceholder();
        assertEquals(1L, await(countPlaceholders(managerId)), "precondition");

        MaintenanceSweep brokenFirstStep = new MaintenanceSweep(
            new ReviewRepository(pool),
            new ManagerRepository(pool) {
                @Override
                public io.vertx.core.Future<io.vertx.sqlclient.RowSet<io.vertx.sqlclient.Row>>
                        findManagersWithStaleRatingCache() {
                    return Future.failedFuture(new RuntimeException("reconciliation is down"));
                }
            },
            new CompanyRepository(pool), new ProofChallengeRepository(pool),
            new ConfidenceRepository(pool));

        await(brokenFirstStep.runOnce());

        assertEquals(0L, await(countPlaceholders(managerId)),
            "the legacy placeholder is still reaped: the reconciliation failing says nothing "
          + "about whether this row should go");
    }

    /**
     * A manager carrying one UNCLASSIFIED legacy placeholder whose countdown has already run out.
     *
     * <p><b>The {@code origin} UPDATE at the end is what makes this fixture mean anything.</b> The
     * sweep's deletion step deliberately spares platform examples: an example is a permanent
     * demonstration and no clock removes it. Before V108 this fixture named no origin, so the
     * column default made the row a 'contributor' and the sweep took it; after V108 the BEFORE
     * INSERT trigger classifies exactly this combination as an example, so the sweep correctly
     * left it alone and both tests here failed - not because the scheduler broke, but because the
     * row they used had changed meaning underneath them.
     *
     * <p>So the fixture now builds the row the sweep is actually for, the only way it can still
     * come about: written, then changed by an UPDATE, which the BEFORE INSERT trigger does not see.
     */
    /**
     * THE AUTO-REVIEW HAS ITS OWN TIMER, and the queue only moved on redeployments without it.
     *
     * <p>It used to be one step inside {@link MaintenanceSweep#runOnce}, which runs 60 seconds
     * after boot and then once every 24 hours - and every deploy restarts the process and resets
     * that clock. The visible symptom was a pending queue stuck at 140 that approved about ten
     * each time the operator redeployed, which is precisely one daily batch of
     * {@link MaintenanceSweep#AUTO_REVIEW_BATCH} seen from the outside.
     *
     * <p>Two assertions, because either half alone would pass while the feature stayed broken:
     *
     * <ol>
     *   <li>{@code runOnce()} must NOT judge any more. If it still did, both timers would read the
     *       same unjudged rows and judge them twice, paying the model twice for one verdict.</li>
     *   <li>{@code scheduleAutoReview()} must judge. If the step were removed from the sweep and
     *       the new timer were never wired, nothing would judge anything and every test here
     *       would still pass.</li>
     * </ol>
     *
     * <p>No model is called: the service is wired with a stub that records which ids it was asked
     * about, which is the only thing this test is about. A real call would also cost money, and
     * {@code ANTHROPIC_API_KEY} is kept out of test runs on purpose.
     */
    @Test
    void theAutoReviewRunsOnItsOwnTimerAndNotInsideTheDailySweep() throws Exception {
        long id = insertPlainPendingManager("Timer Subject");

        /*
          A REAL service with a mocked client, because ManagerAutoReviewService is final and
          cannot be subclassed into a recorder. SHADOW so it records a verdict and acts on
          nothing: what is under test is whether the timer reaches the row at all.
        */
        org.werkpages.service.AnthropicClient client =
            org.mockito.Mockito.mock(org.werkpages.service.AnthropicClient.class);
        org.mockito.Mockito.when(client.reviewManager(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyList()))
            .thenReturn(Future.succeededFuture(
                new org.werkpages.service.AnthropicClient.AutoReviewVerdict("approve",
                    "Nothing found online. Ordinary.", new io.vertx.core.json.JsonObject(),
                    "high", 100, 20, "claude-haiku-5-5", 4, "none",
                    new io.vertx.core.json.JsonObject().put("corroboration", "nothing found"))));

        org.werkpages.service.ManagerAutoReviewService reviewer =
            new org.werkpages.service.ManagerAutoReviewService(pool, new ManagerRepository(pool),
                new org.werkpages.repository.MergeSuggestionsRepository(pool), client,
                org.werkpages.service.ManagerAutoReviewService.Mode.SHADOW);

        MaintenanceSweep withReview = new MaintenanceSweep(
                new ReviewRepository(pool), new ManagerRepository(pool), new CompanyRepository(pool),
                new ProofChallengeRepository(pool), new ConfidenceRepository(pool))
            .withAutoReview(reviewer);

        // 1. the daily sweep leaves it alone
        await(withReview.runOnce());
        assertEquals(0, verdictsFor(id),
            "runOnce must not judge: its timer is daily and would double-judge beside the new one");

        // 2. its own timer judges it
        withReview.scheduleAutoReview(vertx, 10, 60_000);
        long deadline = System.currentTimeMillis() + 10_000;
        while (verdictsFor(id) == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(1, verdictsFor(id), "scheduleAutoReview must pick up the unjudged row");
    }

    /** How many verdicts have been recorded against this manager. */
    private int verdictsFor(long managerId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT count(*) AS n FROM manager_auto_reviews WHERE manager_id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next().getInteger("n")));
    }

    /** A pending manager with nothing else attached, for the auto-review queue. */
    private long insertPlainPendingManager(String name) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO managers(name,company,title,image,status,approval_status,"
              + "overall_rating,reviews_count,category_averages) "
              + "VALUES ($1,'TimerCo','Manager','img','active','pending_approval',0,0,'{}') "
              + "RETURNING id")
            .execute(Tuple.of(name)).map(rs -> rs.iterator().next().getLong("id")));
    }

    private long insertManagerWithExpiredPlaceholder() throws Exception {
        long companyId = await(pool.preparedQuery(
                "INSERT INTO companies(name,status,slug) VALUES ('SweepCo','ghost','sweepco') RETURNING id")
            .execute().map(rs -> rs.iterator().next().getLong("id")));
        long managerId = await(pool.preparedQuery(
                "INSERT INTO managers(name,company,company_id,title,image,status,approval_status,"
              + "overall_rating,reviews_count,category_averages) "
              + "VALUES ('Swept One','SweepCo',$1,'VP','img','active','approved',4.0,1,'{}') RETURNING id")
            .execute(Tuple.of(companyId)).map(rs -> rs.iterator().next().getLong("id")));
        await(pool.preparedQuery(
                "INSERT INTO reviews(manager_id,author,overall_rating,manager_company,manager_title,"
              + "worked_from,weight,weight_expires_on,created_at) "
              + "VALUES ($1,'Placeholder',4.0,'SweepCo','VP',CURRENT_DATE - 30,TRUE,CURRENT_DATE - 1,now())")
            .execute(Tuple.of(managerId)).mapEmpty());
        await(pool.preparedQuery(
                "UPDATE reviews SET origin = 'contributor' WHERE manager_id = $1 AND weight = TRUE")
            .execute(Tuple.of(managerId)).mapEmpty());
        return managerId;
    }

    /**
     * The sweep leaves a platform example alone, whatever date it carries.
     *
     * <p>The companion to the fixture above, and the reason that fixture needs its UPDATE. This
     * row is written exactly as the generator writes one, so V108's trigger classifies it, and the
     * sweep must not reap it: a manager with no genuine ratings keeps its demonstration until
     * somebody actually rates them.
     */
    @Test
    void runOnce_leavesAPlatformExampleAlone() throws Exception {
        long companyId = await(pool.preparedQuery(
                "INSERT INTO companies(name,status,slug) VALUES ('KeepCo','ghost','keepco') RETURNING id")
            .execute().map(rs -> rs.iterator().next().getLong("id")));
        long managerId = await(pool.preparedQuery(
                "INSERT INTO managers(name,company,company_id,title,image,status,approval_status,"
              + "overall_rating,reviews_count,category_averages) "
              + "VALUES ('Kept One','KeepCo',$1,'VP','img','active','approved',NULL,0,'{}') RETURNING id")
            .execute(Tuple.of(companyId)).map(rs -> rs.iterator().next().getLong("id")));
        await(pool.preparedQuery(
                "INSERT INTO reviews(manager_id,author,overall_rating,manager_company,manager_title,"
              + "worked_from,weight,weight_expires_on,created_at) "
              + "VALUES ($1,'Placeholder',4.0,'KeepCo','VP',CURRENT_DATE - 30,TRUE,CURRENT_DATE - 1,now())")
            .execute(Tuple.of(managerId)).mapEmpty());

        await(sweep.runOnce());

        assertEquals(1L, await(countPlaceholders(managerId)),
            "a platform example past the old 14-day date is still a demonstration, not litter");
    }

    /**
     * THE SWEEP NOW CLASSIFIES JOB TITLES, and the reason it has to.
     *
     * <p><b>What somebody saw.</b> The Analytics Readiness dashboard reported job family and
     * seniority coverage as 0% for every cohort, while industry coverage read normally.
     *
     * <p><b>What was really happening.</b> {@code role_aliases} was empty. Its only automated
     * writer is the classification pass behind {@code POST /api/admin/roles/classify}, and nothing
     * called it: no button in either product's admin panel, no timer, no step in this sweep.
     * Company industry, by contrast, is classified when a company is created, which is why that
     * one figure was never zero.
     *
     * <p><b>Why that caused it.</b> Every rating joins to {@code role_aliases} for its family and
     * seniority. An empty table means the join matches nothing, so the family is null on every row,
     * so the coverage figure is a truthful 0% about a question nobody ever asked the data.
     *
     * <p><b>What the fix does.</b> The nightly sweep runs the pass. It is rules over a string, so
     * nothing is metered and it can drain a backlog rather than trickle through it.
     *
     * <p>This asserts the wiring, not the rules: that a title which existed before the sweep ran
     * has a family afterwards. Before the fix it failed with no row at all.
     */
    @Test
    void runOnce_classifiesJobTitlesThatNothingHadClassified() throws Exception {
        long companyId = await(pool.preparedQuery(
                "INSERT INTO companies(name,status,slug) VALUES ('TitleCo','ghost','titleco') RETURNING id")
            .execute().map(rs -> rs.iterator().next().getLong("id")));
        await(pool.preparedQuery(
                "INSERT INTO managers(name,company,company_id,title,status,approval_status,slug) "
              + "VALUES ('Classify Me','TitleCo',$1,'Senior Engineering Manager','active',"
              + "'approved','classify-me')")
            .execute(Tuple.of(companyId)).mapEmpty());
        await(pool.query("DELETE FROM role_aliases").execute());

        MaintenanceSweep classifying = new MaintenanceSweep(
                new ReviewRepository(pool), new ManagerRepository(pool), new CompanyRepository(pool),
                new ProofChallengeRepository(pool), new ConfidenceRepository(pool))
            .withRoleClassification(new RoleService(new RoleAliasRepository(pool)));

        await(classifying.runOnce());

        var row = await(pool.preparedQuery(
                "SELECT role_family, seniority FROM role_aliases WHERE title_normalized = $1")
            .execute(Tuple.of("senior engineering manager")));
        assertTrue(row.iterator().hasNext(),
            "nothing ran the classification pass, so role_aliases stayed empty and analytics "
            + "reported 0% job family coverage about a question never asked");
        assertEquals("engineering", row.iterator().next().getString("role_family"));
    }

    /** The step is optional, like the rest: an unwired sweep must still run its other steps. */
    @Test
    void runOnce_withoutRoleClassificationStillSweeps() throws Exception {
        await(pool.query("DELETE FROM role_aliases").execute());
        long companyId = await(pool.preparedQuery(
                "INSERT INTO companies(name,status,slug) VALUES ('NoClassify','ghost','noclassify') RETURNING id")
            .execute().map(rs -> rs.iterator().next().getLong("id")));
        await(pool.preparedQuery(
                "INSERT INTO managers(name,company,company_id,title,status,approval_status,slug) "
              + "VALUES ('Untouched','NoClassify',$1,'Senior Engineering Manager','active',"
              + "'approved','untouched')")
            .execute(Tuple.of(companyId)).mapEmpty());

        await(sweep.runOnce());

        long aliases = await(pool.preparedQuery("SELECT count(*) AS c FROM role_aliases")
                .execute().map(rs -> rs.iterator().next().getLong("c")));
        assertEquals(0L, aliases,
            "null means the step does not run, the same contract every other optional step has");
    }

    private Future<Long> countPlaceholders(long managerId) {
        return pool.preparedQuery("SELECT COUNT(*) AS c FROM reviews WHERE manager_id = $1 AND weight = TRUE")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getLong("c"));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }
}
