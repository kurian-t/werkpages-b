package org.werkpages.integration;

import io.vertx.core.Future;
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

import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.service.MeteredCall;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The hard spend cap, and what happens to the money when a worker does not come back.
 *
 * <h2>The number these tests exist because of</h2>
 *
 * <p>On 2026-12-02 an automated pass produced 1,098 verdicts in five hours and cost about $30, of
 * which roughly 950 were about rows that were already published and could not be acted on. There
 * was no cap, no reservation and no record of what had already been asked.
 */
@Testcontainers
@DisplayName("The AI budget cap is enforced by the database")
class AiBudgetIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("werkpages_test")
        .withUsername("test")
        .withPassword("test");

    static Pool pool;
    static AiBudgetRepository budget;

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
            new PoolOptions().setMaxSize(12));

        budget = new AiBudgetRepository(pool);
    }

    @AfterAll
    static void tearDownAll() {
        if (pool != null) pool.close();
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE ai_budget_reservations, ai_budget_days").execute());
    }

    // ── the cap ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("eight concurrent workers with budget for three: EXACTLY three proceed")
    void concurrentWorkersCannotBothConcludeThereIsRoom() throws Exception {
        /*
          THE FAILURE THIS PREVENTS. Eight workers each reading a balance and each deciding there
          is room all proceed, and the cap is advisory. The precedent for the fix is in this same
          repository: AnonymousGhostSlotRepository.claim, whose comment says "One statement, so two
          concurrent searches from the same address cannot both succeed."

          Budget 30 cents, 10 cents a call, eight workers racing. Three may win and five must not.
        */
        List<Future<AiBudgetRepository.Reservation>> attempts = new ArrayList<>();
        for (int worker = 0; worker < 8; worker++) {
            attempts.add(budget.reserve(AiBudgetRepository.WS_NEW_CANDIDATES, 30, 10,
                                        "fingerprint-" + worker, AiBudgetRepository.OP_IDENTITY));
        }

        int granted = 0, refused = 0;
        for (Future<AiBudgetRepository.Reservation> attempt : attempts) {
            AiBudgetRepository.Reservation result = await(attempt);
            if (result.granted()) granted++;
            else {
                refused++;
                assertEquals(AiBudgetRepository.REFUSED_CAP, result.refusal());
            }
        }

        assertEquals(3, granted, "three calls fit in thirty cents at ten cents each");
        assertEquals(5, refused, "and the other five must make no call at all");

        Row day = await(budget.today(AiBudgetRepository.WS_NEW_CANDIDATES)).orElseThrow();
        assertEquals(30, day.getInteger("reserved_cents"));
        assertTrue(day.getInteger("reserved_cents") <= day.getInteger("cap_cents"),
            "ai_budget_day_within_cap makes an over-reservation unrepresentable, so if this ever "
          + "fails the constraint has been removed rather than the arithmetic being wrong");
    }

    @Test
    @DisplayName("the same operation twice is refused by the fingerprint, and the cents come back")
    void aDuplicateOperationIsRefusedAndNotCharged() throws Exception {
        AiBudgetRepository.Reservation first = await(budget.reserve(
            AiBudgetRepository.WS_RESEARCH, 100, 10, "same-claim", AiBudgetRepository.OP_RESEARCH));
        assertTrue(first.granted());

        AiBudgetRepository.Reservation second = await(budget.reserve(
            AiBudgetRepository.WS_RESEARCH, 100, 10, "same-claim", AiBudgetRepository.OP_RESEARCH));
        assertFalse(second.granted());
        assertEquals(AiBudgetRepository.REFUSED_DUPLICATE, second.refusal());

        /*
          AND THE REFUSED WORKER'S CENTS ARE RELEASED. The conditional UPDATE has already added
          them by the time the unique index refuses the reservation row, so not giving them back
          would let a duplicated cluster silently consume the day's budget while making one call.
        */
        Row day = await(budget.today(AiBudgetRepository.WS_RESEARCH)).orElseThrow();
        assertEquals(10, day.getInteger("reserved_cents"),
            "one operation, one charge, however many workers submitted it");
    }

    @Test
    @DisplayName("each workstream has its own cap, so the cheap one cannot spend the dear one's")
    void workstreamsAreBudgetedSeparately() throws Exception {
        /*
          The whole reason for four ledgers. One job with one budget over the pending queue and the
          four thousand already-published rows is what made the expensive half of the spend
          invisible: the published-quality workstream has an order of magnitude less and cannot
          reach into anybody else's.
        */
        assertTrue(await(budget.reserve(AiBudgetRepository.WS_PUBLISHED_QUALITY, 10, 10,
                                        "pq-1", AiBudgetRepository.OP_IDENTITY)).granted());
        assertFalse(await(budget.reserve(AiBudgetRepository.WS_PUBLISHED_QUALITY, 10, 10,
                                         "pq-2", AiBudgetRepository.OP_IDENTITY)).granted(),
            "published-profile review is spent out at ten cents");

        assertTrue(await(budget.reserve(AiBudgetRepository.WS_NEW_CANDIDATES, 300, 10,
                                        "nc-1", AiBudgetRepository.OP_IDENTITY)).granted(),
            "and incoming candidates are unaffected, which is the priority order the operator "
          + "asked for");
    }

    @Test
    @DisplayName("the cap is written once a day and a restart with a bigger one cannot respend it")
    void theCapIsNotReReadAtEveryReservation() throws Exception {
        await(budget.reserve(AiBudgetRepository.WS_NEW_CANDIDATES, 20, 20, "a",
                             AiBudgetRepository.OP_IDENTITY));

        // A redeploy with a larger configured cap. The day row already exists, so ON CONFLICT DO
        // NOTHING leaves the original cap in place.
        AiBudgetRepository.Reservation afterRestart = await(budget.reserve(
            AiBudgetRepository.WS_NEW_CANDIDATES, 5000, 20, "b",
            AiBudgetRepository.OP_IDENTITY));

        assertFalse(afterRestart.granted(),
            "a cap re-read at reservation time would let a restart spend a half-spent day twice, "
          + "which is how the daily timer reset by deployment behaved");
        assertEquals(20, await(budget.today(AiBudgetRepository.WS_NEW_CANDIDATES))
            .orElseThrow().getInteger("cap_cents"));
    }

    // ── settlement ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("settling at the actual cost releases the unused remainder")
    void theUnusedRemainderIsReleasedSoThroughputIsNotCapOverReservation() throws Exception {
        AiBudgetRepository.Reservation r = await(budget.reserve(
            AiBudgetRepository.WS_RESEARCH, 100, 10, "f1", AiBudgetRepository.OP_RESEARCH));
        await(budget.markDispatched(r.reservationId()));
        await(budget.settleActual(r.reservationId(), 3));

        Row day = await(budget.today(AiBudgetRepository.WS_RESEARCH)).orElseThrow();
        assertEquals(3, day.getInteger("reserved_cents"),
            "seven of the ten come back, which is why throughput is higher than cap/reserved "
          + "while the cap stays hard");
        assertEquals(3, day.getInteger("settled_cents"));
    }

    // ── recovery, which turns on dispatch and not on a timeout ──────────────

    @Test
    @DisplayName("a worker killed BEFORE dispatch has its reservation released")
    void aRequestThatNeverLeftIsReleased() throws Exception {
        AiBudgetRepository.Reservation r = await(budget.reserve(
            AiBudgetRepository.WS_NEW_CANDIDATES, 100, 25, "never-left",
            AiBudgetRepository.OP_IDENTITY));
        // No markDispatched: the worker died between reserving and sending.
        await(pool.preparedQuery(
                "UPDATE ai_budget_reservations SET reserved_at = now() - interval '1 hour' "
              + "WHERE id = $1").execute(Tuple.of(r.reservationId())));

        int[] counts = await(budget.recoverStale(15));

        assertEquals(1, counts[0], "released");
        assertEquals(0, counts[1], "and not settled");
        assertEquals("released", stateOf(r.reservationId()));
        assertEquals(0, await(budget.today(AiBudgetRepository.WS_NEW_CANDIDATES))
            .orElseThrow().getInteger("reserved_cents"),
            "the request never left, so nothing can have been billed and the cents come back");
    }

    @Test
    @DisplayName("a worker killed AFTER dispatch settles at the MAXIMUM, not released")
    void aRequestThatMayHaveBeenBilledIsNeverReleased() throws Exception {
        /*
          THE CONTRADICTION THIS RESOLVES.

          An earlier design released a crashed worker's reservation after a timeout while settling a
          provider timeout at maximum. Those two rules cannot both be right: both cases are "we do
          not know whether the provider processed it", and one of them assumed not billable.

          The rule is that once a request may have reached the provider, it is assumed billable
          until established otherwise. The asymmetry is deliberate: releasing wrongly spends money
          that was not budgeted, settling wrongly costs some throughput for a day, and only the
          second is recoverable.
        */
        AiBudgetRepository.Reservation r = await(budget.reserve(
            AiBudgetRepository.WS_NEW_CANDIDATES, 100, 25, "in-flight",
            AiBudgetRepository.OP_IDENTITY));
        await(budget.markDispatched(r.reservationId()));
        await(pool.preparedQuery(
                "UPDATE ai_budget_reservations SET reserved_at = now() - interval '1 hour' "
              + "WHERE id = $1").execute(Tuple.of(r.reservationId())));

        int[] counts = await(budget.recoverStale(15));

        assertEquals(0, counts[0], "NOT released");
        assertEquals(1, counts[1], "settled at the maximum");
        assertEquals("settled", stateOf(r.reservationId()));
        assertEquals(25, actualOf(r.reservationId()),
            "settled at the reserved maximum: overcounting is the safe direction");
        assertEquals(25, await(budget.today(AiBudgetRepository.WS_NEW_CANDIDATES))
            .orElseThrow().getInteger("settled_cents"));
    }

    @Test
    @DisplayName("a dispatched reservation cannot be released, whatever a caller asks for")
    void theDatabaseRefusesToReleaseSomethingThatMayHaveBeenBilled() throws Exception {
        AiBudgetRepository.Reservation r = await(budget.reserve(
            AiBudgetRepository.WS_RESEARCH, 100, 10, "dispatched",
            AiBudgetRepository.OP_RESEARCH));
        await(budget.markDispatched(r.reservationId()));

        assertFalse(await(budget.release(r.reservationId(), "a caller asking wrongly")),
            "release is guarded on dispatched_at IS NULL, so the ambiguous case cannot be "
          + "released by a mistake at a call site");
        assertEquals("dispatched", stateOf(r.reservationId()));
    }

    // ── the bounded maximum ──────────────────────────────────────────────────

    @Test
    @DisplayName("the reservation is a bounded maximum above what a call of that shape costs")
    void theReservationBoundsTheRealCost() {
        /*
          Measured against reality: 1,098 verdicts cost about $30, roughly 2.7 cents each, at about
          1,800 input and 120 output tokens plus up to two searches. The reservation for that shape
          must be AT OR ABOVE it, because an estimate cannot enforce a cap - a call that runs over
          its estimate has already happened.
        */
        int reserved = MeteredCall.boundedCents(4000, 2048, 2);
        int actual   = MeteredCall.actualCents(1800, 120, 2);

        assertTrue(reserved >= actual,
            "reserved " + reserved + " must be at least the real " + actual);
        assertTrue(reserved > 0, "a reservation of zero would make the cap meaningless, because "
                               + "any number of free calls fits inside any budget");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private String stateOf(long reservationId) throws Exception {
        return await(pool.preparedQuery("SELECT state FROM ai_budget_reservations WHERE id = $1")
            .execute(Tuple.of(reservationId))
            .map(rs -> rs.iterator().next().getString("state")));
    }

    private int actualOf(long reservationId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT actual_cents FROM ai_budget_reservations WHERE id = $1")
            .execute(Tuple.of(reservationId))
            .map(rs -> rs.iterator().next().getInteger("actual_cents")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
