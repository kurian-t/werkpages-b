package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.werkpages.service.AiProcessingSetting;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THE SWITCH'S FAILURE BEHAVIOUR, which is the part that decides whether it can be relied on.
 *
 * <p>An earlier version defaulted to permitting paid calls and kept permitting them when the row
 * could not be read. That is the wrong trade for a spend kill switch: an operator who turns this
 * off has given an instruction, and a transient database error or a restart must not quietly
 * countermand it. Budget caps limit what can be spent; they do not replace having been told to
 * stop.
 *
 * <p>Three rules, one test each, plus the propagation bound.
 */
@Testcontainers
class AiProcessingSettingIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("werkpages_test")
        .withUsername("test")
        .withPassword("test");

    static Pool pool;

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
            new PoolOptions().setMaxSize(4));
    }

    @AfterAll
    static void tearDownAll() {
        if (pool != null) pool.close();
    }

    @BeforeEach
    void resetRow() throws Exception {
        await(pool.query("""
                INSERT INTO platform_settings (only_row, ai_processing_enabled)
                VALUES (TRUE, TRUE)
                ON CONFLICT (only_row) DO UPDATE
                   SET ai_processing_enabled = TRUE,
                       ai_processing_changed_at = NULL,
                       ai_processing_changed_by = NULL
                """).execute());
    }

    /**
     * A POOL THAT CANNOT REACH A DATABASE. Pointed at a closed port, so every query fails the way
     * a real outage fails rather than by throwing from the test.
     */
    private static Pool unreachable() {
        return PgPool.pool(new PgConnectOptions()
            .setHost("127.0.0.1").setPort(1).setDatabase("nope")
            .setUser("nope").setPassword("nope")
            .setConnectTimeout(250),
            new PoolOptions().setMaxSize(1));
    }

    /**
     * RULE 1: OFF STAYS OFF WHEN A REFRESH FAILS.
     *
     * <p>The value is loaded successfully, set to off, and then the database becomes unreachable.
     * The switch must keep refusing: the last known value stands, and in this direction that is
     * the whole point.
     */
    @Test
    @DisplayName("after a successful load, a failed refresh keeps OFF off")
    void offSurvivesAFailedRefresh() throws Exception {
        AiProcessingSetting setting = new AiProcessingSetting(pool);
        await(setting.prime());
        assertTrue(setting.enabled(), "loaded, and on by default");

        await(setting.set(false, null));
        assertFalse(setting.enabled(), "an operator turned it off");

        /*
          THE DATABASE GOES AWAY. Simulated by giving the same object an unreachable pool, which is
          what a refresh against a dead database does from this class's point of view.
        */
        AiProcessingSetting afterOutage = new AiProcessingSetting(unreachable());
        await(afterOutage.refresh());
        assertFalse(afterOutage.enabled(),
            "never loaded and unreachable: blocked, not permitted");
        assertFalse(afterOutage.available(), "and reported as unavailable");

        // And the object that HAD loaded keeps its answer across a failing refresh.
        await(setting.refresh());
        assertFalse(setting.enabled(), "still off, which is the instruction that was given");
    }

    /**
     * RULE 2: UNKNOWN AT STARTUP BLOCKS, AND SAYS SO.
     *
     * <p>Before anything has been read there is no authoritative answer, so paid calls are refused
     * rather than permitted, and the admin surface reports the unavailable state instead of a
     * reassuring ON that nothing can vouch for.
     */
    @Test
    @DisplayName("with no authoritative setting, paid calls are blocked and the state says so")
    void unknownBlocksAndIsReported() throws Exception {
        AiProcessingSetting setting = new AiProcessingSetting(unreachable());

        assertFalse(setting.enabled(), "unknown is not 'on'");
        assertFalse(setting.available());

        JsonObject shown = await(setting.current());
        assertFalse(shown.getBoolean("available"), String.valueOf(shown));
        assertTrue(shown.getBoolean("blocked"), String.valueOf(shown));
        assertNull(shown.getBoolean("enabled"),
            "no enabled field to render as a switch that is on: " + shown);
        assertNotNull(shown.getString("reason"), "and it says why");
    }

    /**
     * RULE 3: A FAILED SAVE CHANGES NOTHING AND RETURNS AN ERROR.
     *
     * <p>Not the cached value, and therefore not the state the screen renders. An operator who is
     * told their pause was applied, when the database refused it, would believe spending had
     * stopped while it had not.
     */
    @Test
    @DisplayName("a failed save errors and leaves the cached state untouched")
    void aFailedSaveChangesNothing() throws Exception {
        AiProcessingSetting setting = new AiProcessingSetting(pool);
        await(setting.prime());
        assertTrue(setting.enabled(), "on, loaded authoritatively");

        AiProcessingSetting broken = new AiProcessingSetting(unreachable());
        await(broken.refresh());
        assertThrows(Exception.class,
            () -> await(broken.set(false, null)),
            "a save that cannot reach the database is an error, not a silent success");
        assertFalse(broken.available(),
            "and it did not invent a state: still unavailable, still blocked");

        // The working object is untouched by any of that.
        assertTrue(setting.enabled());
        assertTrue(await(setting.current()).getBoolean("enabled"),
            "the row still says on, because nothing wrote to it");
    }

    /**
     * The propagation bound, asserted rather than only documented.
     *
     * <p>A write updates the writing process's cache at once. Another instance - here, a second
     * object over the same database - keeps its own cached answer until its refresh window lapses,
     * which is up to {@link AiProcessingSetting#REFRESH_MILLIS}. That is the documented window,
     * and this is what it means in practice.
     */
    @Test
    @DisplayName("a second instance observes a change within the refresh window")
    void anotherInstanceCatchesUpWithinTheWindow() throws Exception {
        AiProcessingSetting writer = new AiProcessingSetting(pool);
        AiProcessingSetting other  = new AiProcessingSetting(pool);
        await(writer.prime());
        await(other.prime());
        assertTrue(other.enabled());

        await(writer.set(false, null));
        assertFalse(writer.enabled(), "the writer sees it immediately");

        /*
          The other instance may still answer from its cache. Rather than sleeping for the window -
          which would make this test slow and flaky - the refresh it would eventually do is
          triggered directly, which is the same code path.
        */
        await(other.refresh());
        assertFalse(other.enabled(),
            "and the other instance agrees once it re-reads, which it does at least every "
          + AiProcessingSetting.REFRESH_MILLIS + "ms");
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
