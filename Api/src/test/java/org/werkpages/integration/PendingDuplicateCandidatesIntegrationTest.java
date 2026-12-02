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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.*;
import org.werkpages.service.AdminService;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "THIS MAY ALREADY EXIST", ON THE PENDING ROW IT IS ABOUT.
 *
 * <h2>What this is for</h2>
 *
 * <p>Clearing a pending manager that duplicates a live profile meant leaving the queue for the
 * merge tab, searching for the live row by hand, merging, and navigating back. The queue now
 * carries its own candidates so the decision happens where it is made.
 *
 * <h2>Why the predicate is worth a test of its own</h2>
 *
 * <p>Because a wrong candidate here does not look wrong. It is a suggestion beside a merge
 * button, and a merge is the one admin action that cannot be undone by pressing something else:
 * two people's ratings end up on one profile and nothing afterwards says they were ever apart.
 * Too narrow and the feature does nothing; too wide and it invites exactly that mistake. So each
 * half of the predicate is pinned here: the name distance, the employer match, and the statuses
 * that count as live.
 */
@Testcontainers
class PendingDuplicateCandidatesIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("pending_duplicates")
        .withUsername("test")
        .withPassword("test");

    static Pool              pool;
    static ManagerRepository managers;
    static AdminService      admin;

    long acmeId;
    long otherCoId;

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
        managers = new ManagerRepository(pool);
        admin = new AdminService(new UserRepository(pool), managers, new ReviewRepository(pool),
                                 new EditRepository(pool), new NotificationRepository(pool),
                                 new CompanyRepository(pool), new MergeSuggestionsRepository(pool),
                                 pool);
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (pool != null) pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE notifications, manager_url_history, company_stats_live").execute());
        await(pool.query("TRUNCATE reviews, managers, users, companies CASCADE").execute());
        acmeId    = insertCompany("Acme Logistics");
        otherCoId = insertCompany("Brightwater Foods");
    }

    // ── what counts as a candidate ───────────────────────────────────────────

    @Test
    void theSameNameAtTheSameEmployerIsOffered() throws Exception {
        long live    = insertLive("Dale Winterbourne", "Acme Logistics", acmeId, 4);
        long pending = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);

        List<Row> found = lookalikesFor(pending);
        assertEquals(1, found.size(), "the obvious case, and the one the queue exists to catch");
        assertEquals(live, found.get(0).getLong("id"));
        assertEquals(0, found.get(0).getInteger("name_distance"), "an exact spelling match");
    }

    @Test
    void aNameWithinTwoEditsIsOffered() throws Exception {
        insertLive("Jon Baker", "Acme Logistics", acmeId, 2);
        long pending = insertPending("John Baker", "Acme Logistics", acmeId);

        List<Row> found = lookalikesFor(pending);
        assertEquals(1, found.size(), "Jon/John is the misspelling this is actually for");
        assertEquals(1, found.get(0).getInteger("name_distance"));
    }

    @Test
    void aNameThreeEditsAwayIsNotOffered() throws Exception {
        insertLive("Katherine Shaw", "Acme Logistics", acmeId, 2);
        long pending = insertPending("Kathy Shaw", "Acme Logistics", acmeId);

        assertTrue(lookalikesFor(pending).isEmpty(),
            "the bound has to hold somewhere, and a nickname is a judgement no distance can make");
    }

    @Test
    void aMISTYPEDEmployerIsStillTheSameEmployer() throws Exception {
        /*
          THE COMMONEST REAL DUPLICATE, and an exact employer match misses it completely.

          Found by running the predicate over a real queue rather than over a fixture: "Bob
          Burgers" at IB sitting beside "Bob Burgers" at IBM. Two characters apart, plainly one
          person, and invisible. Widening costs one suggestion a human dismisses; nothing merges
          on a candidate, so missing a duplicate is the worse error of the two.
        */
        long live = await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ('Bob Burgers','IBM',$1,'Manager','active','approved',0,3,'{}'::jsonb,$2,'CA')"
              + " RETURNING id")
            .execute(Tuple.of(acmeId, uniqueSlug("bob-ibm")))
            .map(rs -> rs.iterator().next().getLong("id")));
        long pending = await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ('Bob Burgers','IB',NULL,'Manager','active','pending_approval',0,0,"
              + "'{}'::jsonb,$1,'CA') RETURNING id")
            .execute(Tuple.of(uniqueSlug("bob-ib")))
            .map(rs -> rs.iterator().next().getLong("id")));

        List<Row> found = lookalikesFor(pending);
        assertEquals(1, found.size(), "IB and IBM are two characters apart");
        assertEquals(live, found.get(0).getLong("id"));
    }

    @Test
    void anEmployerThatIsAPREFIXOfTheOtherIsStillTheSameEmployer() throws Exception {
        long live = await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ('Dale Winterbourne','Acme Logistics Canada',NULL,'Manager','active',"
              + "'approved',0,2,'{}'::jsonb,$1,'CA') RETURNING id")
            .execute(Tuple.of(uniqueSlug("dale-canada")))
            .map(rs -> rs.iterator().next().getLong("id")));
        long pending = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);

        assertEquals(live, lookalikesFor(pending).get(0).getLong("id"),
            "a division suffix is not a different employer");
    }

    @Test
    void aTwOCHARACTEREmployerIsNotAPrefixOfEverything() throws Exception {
        /*
          The guard on the rule above. Without the three-character floor, an employer typed as
          "I" would offer every company beginning with I as the same place.
        */
        await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ('Dale Winterbourne','Interlake Steamship',NULL,'Manager','active',"
              + "'approved',0,2,'{}'::jsonb,$1,'CA')")
            .execute(Tuple.of(uniqueSlug("dale-interlake"))));
        long pending = await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ('Dale Winterbourne','In',NULL,'Manager','active','pending_approval',0,0,"
              + "'{}'::jsonb,$1,'CA') RETURNING id")
            .execute(Tuple.of(uniqueSlug("dale-in")))
            .map(rs -> rs.iterator().next().getLong("id")));

        assertTrue(lookalikesFor(pending).isEmpty(), "two characters is not an employer");
    }

    @Test
    void theSameNameAtADIFFERENTEmployerIsNotOffered() throws Exception {
        insertLive("Dale Winterbourne", "Brightwater Foods", otherCoId, 9);
        long pending = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);

        assertTrue(lookalikesFor(pending).isEmpty(),
            "the employer match is what stops every namesake in the country being a candidate");
    }

    @Test
    void anEmployerNEITHERROWNAMESIsNotAMatchOnEmployer() throws Exception {
        /*
          THE EMPTY-STRING JOIN.

          Without the guard, two rows that name no company at all satisfy '' = '' and every
          nameless pending row offers every other nameless manager as its duplicate - the exact
          suggestion most likely to be acted on, because both rows look equally bare.
        */
        long live    = insertLiveNoCompany("Dale Winterbourne");
        long pending = insertPendingNoCompany("Dale Winterbourne");

        assertTrue(lookalikesFor(pending).isEmpty(),
            "two unknown employers are not the same employer");
        assertNotEquals(live, pending);
    }

    // ── what counts as live ──────────────────────────────────────────────────

    @Test
    void aGhostIsOfferedBecauseAGhostIsLive() throws Exception {
        long ghost   = insertWithStatus("Dale Winterbourne", "Acme Logistics", acmeId, "ghost", 0);
        long pending = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);

        List<Row> found = lookalikesFor(pending);
        assertEquals(1, found.size(), "ghost is published, so a duplicate of one is a real duplicate");
        assertEquals(ghost, found.get(0).getLong("id"));
    }

    @Test
    void anotherPendingRowIsNotOffered() throws Exception {
        insertPending("Dale Winterbourne", "Acme Logistics", acmeId);
        long pending = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);

        assertTrue(lookalikesFor(pending).isEmpty(),
            "merging one unpublished row into another decides nothing and publishes nothing");
    }

    @Test
    void aRejectedRowIsNotOffered() throws Exception {
        insertWithStatus("Dale Winterbourne", "Acme Logistics", acmeId, "rejected", 0);
        long pending = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);

        assertTrue(lookalikesFor(pending).isEmpty(),
            "a row an admin already refused must not come back as a merge target");
    }

    // ── order, and the payload ───────────────────────────────────────────────

    @Test
    void theBestMatchComesFirstAndTiesGoToTheMostRatedProfile() throws Exception {
        long oneEdit    = insertLive("Jon Baker",  "Acme Logistics", acmeId, 50);
        long exactThin  = insertLive("John Baker", "Acme Logistics", acmeId, 1);
        long exactThick = insertLive("John Baker", "Acme Logistics", acmeId, 12);
        long pending    = insertPending("John Baker", "Acme Logistics", acmeId);

        List<Long> order = new ArrayList<>();
        for (Row r : lookalikesFor(pending)) order.add(r.getLong("id"));

        assertEquals(List.of(exactThick, exactThin, oneEdit), order,
            "spelling first, then the profile with the most to lose by being split");
    }

    @Test
    void thePendingQueueCarriesTheCandidatesOnTheRowTheyBelongTo() throws Exception {
        String adminAuth = insertAdmin("auth0|pdc-admin", "PdcAdmin");
        long live    = insertLive("Dale Winterbourne", "Acme Logistics", acmeId, 4);
        long dupe    = insertPending("Dale Winterbourne", "Acme Logistics", acmeId);
        long unique  = insertPending("Ngozi Abara", "Acme Logistics", acmeId);

        JsonObject page = await(admin.getPendingManagers(adminAuth, 50, 0));
        JsonArray rows = page.getJsonArray("data");

        JsonObject dupeRow   = rowFor(rows, dupe);
        JsonObject uniqueRow = rowFor(rows, unique);

        JsonArray candidates = dupeRow.getJsonArray("duplicateCandidates");
        assertEquals(1, candidates.size(), "attached to the row it is about");
        assertEquals(live, candidates.getJsonObject(0).getLong("id"));
        assertEquals(4, candidates.getJsonObject(0).getInteger("reviewsCount"),
            "how much the live profile has to lose, which is what decides the merge");

        assertEquals(0, uniqueRow.getJsonArray("duplicateCandidates").size(),
            "and EMPTY on the rows that resemble nothing, which is most of them");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private List<Row> lookalikesFor(long pendingId) throws Exception {
        List<Row> out = new ArrayList<>();
        await(managers.findLiveLookalikes(List.of(pendingId))).forEach(out::add);
        return out;
    }

    private JsonObject rowFor(JsonArray rows, long id) {
        for (int i = 0; i < rows.size(); i++) {
            JsonObject o = rows.getJsonObject(i);
            if (o.getLong("id") == id) return o;
        }
        throw new AssertionError("pending manager " + id + " was not in the queue");
    }

    private long insertCompany(String name) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO companies (name, slug, status) VALUES ($1,$2,'ghost') RETURNING id")
            .execute(Tuple.of(name, name.toLowerCase().replace(' ', '-')))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private long insertLive(String name, String company, long companyId, int reviews)
            throws Exception {
        return insertWithStatus(name, company, companyId, "approved", reviews);
    }

    private long insertWithStatus(String name, String company, long companyId,
                                  String status, int reviews) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO managers (name, company, company_id, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ($1,$2,$3,'Manager','active',$4,0,$5,'{}'::jsonb,$6,'CA') RETURNING id")
            .execute(Tuple.of(name, company, companyId, status, reviews, uniqueSlug(name)))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private long insertPending(String name, String company, long companyId) throws Exception {
        return insertWithStatus(name, company, companyId, "pending_approval", 0);
    }

    private long insertLiveNoCompany(String name) throws Exception {
        return insertNoCompany(name, "approved");
    }

    private long insertPendingNoCompany(String name) throws Exception {
        return insertNoCompany(name, "pending_approval");
    }

    private long insertNoCompany(String name, String status) throws Exception {
        return await(pool.preparedQuery(
                // company is NOT NULL on this table, so "no employer" is the empty string
                // rather than NULL - which is the case the guard in the predicate is about.
                "INSERT INTO managers (name, company, title, status, approval_status,"
              + " overall_rating, reviews_count, category_averages, slug, country) "
              + "VALUES ($1,'','Manager','active',$2,0,0,'{}'::jsonb,$3,'CA') RETURNING id")
            .execute(Tuple.of(name, status, uniqueSlug(name)))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private String insertAdmin(String auth0Id, String username) throws Exception {
        await(pool.preparedQuery(
                "INSERT INTO users (auth0_id, email, username, role) VALUES ($1,$2,$3,'admin')")
            .execute(Tuple.of(auth0Id, username + "@test.com", username)));
        return auth0Id;
    }

    private static String uniqueSlug(String name) {
        return name.toLowerCase().replace(' ', '-') + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
