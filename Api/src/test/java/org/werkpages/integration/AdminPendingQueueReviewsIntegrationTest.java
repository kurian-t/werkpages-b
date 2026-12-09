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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.werkpages.repository.CompanyRepository;
import org.werkpages.repository.EditRepository;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.NotificationRepository;
import org.werkpages.repository.ReportRepository;
import org.werkpages.repository.ReviewRepository;
import org.werkpages.repository.UserRepository;
import org.werkpages.service.AdminService;
import org.werkpages.service.ManagerService;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THE ADMIN QUEUE CARRIES ITS OWN RATINGS, IN ONE REQUEST.
 *
 * <p><b>The bug this guards against, reported from RateMyManagers production on 2026-12-06, with this product's admin panel
 * carrying the identical fan-out.</b> An admin who
 * refreshed the admin panel three times got
 * {@code {"error":"Too many requests. Please try again later."}} and a console full of
 * {@code GET /api/managers/<id>/reviews?limit=10} failing with 429.
 *
 * <p>The cause was a fan-out, not the rate limiter. {@code Admin.tsx} loaded the pending queue and
 * then fired ONE further HTTP request per row to fetch that row's ratings. The queue's own limit
 * defaults to 50, so a single page load cost up to 59 requests against a global budget of 200 per
 * minute per address - and the third refresh crossed it. Only the admin panel could do this,
 * which is why it looked like a limiter problem rather than an N+1.
 *
 * <p>The fix is for the queue to carry what the queue is judged on. {@code getPendingManagers}
 * batches the ratings for the whole page in one query, exactly as it already does for
 * {@code findLiveLookalikes}, and attaches them to the row they belong to.
 *
 * <p>Why this assertion matters: it is the only thing standing between the admin panel and a
 * silent return to one request per row. A test that merely checked the queue still listed its
 * managers would pass in both worlds.
 */
