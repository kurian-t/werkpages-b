package org.werkpages.rest;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.api.contract.RouterFactoryOptions;
import io.vertx.ext.web.api.contract.openapi3.OpenAPI3RouterFactory;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Analytics Readiness intersection filter, through the REAL router built from
 * {@code openapi.yaml} - the one MainVerticle boots with.
 *
 * <h2>What this proves, and what it deliberately does not</h2>
 *
 * <p><b>It proves the declared enum matches what the dashboard offers.</b> Every cohort kind the
 * filter control lists has to be in {@code filterType}'s enum, or the request is refused with a 400
 * <b>before the handler runs</b> and no service test can see it. Dropping one kind from the enum
 * was tried and {@link #everyFilterableKindIsDeclared} failed on it, which is the realistic future
 * mistake: a sixth kind added to the UI and not to the spec.
 *
 * <p><b>It does NOT prove the parameters are declared at all</b>, and that was worth finding out.
 * This validator IGNORES a query parameter the specification does not mention rather than refusing
 * it, so deleting both parameters from {@code openapi.yaml} leaves every "passes validation" test
 * here green while the request simply arrives without them. That was measured, not assumed.
 *
 * <p>So the lesson from {@link GeoNullableValidationTest} does not transfer, and this class must
 * not be read as though it had. There the hazard was a request BODY property: an undeclared or
 * non-nullable property is a hard 400, which is how the {@code /find} auto-create flow broke more
 * than once. A query parameter is the opposite case. An undeclared one is dropped, which is milder
 * and quieter: the dashboard would show unnarrowed figures that look exactly like narrowed ones.
 * Nothing at this layer catches that. What catches it is the browser test in
 * {@code admin-analytics-readiness.spec.ts}, "narrowing to another cohort sends both halves and
 * says what is on screen", which reads the request URL the dashboard actually sends and asserts
 * both parameters are on it.
 *
 * <p>Security handlers are off, so a request that passes validation reaches the stub and reads 200.
 * These tests say nothing about who may call the endpoint; the endpoint is admin-only and
 * {@code withReadiness} resolves an admin before it reads a row.
 */
class ReadinessFilterValidationTest {

    static Vertx vertx;
    static HttpServer server;
    static WebClient client;
    static int port;

    private static final String DIMENSION = "/api/admin/analytics-readiness/dimension";

    @BeforeAll
    static void setUp() throws Exception {
        vertx = Vertx.vertx();

        CompletableFuture<Router> routerCf = new CompletableFuture<>();
        OpenAPI3RouterFactory.create(vertx, "openapi.yaml", ar -> {
            if (ar.failed()) { routerCf.completeExceptionally(ar.cause()); return; }
            OpenAPI3RouterFactory rf = ar.result();
            rf.setOptions(new RouterFactoryOptions().setRequireSecurityHandlers(false));
            rf.addHandlerByOperationId("analyticsReadinessDimension", ctx ->
                ctx.response().setStatusCode(200)
                    .putHeader("content-type", "application/json").end("{}"));
            routerCf.complete(rf.getRouter());
        });
        Router router = routerCf.get(30, TimeUnit.SECONDS);

        server = vertx.createHttpServer().requestHandler(router).listen(0)
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        port = server.actualPort();
        client = WebClient.create(vertx,
            new WebClientOptions().setDefaultHost("localhost").setDefaultPort(port));
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (client != null) client.close();
        if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private int get(String path) throws Exception {
        HttpResponse<Buffer> resp = client.get(path)
            .send().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
        return resp.statusCode();
    }

    // ── the intersection reaches the handler ─────────────────────────────────

    @Test
    void anIntersectionPassesValidation() throws Exception {
        assertEquals(200, get(DIMENSION + "?type=industry&filterType=country&filterKey=Canada"),
            "the ordinary drill-down request must reach the handler. See the class note: this "
            + "would also pass if the parameters were not declared, because an undeclared query "
            + "parameter is ignored. It is here to pin the case that is supposed to work, not as "
            + "proof that the spec declares it");
    }

    @Test
    void everyFilterableKindIsDeclared() throws Exception {
        for (String kind : new String[] { "industry", "company", "country", "role_family", "seniority" }) {
            assertEquals(200, get(DIMENSION + "?type=platform&filterType=" + kind + "&filterKey=x"),
                kind + " is offered in the dashboard's filter list, so the spec has to accept it");
        }
    }

    @Test
    void aCompanyIdFilterKeyPassesValidation() throws Exception {
        // A company cohort's key is its row id as a string, which is still a string parameter.
        assertEquals(200, get(DIMENSION + "?type=country&filterType=company&filterKey=412"));
    }

    @Test
    void aKeyWithSpacesAndPunctuationPassesValidation() throws Exception {
        // Country and company keys are whatever is in the data, not an enum.
        assertEquals(200, get(DIMENSION
            + "?type=industry&filterType=country&filterKey=United%20States"));
        assertEquals(200, get(DIMENSION
            + "?type=industry&filterType=company&filterKey=O%27Brien%20%26%20Sons"));
    }

    @Test
    void theUnnarrowedRequestStillPassesValidation() throws Exception {
        assertEquals(200, get(DIMENSION + "?type=industry"),
            "the parameters are optional: adding them must not have made the plain view a 400");
    }

    // ── the tests with real reach: the enum is active and correct ───────────

    /**
     * A kind outside the enum is refused by the specification, before any code of ours runs.
     *
     * <p>This is the one assertion here that changes with the spec, and it is what makes
     * {@link #everyFilterableKindIsDeclared} mean something: the enum is genuinely enforced, so a
     * kind being inside it is a fact rather than a coincidence.
     */
    @Test
    void aKindOutsideTheEnumIsRefusedByTheSpecItself() throws Exception {
        assertEquals(400, get(DIMENSION + "?type=industry&filterType=platform&filterKey=platform"),
            "platform narrows nothing: every rating is on the platform. The handler refuses it as "
            + "well, as a guard against the enum being widened later, but the spec refuses it "
            + "first");
        assertEquals(400, get(DIMENSION + "?type=industry&filterType=nonsense&filterKey=x"));
    }

    @Test
    void anUnknownCohortKindIsStillRefused() throws Exception {
        assertEquals(400, get(DIMENSION + "?type=nonsense"));
    }
}
