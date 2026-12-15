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
import org.werkpages.repository.MergeSuggestionsRepository;
import org.werkpages.repository.NotificationRepository;
import org.werkpages.repository.ReviewRepository;
import org.werkpages.repository.UserRepository;
import org.werkpages.service.AdminService;
import org.werkpages.service.ServiceException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class AdminServiceCoverageIntegrationTest {

    /* ONE shared container per image, one database per class. See SharedPostgres. */
    static SharedPostgres.Db postgres = SharedPostgres.databaseFor(AdminServiceCoverageIntegrationTest.class);

    static Pool                    pool;
    static AdminService            service;
    static UserRepository          userRepo;
    static ManagerRepository       managerRepo;
    static CompanyRepository       companyRepo;
    static MergeSuggestionsRepository mergeSuggestionsRepo;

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

        pool                 = PgPool.pool(connectOptions, new PoolOptions().setMaxSize(5));
        userRepo             = new UserRepository(pool);
        managerRepo          = new ManagerRepository(pool);
        companyRepo          = new CompanyRepository(pool);
        mergeSuggestionsRepo = new MergeSuggestionsRepository(pool);
        ReviewRepository       reviewRepo = new ReviewRepository(pool);
        EditRepository         editRepo   = new EditRepository(pool);
        NotificationRepository notifRepo  = new NotificationRepository(pool);
        service = new AdminService(userRepo, managerRepo, reviewRepo, editRepo, notifRepo,
                                   companyRepo, mergeSuggestionsRepo, pool);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE notifications, manager_url_history, company_stats_live").execute());
        await(pool.query("TRUNCATE managers, users CASCADE").execute());
        await(pool.query("TRUNCATE merge_suggestions CASCADE").execute());
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // getGhostManagers — lines 82-100
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void getGhostManagers_nonAdmin_returns403() throws Exception {
        String userAuth = insertUser("auth0|ghost-user01", "GhostUser01", "user");
        ServiceException ex = assertServiceException(service.getGhostManagers(userAuth, 10, 0));
        assertEquals(403, ex.getStatusCode());
    }

    @Test
    void getGhostManagers_noGhosts_returnsEmpty() throws Exception {
        String adminAuth = insertUser("auth0|ghost-admin01", "GhostAdmin01", "admin");
        insertApprovedManager("Approved Manager", "Corp", "Title");

        JsonObject result = await(service.getGhostManagers(adminAuth, 10, 0));
        assertEquals(0, result.getJsonArray("data").size());
        assertEquals(10, result.getInteger("limit"));
        assertEquals(0, result.getInteger("offset"));
    }

    @Test
    void getGhostManagers_withGhosts_returnsGhostManagers() throws Exception {
        String adminAuth = insertUser("auth0|ghost-admin02", "GhostAdmin02", "admin");
        insertGhostManager("Ghost Alice", "GhostCorp", "Director");

        JsonObject result = await(service.getGhostManagers(adminAuth, 10, 0));
        assertEquals(1, result.getJsonArray("data").size());
        JsonObject m = result.getJsonArray("data").getJsonObject(0);
        assertEquals("Ghost Alice", m.getString("name"));
        assertEquals("GhostCorp", m.getString("company"));
        assertNotNull(m.getString("createdAt"));
    }

    @Test
    void getGhostManagers_paginationRespected() throws Exception {
        String adminAuth = insertUser("auth0|ghost-admin03", "GhostAdmin03", "admin");
        insertGhostManager("Ghost One", "Corp", "Title");
        insertGhostManager("Ghost Two", "Corp", "Title");
        insertGhostManager("Ghost Three", "Corp", "Title");

        JsonObject page1 = await(service.getGhostManagers(adminAuth, 2, 0));
        JsonObject page2 = await(service.getGhostManagers(adminAuth, 2, 2));
        assertEquals(2, page1.getJsonArray("data").size());
        assertEquals(1, page2.getJsonArray("data").size());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // markGhostReviewed — lines 103-113
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void markGhostReviewed_notFound_returnsSuccessFalse() throws Exception {
        String adminAuth = insertUser("auth0|ghostrev-admin01", "GhostRevAdmin01", "admin");

        JsonObject result = await(service.markGhostReviewed(adminAuth, 999999L));
        assertFalse(result.getBoolean("success"));
        assertEquals("Ghost manager not found", result.getString("message"));
    }

    @Test
    void markGhostReviewed_ghostManager_setsApproved() throws Exception {
        String adminAuth = insertUser("auth0|ghostrev-admin02", "GhostRevAdmin02", "admin");
        long managerId = insertGhostManager("Ghost Bob", "Corp", "Engineer");

        JsonObject result = await(service.markGhostReviewed(adminAuth, managerId));
        assertTrue(result.getBoolean("success"));

        String status = await(pool
            .preparedQuery("SELECT approval_status FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getString("approval_status")));
        assertEquals("approved", status);
    }

    @Test
    void markGhostReviewed_nonGhostManager_returnsSuccessFalse() throws Exception {
        String adminAuth = insertUser("auth0|ghostrev-admin03", "GhostRevAdmin03", "admin");
        long managerId = insertApprovedManager("Already Approved", "Corp", "Title");

        JsonObject result = await(service.markGhostReviewed(adminAuth, managerId));
        assertFalse(result.getBoolean("success"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // approvePendingManager with search_created_by — line 249 area
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void approvePendingManager_searchCreatedManager_doesNotSendNotification() throws Exception {
        String adminAuth   = insertUser("auth0|scb-admin01", "ScbAdmin01", "admin");
        String userAuth    = insertUser("auth0|scb-user01",  "ScbUser01",  "user");
        UUID   userId      = findUserId(userAuth);

        long managerId = insertSearchCreatedPendingManager("Search Created", "Corp", "Title", userId);

        await(service.approvePendingManager(adminAuth, managerId, null));
        Thread.sleep(300);

        long notifCount = await(pool
            .preparedQuery("SELECT COUNT(*) FROM notifications WHERE user_id = $1 AND type = $2")
            .execute(Tuple.of(userId, "manager_approved"))
            .map(rs -> rs.iterator().next().getLong(0)));
        assertEquals(0L, notifCount, "Search-created managers must NOT send approval notification");
    }

    // ══════════════════════════════════════════════════════════════════════════
    // updateManagerLogo — line 331-332
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void updateManagerLogo_updatesLogoUrl() throws Exception {
        long managerId = insertApprovedManager("Logo Manager", "Corp", "Title");

        await(service.updateManagerLogo(managerId, "https://cdn.example.com/logo.png"));

        String logoUrl = await(pool
            .preparedQuery("SELECT company_logo_url FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getString("company_logo_url")));
        assertEquals("https://cdn.example.com/logo.png", logoUrl);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // banUser — reason too long — line 399
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void banUser_reasonTooLong_returns400() throws Exception {
        String adminAuth = insertUser("auth0|ban-admin01", "BanAdmin01", "admin");
        String reason    = "x".repeat(501);
        ServiceException ex = assertServiceException(service.banUser(adminAuth, UUID.randomUUID(), reason));
        assertEquals(400, ex.getStatusCode());
    }

    @Test
    void banUser_blankReason_returns400() throws Exception {
        String adminAuth = insertUser("auth0|ban-admin02", "BanAdmin02", "admin");
        ServiceException ex = assertServiceException(service.banUser(adminAuth, UUID.randomUUID(), "   "));
        assertEquals(400, ex.getStatusCode());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // getMergeSuggestions — lines 525-556
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void getMergeSuggestions_nonAdmin_returns403() throws Exception {
        String userAuth = insertUser("auth0|merge-sug-user01", "MergeSugUser01", "user");
        ServiceException ex = assertServiceException(service.getMergeSuggestions(userAuth, 10, 0));
        assertEquals(403, ex.getStatusCode());
    }

    @Test
    void getMergeSuggestions_noSuggestions_returnsEmptyWithTotal0() throws Exception {
        String adminAuth = insertUser("auth0|merge-sug-admin01", "MergeSugAdmin01", "admin");

        JsonObject result = await(service.getMergeSuggestions(adminAuth, 10, 0));
        assertEquals(0, result.getJsonArray("data").size());
        assertEquals(0, result.getInteger("total"));
    }

    @Test
    void getMergeSuggestions_withPendingSuggestion_returnsIt() throws Exception {
        String adminAuth = insertUser("auth0|merge-sug-admin02", "MergeSugAdmin02", "admin");
        long managerA = insertApprovedManager("John Smith", "Corp", "Engineer");
        long managerB = insertApprovedManager("Jon Smith",  "Corp", "Engineer");

        await(mergeSuggestionsRepo.upsert(managerA, managerB, "LIKELY_SAME",
                "Very similar names", 0, 0));

        JsonObject result = await(service.getMergeSuggestions(adminAuth, 10, 0));
        assertEquals(1, result.getJsonArray("data").size());
        assertEquals(1, result.getInteger("total"));

        JsonObject suggestion = result.getJsonArray("data").getJsonObject(0);
        assertEquals("LIKELY_SAME", suggestion.getString("confidence"));
        assertEquals("pending", suggestion.getString("status"));
        assertNotNull(suggestion.getJsonObject("managerA"));
        assertNotNull(suggestion.getJsonObject("managerB"));
        assertEquals(managerA, suggestion.getJsonObject("managerA").getLong("id"));
        assertEquals(managerB, suggestion.getJsonObject("managerB").getLong("id"));
    }

    @Test
    void getMergeSuggestions_paginationRespected() throws Exception {
        String adminAuth = insertUser("auth0|merge-sug-admin03", "MergeSugAdmin03", "admin");
        long m1 = insertApprovedManager("Alice A", "Corp", "E");
        long m2 = insertApprovedManager("Alice B", "Corp", "E");
        long m3 = insertApprovedManager("Alice C", "Corp", "E");
        long m4 = insertApprovedManager("Alice D", "Corp", "E");

        await(mergeSuggestionsRepo.upsert(m1, m2, "SAME", "r1", 0, 0));
        await(mergeSuggestionsRepo.upsert(m1, m3, "SAME", "r2", 0, 0));
        await(mergeSuggestionsRepo.upsert(m1, m4, "SAME", "r3", 0, 0));

        JsonObject page1 = await(service.getMergeSuggestions(adminAuth, 2, 0));
        JsonObject page2 = await(service.getMergeSuggestions(adminAuth, 2, 2));

        assertEquals(2, page1.getJsonArray("data").size());
        assertEquals(1, page2.getJsonArray("data").size());
        assertEquals(3, page1.getInteger("total"));
    }

    @Test
    void getMergeSuggestions_dismissedSuggestion_notReturnedInPending() throws Exception {
        String adminAuth = insertUser("auth0|merge-sug-admin04", "MergeSugAdmin04", "admin");
        long managerA = insertApprovedManager("Sam Smith", "Corp", "Engineer");
        long managerB = insertApprovedManager("Sam Smyth", "Corp", "Engineer");

        await(mergeSuggestionsRepo.upsert(managerA, managerB, "LIKELY_SAME", "reason", 0, 0));

        JsonObject before = await(service.getMergeSuggestions(adminAuth, 10, 0));
        assertEquals(1, before.getJsonArray("data").size());
        long suggestionId = before.getJsonArray("data").getJsonObject(0).getLong("id");

        await(service.dismissMergeSuggestion(adminAuth, suggestionId));

        JsonObject after = await(service.getMergeSuggestions(adminAuth, 10, 0));
        assertEquals(0, after.getJsonArray("data").size());
        assertEquals(0, after.getInteger("total"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // dismissMergeSuggestion — lines 560-563
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void dismissMergeSuggestion_nonAdmin_returns403() throws Exception {
        String userAuth = insertUser("auth0|dismiss-user01", "DismissUser01", "user");
        ServiceException ex = assertServiceException(service.dismissMergeSuggestion(userAuth, 1L));
        assertEquals(403, ex.getStatusCode());
    }

    @Test
    void dismissMergeSuggestion_success_updatesStatusToDismissed() throws Exception {
        String adminAuth = insertUser("auth0|dismiss-admin01", "DismissAdmin01", "admin");
        long managerA = insertApprovedManager("Tom A", "Corp", "E");
        long managerB = insertApprovedManager("Tom B", "Corp", "E");

        await(mergeSuggestionsRepo.upsert(managerA, managerB, "LIKELY_SAME", "reason", 0, 0));

        JsonObject list = await(service.getMergeSuggestions(adminAuth, 10, 0));
        long suggestionId = list.getJsonArray("data").getJsonObject(0).getLong("id");

        JsonObject result = await(service.dismissMergeSuggestion(adminAuth, suggestionId));
        assertTrue(result.getBoolean("success"));

        String status = await(pool
            .preparedQuery("SELECT status FROM merge_suggestions WHERE id = $1")
            .execute(Tuple.of(suggestionId))
            .map(rs -> rs.iterator().next().getString("status")));
        assertEquals("dismissed", status);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // requireAdminPublic — line 67
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void requireAdminPublic_nullAuth0Id_returns401() {
        ServiceException ex = assertServiceException(service.requireAdminPublic(null));
        assertEquals(401, ex.getStatusCode());
    }

    @Test
    void requireAdminPublic_unknownAuth0Id_returns401() {
        ServiceException ex = assertServiceException(service.requireAdminPublic("auth0|nobody"));
        assertEquals(401, ex.getStatusCode());
    }

    @Test
    void requireAdminPublic_adminUser_returnsAdminUuid() throws Exception {
        String adminAuth = insertUser("auth0|pub-admin01", "PubAdmin01", "admin");
        UUID adminId = await(service.requireAdminPublic(adminAuth));
        assertNotNull(adminId);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // getCountryStats: every live manager, and only genuine ratings
    // ══════════════════════════════════════════════════════════════════════════

    /*
      THE COUNTRY BREAKDOWN COUNTS WHAT PEOPLE ADDED.

      An import counts toward the scraped counter and nowhere else. Product decision, 2026-11-25.

      These assertions have now been written three ways, and the history matters because each
      version was a reasonable answer to a different question:

        1. Until 2026-11-24 an external_id dropped a manager from the table, under a banner
           reading "bot filter", so the table agreed with the "User Submitted" tile.
        2. On 2026-11-24 that filter was removed, because the table read 878 American managers
           while 5,605 American profiles were live and openable from search, and nothing a
           visitor touches filters on external_id.
        3. From 2026-11-25 the filter is back, deliberately, because the question this panel
           answers is what the product is receiving. With 4,727 of 7,090 profiles arriving in one
           import, including them means the table reports the size of a one-off scrape forever.
           "United States 5,608" was the number that settled it.

      Version 2 was right that the public directory shows imported profiles and must keep doing
      so. That is why nothing here touches visibility: countApproved(), search and every manager
      and company figure still select on approval_status alone, and ratings on imported profiles
      are still published and still count toward every public average. This is the admin panel's
      own accounting and nothing else.

      The ratings half also keeps the correction made in version 2. It had hand-rolled its own
      idea of a countable rating as "weight = FALSE AND deleted_at IS NULL", which counts held and
      rejected ones. ReviewSql.genuine exists so that predicate is written once.
    */

    /** The count for one country out of one of the two arrays, or 0 when absent. */
    private static long countryCount(JsonObject stats, String arrayKey, String country) {
        return stats.getJsonArray(arrayKey).stream()
            .map(o -> (JsonObject) o)
            .filter(e -> country.equals(e.getString("country")))
            .mapToLong(e -> e.getLong("count"))
            .findFirst().orElse(0L);
    }

    @Test
    void getCountryStats_countsOnlyTheProfilesPeopleAdded() throws Exception {
        String adminAuth = insertUser("auth0|cs-admin01", "CsAdmin01", "admin");

        // Three from the import. The public directory still serves these like any other profile.
        for (int i = 0; i < 3; i++) {
            await(pool.preparedQuery("""
                    INSERT INTO managers(name,company,title,image,status,approval_status,
                                        overall_rating,reviews_count,category_averages,country,external_id)
                    VALUES ($1,$2,$3,'img','active','approved',0,0,'{}','United States',$4)
                    """)
                .execute(Tuple.of("Scraped " + i, "ScrapedCo", "Role", "scraper_" + i)));
        }

        // One a person added.
        await(pool.preparedQuery("""
                INSERT INTO managers(name,company,title,image,status,approval_status,
                                     overall_rating,reviews_count,category_averages,country)
                VALUES ($1,$2,$3,'img','active','approved',0,0,'{}','United States')
                """)
            .execute(Tuple.of("Real Manager", "RealCo", "Director")));

        assertEquals(1L, countryCount(await(service.getCountryStats(adminAuth)), "managers", "United States"),
            "the breakdown reports what people added, so three imports contribute nothing to it");
    }

    @Test
    void getCountryStats_countsGhostButNotSeededOrScraped() throws Exception {
        String adminAuth = insertUser("auth0|cs-admin02", "CsAdmin02", "admin");

        /*
          A ghost somebody created by searching. Ghost is live and publicly visible, and it is a
          profile a person caused to exist, so it counts. This is the row that stops the new
          filter being read as "approved only".
        */
        await(pool.preparedQuery("""
                INSERT INTO managers(name,company,title,image,status,approval_status,
                                     overall_rating,reviews_count,category_averages,country)
                VALUES ($1,$2,$3,'img','active','ghost',0,0,'{}','Canada')
                """)
            .execute(Tuple.of("Ghost Manager", "GhostCo", "Manager")));

        // A platform seed. None exist in production, and it has a counter of its own.
        await(pool.preparedQuery("""
                INSERT INTO managers(name,company,title,image,status,approval_status,
                                     overall_rating,reviews_count,category_averages,country,external_id)
                VALUES ($1,$2,$3,'img','active','ghost',0,0,'{}','Canada','seed_abc')
                """)
            .execute(Tuple.of("Seeded Manager", "SeedCo", "Manager")));

        await(pool.preparedQuery("""
                INSERT INTO managers(name,company,title,image,status,approval_status,
                                     overall_rating,reviews_count,category_averages,country,external_id)
                VALUES ($1,$2,$3,'img','active','approved',0,0,'{}','Canada','scraper_x')
                """)
            .execute(Tuple.of("Scraped Manager", "ScrapedCo", "Analyst")));

        await(pool.preparedQuery("""
                INSERT INTO managers(name,company,title,image,status,approval_status,
                                     overall_rating,reviews_count,category_averages,country)
                VALUES ($1,$2,$3,'img','active','approved',0,0,'{}','Canada')
                """)
            .execute(Tuple.of("Organic Manager", "OrganicCo", "Manager")));

        assertEquals(2L, countryCount(await(service.getCountryStats(adminAuth)), "managers", "Canada"),
            "the organic ghost and the organic approved profile, and neither the seed nor the import");
    }

    @Test
    void getCountryStats_ratingsOnImportedProfilesDoNotCount() throws Exception {
        String adminAuth = insertUser("auth0|cs-admin03", "CsAdmin03", "admin");

        long scrapedId = insertLiveManager("Scraped With Rating", "ScrapedCo", "United States", "scraper_y");
        insertRating(scrapedId, "ScrapedCo", 3.0);

        long organicId = insertLiveManager("Organic With Rating", "OrganicCo", "United States", null);
        insertRating(organicId, "OrganicCo", 4.0);

        /*
          The rating on the imported profile is genuine, is published and still counts toward that
          manager's average and toward every company and industry figure. It does not count here,
          because this table reports what the product received rather than what it holds. If that
          distinction is ever dropped again, this assertion reads 2.
        */
        assertEquals(1L, countryCount(await(service.getCountryStats(adminAuth)), "reviews", "United States"),
            "a genuine rating on an imported profile stays published and counts nowhere in the admin panel");
    }

    @Test
    void getCountryStats_ratingsExcludeExamplesHeldAndDeleted() throws Exception {
        String adminAuth = insertUser("auth0|cs-admin04", "CsAdmin04", "admin");

        long id = insertLiveManager("Mixed Bag", "MixedCo", "Malta", null);

        insertRating(id, "MixedCo", 4.0);                       // the only one that counts

        // A platform example. Shown on the profile as a demonstration, counted nowhere.
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,
                                    weight,origin)
                VALUES ($1,NULL,'Example',5.0,$2,'Manager',TRUE,'platform_example')
                """)
            .execute(Tuple.of(id, "MixedCo")));

        /*
          Held: the rating left when somebody adds a manager, withheld until the profile is
          approved. gate_eligible and live_since move with disposition, enforced by a CHECK.
        */
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,
                                    weight,origin,disposition,gate_eligible,live_since)
                VALUES ($1,NULL,'Pending',2.0,$2,'Manager',FALSE,'contributor','held',FALSE,NULL)
                """)
            .execute(Tuple.of(id, "MixedCo")));

        // Withdrawn by its author. Gone as far as every reader is concerned.
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,
                                    weight,origin,deleted_at)
                VALUES ($1,NULL,'Withdrawn',1.0,$2,'Manager',FALSE,'contributor',now())
                """)
            .execute(Tuple.of(id, "MixedCo")));

        assertEquals(1L, countryCount(await(service.getCountryStats(adminAuth)), "reviews", "Malta"),
            "only live, undeleted, person-written ratings count: ReviewSql.genuine, not a retyped predicate");
    }

    /** A live manager in one country, with {@code externalId} null for one a person added. */
    private long insertLiveManager(String name, String company, String country, String externalId)
            throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers(name,company,title,image,status,approval_status,
                                     overall_rating,reviews_count,category_averages,country,external_id)
                VALUES ($1,$2,'Manager','img','active','approved',0,0,'{}',$3,$4)
                RETURNING id
                """)
            .execute(Tuple.of(name, company, country, externalId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /** A genuine, live, person-written rating. Authorless but unweighted, so it stays a contributor row. */
    private void insertRating(long managerId, String company, double overall) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,weight)
                VALUES ($1,NULL,'Anon',$2,$3,'Manager',FALSE)
                """)
            .execute(Tuple.of(managerId, overall, company)));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // getGrowthStats: the growth chart on the admin panel
    // ══════════════════════════════════════════════════════════════════════════

    /*
      WHY THESE ASSERTIONS AND NOT A SMOKE TEST.

      The chart's only job is to say whether contributions are rising or falling, and there are
      exactly two ways to make it lie without anybody noticing.

      One: count a different set of rows from the tiles at the top of the same page. Imports are
      two thirds of the profiles on this site and platform examples are demonstrations, so a chart
      that included either would draw a product several times busier than it is, on the same screen
      as the counters that say otherwise.

      Two: return a bucket list with gaps. A line chart joins across a missing point, so a week
      nobody contributed would be drawn as a straight line through it and read as steady activity.
      The buckets are generated in SQL and LEFT JOINed for exactly this reason, and that is only
      provable on an empty database.
    */

    @Test
    void getGrowthStats_refusesEverybodyWhoIsNotAnAdmin() throws Exception {
        String memberAuth = insertUser("auth0|growth-member", "GrowthMember", "user");

        ServiceException ex = assertServiceException(
            service.getGrowthStats(memberAuth, AdminService.GrowthRange.WEEK));

        assertEquals(403, ex.getStatusCode(),
            "how fast the product is being contributed to is a business figure, not a visitor's");
    }

    @Test
    void getGrowthStats_refusesAnAnonymousCaller() throws Exception {
        ServiceException ex = assertServiceException(
            service.getGrowthStats(null, AdminService.GrowthRange.WEEK));

        assertEquals(401, ex.getStatusCode());
    }

    @Test
    void getGrowthStats_returnsEveryBucketIncludingTheEmptyOnes() throws Exception {
        String adminAuth = insertUser("auth0|growth-admin1", "GrowthAdmin1", "admin");

        JsonObject out = await(service.getGrowthStats(adminAuth, AdminService.GrowthRange.WEEK));
        JsonArray points = out.getJsonArray("points");

        assertEquals("week", out.getString("range"));
        assertEquals("day", out.getString("bucket"));
        assertEquals(7, points.size(),
            "seven day buckets, whether or not anybody contributed on any of them");
        for (int i = 0; i < points.size(); i++) {
            JsonObject point = points.getJsonObject(i);
            assertEquals(0L, point.getLong("managers"),       "an empty day is a zero, never a missing point");
            assertEquals(0L, point.getLong("managerReviews"), "an empty day is a zero, never a missing point");
            assertEquals(0L, point.getLong("companyReviews"), "an empty day is a zero, never a missing point");
            assertEquals(i == points.size() - 1, point.getBoolean("partial"),
                "only the current bucket is still filling; every earlier one is a finished period");
        }
    }

    @Test
    void getGrowthStats_everyRangeIsAlignedSoOnlyTheLastBucketIsPartial() throws Exception {
        String adminAuth = insertUser("auth0|growth-admin2", "GrowthAdmin2", "admin");

        for (AdminService.GrowthRange range : AdminService.GrowthRange.values()) {
            JsonArray points = await(service.getGrowthStats(adminAuth, range)).getJsonArray("points");
            assertEquals(range.buckets, points.size(), range.key + " returns the bucket count it declares");
            assertFalse(points.getJsonObject(0).getBoolean("partial"),
                range.key + " must start on a bucket boundary: a part-period at the left edge reads as a "
                          + "collapse in contributions every time somebody opens the panel");
            assertTrue(points.getJsonObject(points.size() - 1).getBoolean("partial"),
                range.key + " ends on the period in progress");
        }
    }

    @Test
    void getGrowthStats_countsTheSamePopulationsTheAdminTilesCount() throws Exception {
        String adminAuth = insertUser("auth0|growth-admin3", "GrowthAdmin3", "admin");

        // Counts: a profile a person added, and a genuine live rating on it.
        long organic = insertLiveManager("Organic Growth", "GrowthCo", "Canada", null);
        insertRating(organic, "GrowthCo", 4.0);

        // Does not count: an import, and a platform seed. Both are live and publicly visible.
        long imported = insertLiveManager("Imported Growth", "GrowthCo", "Canada", "scraper_growth");
        insertRating(imported, "GrowthCo", 5.0);
        insertLiveManager("Seeded Growth", "GrowthCo", "Canada", "seed_growth");

        // Does not count: a demonstration tile, a held rating, a withdrawn one.
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,
                                    weight,origin)
                VALUES ($1,NULL,'Example',5.0,'GrowthCo','Manager',TRUE,'platform_example')
                """).execute(Tuple.of(organic)));
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,
                                    weight,origin,disposition,gate_eligible,live_since)
                VALUES ($1,NULL,'Held',2.0,'GrowthCo','Manager',FALSE,'contributor','held',FALSE,NULL)
                """).execute(Tuple.of(organic)));
        await(pool.preparedQuery("""
                INSERT INTO reviews(manager_id,user_id,author,overall_rating,manager_company,manager_title,
                                    weight,origin,deleted_at)
                VALUES ($1,NULL,'Withdrawn',1.0,'GrowthCo','Manager',FALSE,'contributor',now())
                """).execute(Tuple.of(organic)));

        // One live workplace rating, and one the author withdrew.
        long companyId = insertGrowthCompany("Growth Workplace Co");
        insertGrowthWorkplaceRating(companyId, false);
        insertGrowthWorkplaceRating(companyId, true);

        JsonArray points = await(service.getGrowthStats(adminAuth, AdminService.GrowthRange.WEEK))
            .getJsonArray("points");
        JsonObject today = points.getJsonObject(points.size() - 1);

        assertEquals(1L, today.getLong("managers"),
            "ManagerSql.contributed, so the import and the seed contribute nothing to the line");
        assertEquals(1L, today.getLong("managerReviews"),
            "ReviewSql.genuine on a contributed profile: not the example, the held one, the withdrawn "
          + "one, nor the genuine rating sitting on an imported profile");
        assertEquals(1L, today.getLong("companyReviews"),
            "live workplace ratings only, exactly as the Company Reviews tile counts them");
    }

    @Test
    void getGrowthStats_averagesCompareAgainstTheWindowBefore() throws Exception {
        String adminAuth = insertUser("auth0|growth-admin4", "GrowthAdmin4", "admin");

        /*
          Two in the last seven days and one in the seven before that. The point of the pairing is
          that a rate alone answers nothing: three a day is growth or collapse entirely according
          to what the previous period did.
        */
        backdateManager(insertLiveManager("Recent One", "GrowthCo", "Canada", null), 2);
        backdateManager(insertLiveManager("Recent Two", "GrowthCo", "Canada", null), 5);
        backdateManager(insertLiveManager("Older One",  "GrowthCo", "Canada", null), 10);
        // Well outside both windows, so it proves the previous window has a floor as well as a ceiling.
        backdateManager(insertLiveManager("Ancient One", "GrowthCo", "Canada", null), 40);

        JsonObject week = await(service.getGrowthStats(adminAuth, AdminService.GrowthRange.WEEK))
            .getJsonObject("averages").getJsonObject("week");

        assertEquals(7, week.getInteger("days"));
        assertEquals(2L, week.getJsonObject("managers").getLong("current"));
        assertEquals(1L, week.getJsonObject("managers").getLong("previous"),
            "the previous window is the seven days BEFORE the current one, not everything older");

        JsonObject month = await(service.getGrowthStats(adminAuth, AdminService.GrowthRange.WEEK))
            .getJsonObject("averages").getJsonObject("month");
        assertEquals(3L, month.getJsonObject("managers").getLong("current"),
            "thirty days takes in all three of the recent ones");
    }

    @Test
    void getGrowthStats_averagesDoNotMoveWhenTheChartRangeDoes() throws Exception {
        String adminAuth = insertUser("auth0|growth-admin5", "GrowthAdmin5", "admin");
        backdateManager(insertLiveManager("Steady One", "GrowthCo", "Canada", null), 3);

        JsonObject fromWeekView = await(service.getGrowthStats(adminAuth, AdminService.GrowthRange.WEEK))
            .getJsonObject("averages");
        JsonObject fromYearView = await(service.getGrowthStats(adminAuth, AdminService.GrowthRange.YEAR))
            .getJsonObject("averages");

        assertEquals(fromWeekView, fromYearView,
            "the three windows are fixed. Switching the chart between a week and a year must not "
          + "move the figures underneath it, or they read as a property of the view");
    }

    /** Pushes a manager's creation back, so a window boundary can be tested without waiting a week. */
    private void backdateManager(long managerId, int daysAgo) throws Exception {
        await(pool.preparedQuery("UPDATE managers SET created_at = now() - make_interval(days => $2) WHERE id = $1")
            .execute(Tuple.of(managerId, daysAgo)).mapEmpty());
    }

    private long insertGrowthCompany(String name) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO companies (name, slug, status, created_at, updated_at)
                VALUES ($1, $2, 'ghost', now(), now()) RETURNING id
                """)
            .execute(Tuple.of(name, name.toLowerCase().replace(' ', '-')))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /** One workplace rating, live or withdrawn. */
    private void insertGrowthWorkplaceRating(long companyId, boolean withdrawn) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO company_reviews (company_id, author, overall_rating,
                    work_life_balance, compensation_benefits, career_growth, job_security,
                    workload_sustainability, senior_leadership, company_communication,
                    flexibility, inclusion_belonging, tools_resources, worked_from, deleted_at)
                VALUES ($1,$2,4.0,4,4,4,4,4,4,4,4,4,4,'2024-01-01'::date,$3)
                """)
            .execute(Tuple.of(companyId, withdrawn ? "WithdrawnOtter11" : "KeenOtter42",
                              withdrawn ? java.time.OffsetDateTime.now() : null)));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Helpers
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * A merge suggestion says which URL each manager is on, and which one the merge produces.
     *
     * <p>The merge reclaims the plain name slug for the survivor and parks the retired duplicate's,
     * so the resulting address is settled before an admin clicks anything - and the payload carried
     * neither slug. The one visible consequence of a merge, the profile's URL changing, was
     * invisible at the moment of deciding.
     *
     * <p>Lives here rather than in AdminServiceIntegrationTest because this is the class that
     * wires a real MergeSuggestionsRepository; the other builds the service without one.
     */
    @Test
    void mergeSuggestions_reportTheSlugsAndTheResultingUrl() throws Exception {
        String adminAuth = insertUser("auth0|admin-slugview", "AdminSlugView", "admin");
        long first  = insertApprovedManager("Emma Davis", "Slugview Corp", "Engineering Manager");
        long second = insertApprovedManager("Emma Davis", "Other Corp", "Engineering Manager");
        long low = Math.min(first, second), high = Math.max(first, second);
        await(pool.preparedQuery("UPDATE managers SET slug = 'emma-davis-slugview-corp' WHERE id = $1")
            .execute(Tuple.of(low)).mapEmpty());
        await(pool.preparedQuery("UPDATE managers SET slug = 'emma-davis' WHERE id = $1")
            .execute(Tuple.of(high)).mapEmpty());
        await(pool.preparedQuery(
                "INSERT INTO merge_suggestions(manager_id_a, manager_id_b, confidence, reason, status) "
              + "VALUES ($1, $2, 'SAME', 'same person', 'pending')")
            .execute(Tuple.of(low, high)).mapEmpty());

        JsonObject out = await(service.getMergeSuggestions(adminAuth, 20, 0));
        JsonObject suggestion = out.getJsonArray("data").getJsonObject(0);

        assertNotNull(suggestion.getJsonObject("managerA").getString("slug"),
            "each side must show the URL it is on today");
        assertNotNull(suggestion.getJsonObject("managerB").getString("slug"));
        assertEquals("emma-davis", suggestion.getString("resultingSlug"),
            "and the payload must say where the survivor ends up, since the merge decides it");
    }

    private String insertUser(String auth0Id, String username, String role) throws Exception {
        await(pool.preparedQuery(
            "INSERT INTO users(auth0_id, email, username, first_name, last_name, role) " +
            "VALUES ($1,$2,$3,$4,$5,$6)")
            .execute(Tuple.of(auth0Id, username + "@test.com", username, "Test", "User", role)));
        return auth0Id;
    }

    private UUID findUserId(String auth0Id) throws Exception {
        return await(pool
            .preparedQuery("SELECT id FROM users WHERE auth0_id = $1")
            .execute(Tuple.of(auth0Id))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private long insertApprovedManager(String name, String company, String title) throws Exception {
        return await(pool.preparedQuery(
            "INSERT INTO managers(name,company,title,image,status,approval_status,overall_rating,reviews_count,category_averages) " +
            "VALUES ($1,$2,$3,'img','active','approved',0,0,'{}') RETURNING id")
            .execute(Tuple.of(name, company, title))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private long insertGhostManager(String name, String company, String title) throws Exception {
        return await(pool.preparedQuery(
            "INSERT INTO managers(name,company,title,image,status,approval_status,overall_rating,reviews_count,category_averages) " +
            "VALUES ($1,$2,$3,'img','active','ghost',0,0,'{}') RETURNING id")
            .execute(Tuple.of(name, company, title))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private long insertSearchCreatedPendingManager(String name, String company, String title,
                                                    UUID searchCreatedByUserId) throws Exception {
        return await(pool.preparedQuery(
            "INSERT INTO managers(name,company,title,status,approval_status,overall_rating,reviews_count,category_averages," +
            "submitted_by,search_created_by_user_id) " +
            "VALUES ($1,$2,$3,'active','pending_approval',0,0,'{}',$4,$4) RETURNING id")
            .execute(Tuple.of(name, company, title, searchCreatedByUserId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static ServiceException assertServiceException(Future<?> future) {
        try {
            future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            fail("Expected future to fail");
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ServiceException se) return se;
            fail("Expected ServiceException but got: " + e.getCause());
            return null;
        } catch (Exception e) {
            fail("Unexpected exception: " + e);
            return null;
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
