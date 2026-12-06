package org.werkpages.rest;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.api.contract.RouterFactoryOptions;
import io.vertx.ext.web.api.contract.openapi3.OpenAPI3RouterFactory;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.repository.CandidateDecisionRepository;
import org.werkpages.repository.CandidateEvidenceRepository;
import org.werkpages.repository.EditRepository;
import org.werkpages.repository.IdentitySuppressionRepository;
import org.werkpages.repository.ManagerCandidateRepository;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.NotificationRepository;
import org.werkpages.repository.ReviewRepository;
import org.werkpages.repository.SearchObservationRepository;
import org.werkpages.repository.SessionRepository;
import org.werkpages.repository.SessionRepository.Product;
import org.werkpages.repository.UserRepository;
import org.werkpages.rest.handlers.AdminHandler;
import org.werkpages.rest.handlers.ManagersHandler;
import org.werkpages.service.AdminService;
import org.werkpages.service.DiscoveryTypes;
import org.werkpages.service.ManagerDiscoveryService;
import org.werkpages.service.RoleService;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The discovery pipeline as ONE CHAIN, over real HTTP, with a legitimate admin credential.
 *
 * <h2>Why this file exists</h2>
 *
 * <p>The same reason {@code AdminModerationJourneyIntegrationTest} does, and the complaint it was
 * written for applies again word for word. The discovery work was verified at three layers and
 * never as one chain: {@code ManagerDiscoveryIntegrationTest} calls the service directly against a
 * real database, the Playwright specs drive a real browser against mocked routes, and the unit
 * tests cover the rules. Each is sound, and between them sat the thing that actually breaks - a
 * route declared in {@code openapi.yaml} and never wired to a handler, a security handler the
 * operation does not require, a body the spec types differently from the handler, a 409 arriving
 * as a 500. Every one of those passes all three suites and fails in a browser.
 *
 * <p>Two of them had already happened on this surface before this file existed. A comma inside an
 * unquoted YAML flow mapping stopped the server booting at all, and {@code POST
 * /api/managers/observe} answered 401 to every logged-out visitor because its {@code security: []}
 * was missing - which is silent, because the post is never awaited and its catch is empty.
 *
 * <h2>What is real here</h2>
 *
 * <p>The HTTP server and client. The router <b>built from the shipped {@code openapi.yaml}</b> by
 * the same factory {@code MainVerticle} boots with, including its request validation, with security
 * handlers REQUIRED - so an operation whose spec forgot its {@code security:} block cannot pass.
 * The real {@link RequestAuthenticator}. The real {@link SessionRepository}, {@link AdminService}
 * and {@link ManagerDiscoveryService} against a real PostgreSQL migrated by Flyway.
 *
 * <p><b>The admin session is legitimate, not a mock.</b> It is minted by
 * {@link SessionRepository#mint}, the same call the OAuth callback makes when somebody signs in
 * through Universal Login, and presented as the cookie a browser would send. The only thing absent
 * is Auth0 itself, which issues the ID token the callback exchanges BEFORE this session is minted;
 * everything downstream of that exchange is the production path.
 *
 * <h2>The journey, in the order an operator performs it</h2>
 *
 * <p>Observe anonymously, assemble, read the queue, read a candidate with its evidence, be refused
 * without a credential and with an ordinary account's, hold and hand back, be refused on a stale
 * revision, be refused by a gate an admin may not override, and finally dismiss. One fixture,
 * ordered, because eight independent fixtures would test eight screens and not the journey.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DiscoveryAdminJourneyIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("discovery_journey").withUsername("test").withPassword("test");

    private static final String CRON_SECRET = "cron-secret-not-under-test-here";

    static Vertx      vertx;
    static Pool       pool;
    static HttpServer server;
    static WebClient  client;

    /** Genuinely minted, both of them. */
    static String adminSession;
    static String ordinarySession;

    static ManagerCandidateRepository candidates;
    static CandidateEvidenceRepository evidence;
    static IdentitySuppressionRepository suppressions;
    static UUID adminId;

    static long candidateId;
    static int  candidateRevision;

    @BeforeAll
    void boot() throws Exception {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations(migrationLocation()).load().migrate();

        vertx = Vertx.vertx();
        pool = PgPool.pool(vertx, new PgConnectOptions()
            .setHost(postgres.getHost()).setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername()).setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(5));

        UserRepository    users    = new UserRepository(pool);
        ManagerRepository managers = new ManagerRepository(pool);
        ReviewRepository  reviews  = new ReviewRepository(pool);
        AdminService admin = new AdminService(users, managers, reviews,
            new EditRepository(pool), new NotificationRepository(pool));

        SearchObservationRepository observations = new SearchObservationRepository(pool);
        candidates   = new ManagerCandidateRepository(pool);
        evidence     = new CandidateEvidenceRepository(pool);
        suppressions = new IdentitySuppressionRepository(pool);

        /*
          No research service and no identity resolver: both are metered, and a test that reached
          a provider would either need live credentials or skip itself, which is how a test comes
          to prove nothing. What is under test here is the HTTP chain, not the model.
        */
        ManagerDiscoveryService discovery = new ManagerDiscoveryService(pool, observations,
            candidates, evidence, new CandidateDecisionRepository(pool), suppressions,
            new AiBudgetRepository(pool), managers, admin, null);

        AdminHandler adminHandler = new AdminHandler(admin, null, null,
            // A RoleService only so the constructor is the shipped one; nothing here reaches it.
            new RoleService(new org.werkpages.repository.RoleAliasRepository(pool)))
            .withDiscovery(discovery);
        ManagersHandler managersHandler = new ManagersHandler(null, vertx, null)
            .withDiscovery(discovery);

        SessionRepository sessions = new SessionRepository(pool, Product.WERKPAGES);

        CompletableFuture<Router> built = new CompletableFuture<>();
        OpenAPI3RouterFactory.create(vertx, "openapi.yaml", ar -> {
            if (ar.failed()) { built.completeExceptionally(ar.cause()); return; }
            OpenAPI3RouterFactory rf = ar.result();
            rf.setOptions(new RouterFactoryOptions().setMountNotImplementedHandler(true));
            /*
              SECURITY HANDLERS REQUIRED, left at the factory's default. The validation-only tests
              in this package disable it; here it must not be disabled, because it is itself an
              assertion: the factory refuses to build unless every secured operation has its
              handler, so an endpoint whose spec forgot `security:` fails this suite instead of
              being wide open in production.
            */
            rf.addSecurityHandler("bearerAuth",
                new RequestAuthenticator(CRON_SECRET, sessions::touch, null));
            rf.addHandlerByOperationId("recordSearchObservation",              managersHandler::handleObserve);
            rf.addHandlerByOperationId("adminDiscoveryQueue",                  adminHandler::handleDiscoveryQueue);
            rf.addHandlerByOperationId("adminDiscoveryCandidate",              adminHandler::handleDiscoveryCandidate);
            rf.addHandlerByOperationId("adminDiscoveryMetrics",                adminHandler::handleDiscoveryMetrics);
            rf.addHandlerByOperationId("adminDiscoveryLockCandidate",          adminHandler::handleDiscoveryLock);
            rf.addHandlerByOperationId("adminDiscoveryUnlockCandidate",        adminHandler::handleDiscoveryUnlock);
            rf.addHandlerByOperationId("adminDiscoveryPublishCandidate",       adminHandler::handleDiscoveryPublish);
            rf.addHandlerByOperationId("adminDiscoveryDismissCandidate",       adminHandler::handleDiscoveryDismiss);
            rf.addHandlerByOperationId("adminDiscoveryAssociateCandidate",     adminHandler::handleDiscoveryAssociate);
            rf.addHandlerByOperationId("adminDiscoveryCombineCandidate",       adminHandler::handleDiscoveryCombine);
            rf.addHandlerByOperationId("adminDiscoveryUncombineCandidate",     adminHandler::handleDiscoveryUncombine);
            rf.addHandlerByOperationId("adminDiscoverySplitCandidate",         adminHandler::handleDiscoverySplit);
            rf.addHandlerByOperationId("adminDiscoverySuppressIdentity",       adminHandler::handleDiscoverySuppress);
            built.complete(rf.getRouter());
        });
        Router router = built.get(60, TimeUnit.SECONDS);

        server = vertx.createHttpServer().requestHandler(router).listen(0)
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        client = WebClient.create(vertx, new WebClientOptions()
            .setDefaultHost("127.0.0.1").setDefaultPort(server.actualPort()));

        adminId      = insertUser("auth0|discovery-admin",    "discoveryadmin",    "admin");
        UUID ordinary = insertUser("auth0|discovery-ordinary", "discoveryordinary", "user");
        adminSession    = await(sessions.mint(adminId,  "JourneyTest/1.0", new byte[32]));
        ordinarySession = await(sessions.mint(ordinary, "JourneyTest/1.0", new byte[32]));
    }

    @AfterAll
    void shutDown() {
        if (client != null) client.close();
        if (server != null) server.close();
        if (pool != null) pool.close();
        if (vertx != null) vertx.close();
    }

    // ── the journey ──────────────────────────────────────────────────────────

    /**
     * An anonymous visitor's observation is accepted, and that is the whole point of the endpoint.
     *
     * <p>A 401 here is the bug this test exists to catch: the operation needs {@code security: []}
     * in the spec, and without it every logged-out visitor's observation is refused with no
     * symptom at all, because the post is never awaited and its catch is empty. Most searches are
     * made by logged-out visitors, so the pipeline would simply be fed nothing.
     */
    @Test @Order(1)
    void anAnonymousObservationIsAccepted() throws Exception {
        HttpResponse<Buffer> res = client.post("/api/managers/observe")
            .sendJsonObject(new JsonObject()
                .put("kind", "search_submitted")
                .put("name", "Alan Smith")
                .put("company", "Halverson Logistics")
                .put("title", "Dispatch Lead")
                .put("captureToken", UUID.randomUUID().toString())
                .put("searchAttemptId", UUID.randomUUID().toString()))
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);

        assertEquals(202, res.statusCode(), res.bodyAsString());
        assertTrue(res.bodyAsJsonObject().getBoolean("recorded"), res.bodyAsString());
        assertEquals(1, count("search_observations"));
        // AND NO MANAGER. An observation is not a row any profile page knows about.
        assertEquals(0, count("managers"));
    }

    /** The queue needs a credential, and the refusal is a 401 rather than a 500 or an empty list. */
    @Test @Order(2)
    void theQueueRefusesAnAnonymousCaller() throws Exception {
        assertEquals(401, get("/api/admin/discovery/candidates", null).statusCode());
        assertEquals(401, get("/api/admin/discovery/metrics", null).statusCode());
    }

    /**
     * An ordinary signed-in account is refused, and this is the case a hidden button does not cover.
     *
     * <p>They have a real, valid session. The refusal has to come from the authorization check in
     * the handler, not from the absence of a credential, and the two are different code paths.
     */
    @Test @Order(3)
    void anOrdinaryAccountIsRefused() throws Exception {
        HttpResponse<Buffer> res = get("/api/admin/discovery/candidates", ordinarySession);
        assertEquals(403, res.statusCode(), res.bodyAsString());
    }

    @Test @Order(4)
    void theAdminReadsTheQueueAndItsThreeLists() throws Exception {
        candidateId = seedCandidate("Alan Smith", "Halverson Logistics", "Dispatch Lead");

        HttpResponse<Buffer> needsYou =
            get("/api/admin/discovery/candidates?queue=needs-you", adminSession);
        assertEquals(200, needsYou.statusCode(), needsYou.bodyAsString());
        JsonObject body = needsYou.bodyAsJsonObject();
        assertEquals("needs-you", body.getString("queue"));
        assertEquals(1, body.getJsonArray("candidates").size());
        assertEquals(1, (int) body.getInteger("needsYouTotal"));
        candidateRevision = body.getJsonArray("candidates").getJsonObject(0).getInteger("revision");

        /*
          AWAITING IS NOT A TASK LIST, and the three lists answering differently is the measurement
          this whole surface exists to produce. One list where every row reads as work cannot tell
          an operator how much work they have.
        */
        HttpResponse<Buffer> awaiting =
            get("/api/admin/discovery/candidates?queue=awaiting", adminSession);
        assertEquals(200, awaiting.statusCode());
        assertEquals(0, awaiting.bodyAsJsonObject().getJsonArray("candidates").size());
    }

    /**
     * The detail card, with the one flag that answers "may this publish".
     *
     * <p>Both evidence rows read {@code person_at_company} about the same person and both name a
     * URL. One had a passage retrieved from the page; the other is an imported verdict carrying a
     * model's prose. {@code validates} is the only thing that distinguishes them, and a card
     * showing the outcome alone would make them look identical.
     */
    @Test @Order(5)
    void theCandidateCardMarksWhichEvidenceCounts() throws Exception {
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
            "alan smith@halverson logistics", CandidateEvidenceRepository.OUTCOME_SUPPORTS,
            "https://halverson.example/news",
            "Halverson Logistics announced that Alan Smith will lead dispatch.",
            "claude-test", 1, CandidateEvidenceRepository.SOURCE_RESEARCH,
            true, "fetched_and_matched", 200));
        await(evidence.record(null, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
            "alan smith@halverson logistics", CandidateEvidenceRepository.OUTCOME_UNVERIFIED,
            "https://halverson.example/other", "a model claimed support and nothing was retrieved",
            "claude-old", 1, CandidateEvidenceRepository.SOURCE_IMPORTED_VERDICT,
            false, "not_attempted", null));

        HttpResponse<Buffer> res =
            get("/api/admin/discovery/candidates/" + candidateId, adminSession);
        assertEquals(200, res.statusCode(), res.bodyAsString());
        JsonObject card = res.bodyAsJsonObject();

        assertEquals("Alan Smith", card.getJsonObject("fields").getJsonObject("name")
                                       .getString("value"));
        JsonArray rows = card.getJsonArray("evidence");
        assertEquals(2, rows.size(), card.encode());

        int validating = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (Boolean.TRUE.equals(rows.getJsonObject(i).getBoolean("validates"))) validating++;
        }
        assertEquals(1, validating,
            "only the retrieved passage validates, and the card must say so: " + rows.encode());
    }

    @Test @Order(6)
    void holdingAndHandingBackGoThroughTheSameRoute() throws Exception {
        HttpResponse<Buffer> held =
            post("/api/admin/discovery/candidates/" + candidateId + "/lock", adminSession,
                 new JsonObject().put("note", "mine for now"));
        assertEquals(200, held.statusCode(), held.bodyAsString());
        assertEquals("admin_locked", held.bodyAsJsonObject().getString("state"));

        HttpResponse<Buffer> back =
            post("/api/admin/discovery/candidates/" + candidateId + "/unlock", adminSession,
                 new JsonObject());
        assertEquals(200, back.statusCode(), back.bodyAsString());
        assertEquals("needs_admin_review", back.bodyAsJsonObject().getString("state"),
            "unlocking hands it back; it does not declare it fine");
        candidateRevision = back.bodyAsJsonObject().getInteger("revision");
    }

    /**
     * A STALE REVISION IS A 409, not a 500 and not a silent overwrite.
     *
     * <p>Two admins on one screen must not both act on a row one of them has already changed, and
     * the status code is the whole of how the page knows to say so and reload. This is exactly the
     * class of defect that passes a service test and a mocked browser test and fails in use.
     */
    @Test @Order(7)
    void aStaleRevisionIsRefusedWithAConflict() throws Exception {
        HttpResponse<Buffer> res =
            post("/api/admin/discovery/candidates/" + candidateId + "/dismiss", adminSession,
                 new JsonObject().put("revision", candidateRevision - 1).put("note", "stale"));

        assertEquals(409, res.statusCode(), res.bodyAsString());
        /*
          `message`, not `error`. ManagersHandler.handleError renders a ServiceException as
          {"message": ...} while this handler's own body validation renders {"error": ...}, so a
          caller has to read both - which the admin page did not, and would have shown a generic
          "that did not work" in place of every reason the server gave. Found here.
        */
        assertTrue(res.bodyAsJsonObject().getString("message").contains("changed since you loaded"),
            res.bodyAsString());
        assertEquals("needs_admin_review", stateOf(candidateId), "and nothing moved");
    }

    /** A body without the revision is a 400 from the handler, not a guess at what was meant. */
    @Test @Order(8)
    void anActionWithoutARevisionIsRefused() throws Exception {
        HttpResponse<Buffer> res =
            post("/api/admin/discovery/candidates/" + candidateId + "/dismiss", adminSession,
                 new JsonObject().put("note", "no revision"));
        assertEquals(400, res.statusCode(), res.bodyAsString());
    }

    /**
     * AN ADMIN OVERRIDES THE POLICY AND NEVER THE GATES.
     *
     * <p>A suppressed identity is somebody who asked to be removed. No admin convenience outranks
     * that, and the check runs at the moment of the write rather than when the queue was drawn,
     * because a suppression can arrive between somebody opening the page and pressing the button.
     */
    @Test @Order(9)
    void anAdminCannotPublishASuppressedIdentity() throws Exception {
        await(suppressions.suppress(null, "alan smith", "halverson logistics",
                                    "removal_request", "asked to be removed", adminId));

        HttpResponse<Buffer> res =
            post("/api/admin/discovery/candidates/" + candidateId + "/publish", adminSession,
                 new JsonObject().put("revision", candidateRevision)
                                 .put("note", "looks fine to me"));

        assertEquals(400, res.statusCode(), res.bodyAsString());
        assertTrue(res.bodyAsJsonObject().getString("message").contains("cannot be published"),
            res.bodyAsString());
        assertEquals(0, count("managers"), "and nothing was created");
        assertEquals("needs_admin_review", stateOf(candidateId));
    }

    @Test @Order(10)
    void theAdminDismissesItAndTheQueueEmpties() throws Exception {
        HttpResponse<Buffer> res =
            post("/api/admin/discovery/candidates/" + candidateId + "/dismiss", adminSession,
                 new JsonObject().put("revision", candidateRevision).put("note", "keystrokes"));

        assertEquals(200, res.statusCode(), res.bodyAsString());
        assertEquals("dismissed", res.bodyAsJsonObject().getString("state"));

        JsonObject queue = get("/api/admin/discovery/candidates?queue=needs-you", adminSession)
            .bodyAsJsonObject();
        assertEquals(0, queue.getJsonArray("candidates").size());
        assertEquals(0, (int) queue.getInteger("needsYouTotal"),
            "the number the whole project is for, and it should trend to this");
    }

    /** Metrics answers for an admin, over the same chain, with the same credential. */
    @Test @Order(11)
    void metricsAnswersForTheAdmin() throws Exception {
        HttpResponse<Buffer> res = get("/api/admin/discovery/metrics?days=7", adminSession);
        assertEquals(200, res.statusCode(), res.bodyAsString());
        assertNotNull(res.bodyAsJsonObject());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private HttpResponse<Buffer> get(String path, String session) throws Exception {
        var req = client.get(path);
        if (session != null) req.putHeader("Cookie", "__Host-wp_session=" + session);
        return req.send().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private HttpResponse<Buffer> post(String path, String session, JsonObject body)
            throws Exception {
        var req = client.post(path);
        if (session != null) req.putHeader("Cookie", "__Host-wp_session=" + session);
        return req.sendJsonObject(body)
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private long seedCandidate(String name, String company, String title) throws Exception {
        JsonObject fields = new JsonObject()
            .put("name",    field(name))
            .put("company", field(company))
            .put("title",   field(title));
        return await(pool.preparedQuery("""
                INSERT INTO manager_candidates (fields, confidences, state, expires_at)
                VALUES ($1, '{}'::jsonb, 'needs_admin_review', now() + interval '90 days')
                RETURNING id
                """).execute(Tuple.of(fields))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static JsonObject field(String value) {
        return new JsonObject().put("value", value).put("source", "test")
                               .put("because", "journey fixture").put("variants", 1);
    }

    private String stateOf(long id) throws Exception {
        return await(candidates.byId(id)).getString("state");
    }

    private int count(String table) throws Exception {
        return await(pool.query("SELECT count(*)::int AS n FROM " + table).execute()
            .map(rs -> rs.iterator().next().getInteger("n")));
    }

    private UUID insertUser(String auth0Id, String username, String role) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO users(auth0_id, email, username, first_name, last_name, role) "
              + "VALUES ($1,$2,$3,'Test','User',$4) RETURNING id")
            .execute(Tuple.of(auth0Id, auth0Id + "@test.com", username, role))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private static String migrationLocation() {
        String shared = System.getenv("PLATFORM_MIGRATIONS_DIR");
        if (shared != null && !shared.isBlank()) {
            if (!Files.isDirectory(Paths.get(shared))) {
                throw new IllegalStateException("PLATFORM_MIGRATIONS_DIR is not a directory: " + shared);
            }
            return "filesystem:" + Paths.get(shared).toAbsolutePath().normalize();
        }
        return "classpath:db/migrations";
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