@Testcontainers
class AdminPendingQueueReviewsIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("ratemymanager_test")
        .withUsername("test")
        .withPassword("test");

    static Pool           pool;
    static ManagerService managerService;
    static AdminService   adminService;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();

        PgConnectOptions connectOptions = new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword());

        pool = PgPool.pool(connectOptions, new PoolOptions().setMaxSize(5));

        UserRepository         userRepo    = new UserRepository(pool);
        ManagerRepository      managerRepo = new ManagerRepository(pool);
        ReviewRepository       reviewRepo  = new ReviewRepository(pool);
        EditRepository         editRepo    = new EditRepository(pool);
        ReportRepository       reportRepo  = new ReportRepository(pool);
        NotificationRepository notifRepo   = new NotificationRepository(pool);
        CompanyRepository      companyRepo = new CompanyRepository(pool);

        managerService = new ManagerService(managerRepo, reviewRepo, userRepo, editRepo, reportRepo, pool);
        adminService   = new AdminService(userRepo, managerRepo, reviewRepo, editRepo, notifRepo, companyRepo, null);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE managers, companies, users, reviews CASCADE").execute());
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /**
     * Three pending managers, each with the rating its submitter left. Every row in the queue must
     * come back carrying that rating, so the panel needs no second request per row.
     */
    @Test
    void pendingQueue_carriesEachRowsRatings_soThePanelNeedsNoRequestPerRow() throws Exception {
        String adminAuth0 = insertUser("auth0|queue-admin", "QueueAdmin");
        makeAdmin(adminAuth0);

        long first  = createPending("auth0|sub-a", "SubA", "Ada Pending",  "AlphaCo", "Director");
        long second = createPending("auth0|sub-b", "SubB", "Bo Pending",   "BetaCo",  "Manager");
        long third  = createPending("auth0|sub-c", "SubC", "Cleo Pending", "GammaCo", "Lead");

        JsonObject page = await(adminService.getPendingManagers(adminAuth0, 50, 0));
        JsonArray rows = page.getJsonArray("data");
        assertEquals(3, rows.size(), "all three pending managers must be listed");

        for (int i = 0; i < rows.size(); i++) {
            JsonObject row = rows.getJsonObject(i);
            long id = row.getLong("id");

            JsonArray reviews = row.getJsonArray("reviews");
            assertNotNull(reviews,
                "pending manager " + id + " must carry its ratings in the queue response. "
                + "Without this the admin panel fetches them one HTTP request per row, which is "
                + "what exhausted the 200/min rate limit after three refreshes in production.");
            assertEquals(1, reviews.size(),
                "pending manager " + id + " had exactly one rating submitted with it");

            JsonObject review = reviews.getJsonObject(0);
            assertEquals(4.0, review.getDouble("overallRating"), 0.001,
                "the embedded rating must be the one the submitter actually left");
            assertNotNull(review.getJsonObject("ratings"),
                "the embedded rating must carry its per-category scores, as the per-row endpoint did");
        }

        // Named explicitly so a future reader can see the ids were distinct rows, not one row
        // repeated: an implementation that attached the same batch to every row would otherwise
        // satisfy every assertion above.
        assertEquals(3, java.util.Set.of(first, second, third).size());
        java.util.Set<Long> listed = new java.util.HashSet<>();
        for (int i = 0; i < rows.size(); i++) listed.add(rows.getJsonObject(i).getLong("id"));
        assertEquals(java.util.Set.of(first, second, third), listed,
            "each queue row must be its own manager, carrying its own ratings");
    }

    /** A pending manager with no rating at all must come back with an empty list, never null. */
    @Test
    void pendingQueue_rowWithNoRatings_carriesAnEmptyList() throws Exception {
        String adminAuth0 = insertUser("auth0|queue-admin-2", "QueueAdmin2");
        makeAdmin(adminAuth0);

        await(pool.preparedQuery(
            "INSERT INTO managers(name, company, title, image, approval_status, country, status) "
            + "VALUES ($1,$2,$3,$4,'pending_approval','US','active')")
            .execute(Tuple.of("Ratingless Row", "QuietCo", "Manager", "img")));

        JsonObject page = await(adminService.getPendingManagers(adminAuth0, 50, 0));
        JsonArray rows = page.getJsonArray("data");
        assertEquals(1, rows.size());

        JsonArray reviews = rows.getJsonObject(0).getJsonArray("reviews");
        assertNotNull(reviews, "the field must always be present, so the client never has to guess");
        assertTrue(reviews.isEmpty(), "a manager with no ratings carries an empty list");
    }

    /**
     * THE LEGACY ADD PATH IS UNTOUCHED BY THE RELEASE STEP.
     *
     * <p>Approval now accepts the employment a submission asserted and releases the rating that was
     * waiting on it. That matters for role-aware submissions. It must change NOTHING here, and
     * this test exists because the first version of that fix was written on a false premise.
     *
     * <p><b>The flag is TRUE in production</b>, so the role-aware path owns new submissions and
     * the case above is live, not hypothetical. This test covers what the legacy path still does
     * wherever it is reached: it creates no role claim and no proposed employment at all, leaving
     * the rating
     * {@code live} on a {@code pending_approval} manager. Nothing is held, so there is nothing to
     * release, and the only correct behaviour is to leave the rating exactly as it was and let the
     * recalculation count it once the profile is live.
     *
     * <p>Asserted before and after, because a release step that reached too far would show up here
     * first - and the version that asked only {@code rating_role_is_publishable} did exactly that:
     * it answers TRUE for a legacy rating.
     */
    @Test
    void approvingALegacySubmissionLeavesItsRatingAloneAndCountsIt() throws Exception {
        String adminAuth0 = insertUser("auth0|queue-admin-legacy", "QueueAdminLegacy");
        makeAdmin(adminAuth0);

        long managerId = createPending("auth0|sub-legacy", "SubLegacy",
                                       "Legacy Pending", "LegacyCo", "Director");

        assertEquals("live", soleRatingDisposition(managerId),
            "the legacy add path leaves its rating live from the start: no claim, no proposed "
          + "employment, nothing held. If this ever changes, the release step's scope has to be "
          + "revisited with it.");
        assertEquals(1, roleCount(managerId),
            "it does record the employment as a career_history row");
        assertEquals(0, claimCount(managerId),
            "but no ROLE CLAIM, and that is why nothing is held: rating_role_is_publishable only "
          + "demands an accepted employment of a CLAIMED rating, and this one has no claim. So "
          + "approval finds no submitted employment to accept, which is correct rather than a gap.");

        await(adminService.approvePendingManager(adminAuth0, managerId, null));

        assertEquals("live", soleRatingDisposition(managerId),
            "still live, and never touched");

        Row cached = await(pool.preparedQuery(
                "SELECT reviews_count, overall_rating FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId)).map(rs -> rs.iterator().next()));
        assertEquals(1, (int) cached.getInteger("reviews_count"),
            "and counted once the profile is live, which is the recalculation approval already did");
        assertNotNull(cached.getBigDecimal("overall_rating"));
    }

    /** The disposition of the one rating this manager has, named so a failure reads plainly. */
    private String soleRatingDisposition(long managerId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT disposition FROM reviews WHERE manager_id = $1 AND deleted_at IS NULL")
            .execute(Tuple.of(managerId)).map(rs -> {
                assertEquals(1, rs.size(), "this fixture has exactly one rating");
                return rs.iterator().next().getString("disposition");
            }));
    }

    /** How many employments this manager has on record at all. */
    private int roleCount(long managerId) throws Exception {
        return await(pool.preparedQuery("SELECT count(*) AS c FROM career_history WHERE manager_id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getInteger("c")));
    }

    /** How many of this manager's ratings are claimed against an employment. */
    private int claimCount(long managerId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT count(*) AS c FROM reviews WHERE manager_id = $1 AND claim_id IS NOT NULL")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getInteger("c")));
    }

    private long createPending(String auth0Id, String username,
                               String name, String company, String title) throws Exception {
        insertUser(auth0Id, username);
        Row row = await(managerService.createManager(
            auth0Id, validCreateManagerBody(name, company, title), null));
        return row.getLong("id");
    }

    private String insertUser(String auth0Id, String username) throws Exception {
        await(pool.preparedQuery(
            "INSERT INTO users(auth0_id,email,username,first_name,last_name) VALUES ($1,$2,$3,$4,$5)")
            .execute(Tuple.of(auth0Id, username + "@test.com", username, "Test", "User")));
        return auth0Id;
    }

    private void makeAdmin(String auth0Id) throws Exception {
        await(pool.preparedQuery("UPDATE users SET role = 'admin' WHERE auth0_id = $1")
            .execute(Tuple.of(auth0Id)));
    }

    private static JsonObject validCreateManagerBody(String name, String company, String title) {
        JsonObject ratings = new JsonObject();
        for (String key : new String[]{
                "Communication Style", "Perceived Approachability",
                "Perceived Clarity of Expectations", "Feedback Style",
                "Perceived Supportiveness", "Decision Making Style",
                "Organization and Planning Style", "Delegation Style",
                "Perceived Professional Demeanor", "Overall Working Experience"}) {
            ratings.put(key, 4.0);
        }
        JsonObject review = new JsonObject()
            .put("overallRating",  4.0)
            .put("ratings",        ratings)
            .put("managerCompany", company)
            .put("managerTitle",   title)
            .put("workedFrom",     "2022-01")
            .put("authorType",     "anonymous")
            .put("author",         "AnonTester99");
        return new JsonObject()
            .put("name",      name)
            .put("company",   company)
            .put("title",     title)
            .put("image",     "img")
            .put("country",   "US")
            .put("status",    "active")
            .put("startDate", "2020-01")
            .put("review",    review);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
