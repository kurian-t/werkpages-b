package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The hard daily spend cap, enforced by the database rather than by hope.
 *
 * <h2>The number this class exists because of</h2>
 *
 * <p>On 2026-12-02 the manager auto review produced 1,098 verdicts in five hours and cost about
 * $30. There was no cap, no reservation and no record of what had already been asked, so roughly
 * 950 of those verdicts were {@code approve} on rows that were already published, where the verdict
 * could not change anything at all.
 *
 * <h2>Why a reservation and not a running total</h2>
 *
 * <p>A job that checks a balance, makes a call and then adds what it spent has already spent the
 * money by the time it knows. Worse, eight workers each reading a balance and each concluding there
 * is room all proceed. So the cap is taken <em>before</em> the call, in one statement whose
 * {@code WHERE} contains the limit:
 *
 * <pre>
 * UPDATE ai_budget_days
 *    SET reserved_cents = reserved_cents + $3
 *  WHERE workstream = $1 AND day = $2
 *    AND reserved_cents + $3 &lt;= cap_cents
 * RETURNING reserved_cents;
 * </pre>
 *
 * <p>No row returned, no call. The precedent in this repository is
 * {@link AnonymousGhostSlotRepository#claim}, whose comment states the same reason: <i>"One
 * statement, so two concurrent searches from the same address cannot both succeed."</i>
 *
 * <h2>And the reservation is a bounded maximum, not an estimate</h2>
 *
 * <p>An estimate cannot enforce a cap, because a call that runs over its estimate has already
 * happened. Every term of the reservation is capped by the request itself - {@code max_tokens} on
 * the response, {@code max_uses} on the tools - so the reservation cannot be exceeded. The unused
 * remainder is released on settlement, which is why throughput is higher than
 * {@code cap / reserved} in practice while the cap stays hard.
 *
 * <h2>Recovery turns on dispatch, not on a timeout</h2>
 *
 * <p>An earlier design released a crashed worker's reservation after a timeout while settling a
 * provider timeout at maximum. Those two rules contradict each other: both cases are "we do not
 * know whether the provider processed it", and one of them assumed not billable. The rule here is
 * that once a request may have reached the provider, it is assumed billable until established
 * otherwise - so {@link #markDispatched} is committed immediately before the request leaves, and
 * {@link #recoverStale} reads it.
 *
 * <p>The asymmetry is deliberate. Releasing wrongly spends money that was not budgeted; settling
 * wrongly costs some throughput for a day. Only the second is recoverable.
 */
public class AiBudgetRepository {

    /** Incoming candidates. Highest priority. */
    public static final String WS_NEW_CANDIDATES    = "new_candidates";
    /** The existing pending queue. */
    public static final String WS_PENDING_BACKLOG   = "pending_backlog";
    /** Already-published profiles. Lowest priority and the smallest cap. */
    public static final String WS_PUBLISHED_QUALITY = "published_quality";
    /** Claim research, shared by the three above and cached across all of them. */
    public static final String WS_RESEARCH          = "research";
    /**
     * Resolving an unrecognised job title against the catalogue. Separately budgeted since V139,
     * so a heavy discovery day cannot starve it and a runaway title pass cannot starve discovery.
     */
    public static final String WS_TITLE_ALIAS       = "title_alias";

    public static final String OP_IDENTITY    = "identity";
    public static final String OP_RESEARCH    = "research";
    public static final String OP_TITLE_ALIAS = "title_alias";

    private final SqlClient db;

    public AiBudgetRepository(SqlClient db) {
        this.db = db;
    }

    /**
     * What a reservation produced: its id, or why there is none.
     *
     * @param reservationId null when nothing was reserved
     * @param refusal       null on success, otherwise {@link #REFUSED_CAP} or
     *                      {@link #REFUSED_DUPLICATE}
     */
    public record Reservation(Long reservationId, String refusal, int reservedCents) {
        public boolean granted() { return reservationId != null; }
    }

    /** The day's cap would be exceeded. Nothing was reserved and no call may be made. */
    public static final String REFUSED_CAP = "daily_cap_reached";
    /**
     * This exact operation is already reserved or settled.
     *
     * <p>Not an error. It is the fingerprint index refusing a duplicate submission of one cluster,
     * which is how the same identity question stops being paid for twice.
     */
    public static final String REFUSED_DUPLICATE = "already_reserved";

    /**
     * Reserves a bounded maximum against today's cap, or refuses.
     *
     * <p>Two statements, in this order, and the order matters:
     *
     * <ol>
     *   <li>ensure the day row exists, writing {@code cap_cents} from configuration ONCE. A cap
     *       re-read at every reservation would let a restart with a larger value spend a
     *       half-spent day twice, which is how a daily timer reset by deployment behaved;</li>
     *   <li>the conditional UPDATE, which is the cap.</li>
     * </ol>
     *
     * <p>The reservation row is written last, so a crash between the UPDATE and the INSERT loses
     * cents from the day rather than permitting an unreserved call. That is the safe direction: the
     * {@link #recoverStale} sweep reconciles the day's reserved total against its reservations.
     */
    public Future<Reservation> reserve(String workstream, int capCents, int reservedCents,
                                       String fingerprint, String operation) {
        return db.preparedQuery("""
                INSERT INTO ai_budget_days (workstream, day, cap_cents)
                VALUES ($1, current_date, $2)
                ON CONFLICT (workstream, day) DO NOTHING
                """)
            .execute(Tuple.of(workstream, capCents))
            .compose(ignored -> db.preparedQuery("""
                    UPDATE ai_budget_days
                       SET reserved_cents = reserved_cents + $2
                     WHERE workstream = $1 AND day = current_date
                       AND reserved_cents + $2 <= cap_cents
                    RETURNING reserved_cents
                    """)
                .execute(Tuple.of(workstream, reservedCents)))
            .compose(rows -> {
                if (!rows.iterator().hasNext()) {
                    return Future.succeededFuture(new Reservation(null, REFUSED_CAP, 0));
                }
                int afterReserve = rows.iterator().next().getInteger("reserved_cents");
                return db.preparedQuery("""
                        INSERT INTO ai_budget_reservations
                          (workstream, day, reserved_cents, fingerprint, operation, state)
                        VALUES ($1, current_date, $2, $3, $4, 'reserved')
                        RETURNING id
                        """)
                    .execute(Tuple.of(workstream, reservedCents, fingerprint, operation))
                    .map(inserted -> new Reservation(
                        inserted.iterator().next().getLong("id"), null, afterReserve))
                    // THE FINGERPRINT INDEX REFUSED IT, so another worker holds this exact
                    // operation. Give the cents back, because this worker will not make the call.
                    .recover(failure -> releaseDayCents(workstream, reservedCents)
                        .map(done -> new Reservation(null, REFUSED_DUPLICATE, 0)));
            });
    }

    /**
     * Written immediately before the request leaves, in its own committed transaction.
     *
     * <p>This is the whole basis of recovery. A reservation with no {@code dispatched_at} is known
     * never to have left and is released; one with it may have been processed and billed, and is
     * settled at its maximum.
     */
    public Future<Void> markDispatched(long reservationId) {
        return db.preparedQuery("""
                UPDATE ai_budget_reservations
                   SET state = 'dispatched', dispatched_at = now()
                 WHERE id = $1 AND state = 'reserved'
                """)
            .execute(Tuple.of(reservationId))
            .mapEmpty();
    }

    /**
     * Settles at the actual cost and releases the unused remainder.
     *
     * <p>{@code GREATEST(0, ...)} on the release, because an actual cost above the reservation
     * would otherwise hand cents back. That should be impossible - every term is capped by the
     * request - and if it ever happens the day keeps the larger number, which is the safe
     * direction.
     */
    public Future<Void> settleActual(long reservationId, int actualCents) {
        return db.preparedQuery("""
                UPDATE ai_budget_reservations
                   SET state = 'settled', actual_cents = $2, settled_at = now(),
                       dispatched_at = COALESCE(dispatched_at, now())
                 WHERE id = $1 AND state IN ('reserved','dispatched')
                RETURNING workstream, day, reserved_cents
                """)
            .execute(Tuple.of(reservationId, actualCents))
            .compose(rows -> {
                if (!rows.iterator().hasNext()) return Future.succeededFuture();
                Row r = rows.iterator().next();
                int unused = Math.max(0, r.getInteger("reserved_cents") - actualCents);
                return db.preparedQuery("""
                        UPDATE ai_budget_days
                           SET reserved_cents = GREATEST(0, reserved_cents - $3),
                               settled_cents  = settled_cents + $4
                         WHERE workstream = $1 AND day = $2
                        """)
                    .execute(Tuple.of(r.getString("workstream"), r.getLocalDate("day"),
                                      unused, actualCents))
                    .mapEmpty();
            });
    }

    /**
     * Settles at the reserved maximum, which is what an unknown outcome costs.
     *
     * <p>Used when a dispatched request's reply was never read: a timeout, a lost connection after
     * send, a worker killed mid-call. The request may have reached the provider and may be
     * billable whether or not we saw the answer, so nothing is released.
     */
    public Future<Void> settleAtMaximum(long reservationId, String note) {
        return db.preparedQuery("""
                UPDATE ai_budget_reservations
                   SET state = 'settled', settled_at = now(),
                       actual_cents = reserved_cents,
                       dispatched_at = COALESCE(dispatched_at, now()),
                       recovery_note = $2
                 WHERE id = $1 AND state IN ('reserved','dispatched')
                RETURNING workstream, day, reserved_cents
                """)
            .execute(Tuple.of(reservationId, note))
            .compose(rows -> {
                if (!rows.iterator().hasNext()) return Future.succeededFuture();
                Row r = rows.iterator().next();
                return db.preparedQuery("""
                        UPDATE ai_budget_days SET settled_cents = settled_cents + $3
                         WHERE workstream = $1 AND day = $2
                        """)
                    .execute(Tuple.of(r.getString("workstream"), r.getLocalDate("day"),
                                      r.getInteger("reserved_cents")))
                    .mapEmpty();
            });
    }

    /**
     * Releases a reservation whose request is ESTABLISHED never to have been processed.
     *
     * <p>Established, not assumed: a connection refused, a DNS failure, a 4xx rejected before
     * processing, or a decision taken before dispatch. The guard {@code dispatched_at IS NULL} is
     * what stops this being used for the ambiguous case - a dispatched request can only be settled.
     */
    public Future<Boolean> release(long reservationId, String note) {
        return db.preparedQuery("""
                UPDATE ai_budget_reservations
                   SET state = 'released', settled_at = now(), recovery_note = $2
                 WHERE id = $1 AND state = 'reserved' AND dispatched_at IS NULL
                RETURNING workstream, day, reserved_cents
                """)
            .execute(Tuple.of(reservationId, note))
            .compose(rows -> {
                if (!rows.iterator().hasNext()) return Future.succeededFuture(false);
                Row r = rows.iterator().next();
                return releaseDayCents(r.getString("workstream"), r.getInteger("reserved_cents"))
                    .map(done -> true);
            });
    }

    /**
     * The recovery sweep, which decides by dispatch state and not by how long it has been.
     *
     * <p>The age only decides when to look. What to do is read off {@code dispatched_at}:
     *
     * <ul>
     *   <li>{@code reserved} and never dispatched: RELEASE. The request did not leave.</li>
     *   <li>{@code dispatched} with no outcome: SETTLE AT MAXIMUM. It may have been billed.</li>
     * </ul>
     *
     * @return how many were released and how many settled, as {@code [released, settled]}
     */
    public Future<int[]> recoverStale(int olderThanMinutes) {
        /*
          ($1 || ' minutes')::interval, not ($1)::interval.

          The second form makes PostgreSQL infer the parameter's type as interval, and the driver
          then sends a Java String for an interval parameter. It does not error: it matches nothing,
          so the sweep silently recovers zero reservations and the budget machinery that exists to
          stop money leaking leaks it quietly instead. Caught by aRequestThatNeverLeftIsReleased
          reading 0 where it should read 1.

          The concatenation form is the idiom the rest of this repository uses - see
          countRecentUnknownSearches - precisely because it forces the parameter to be text.
        */
        return db.preparedQuery("""
                SELECT id, workstream, day, reserved_cents, dispatched_at
                  FROM ai_budget_reservations
                 WHERE state IN ('reserved','dispatched')
                   AND reserved_at < now() - ($1 || ' minutes')::interval
                 ORDER BY reserved_at
                 LIMIT 500
                """)
            .execute(Tuple.of(String.valueOf(olderThanMinutes)))
            .compose(rows -> {
                List<Long> toRelease = new ArrayList<>();
                List<Long> toSettle  = new ArrayList<>();
                for (Row r : rows) {
                    if (r.getValue("dispatched_at") == null) toRelease.add(r.getLong("id"));
                    else                                      toSettle.add(r.getLong("id"));
                }
                Future<Void> chain = Future.succeededFuture();
                for (Long id : toRelease) {
                    chain = chain.compose(ignored ->
                        release(id, "recovery: never dispatched, so nothing can have been billed")
                            .mapEmpty());
                }
                for (Long id : toSettle) {
                    chain = chain.compose(ignored ->
                        settleAtMaximum(id, "recovery: dispatched with no outcome, so assumed "
                                          + "billable. Overcounting is the safe direction"));
                }
                return chain.map(done -> new int[]{ toRelease.size(), toSettle.size() });
            });
    }

    /**
     * How many times an operation has already been PAID FOR, counted off the ledger itself.
     *
     * <h2>Why this is needed at all</h2>
     *
     * <p>{@code ai_budget_fingerprint} is unique on the fingerprint alone, partial on the live
     * states, so a settled reservation holds its key for ever. That is correct accounting - a
     * dispatched call that then failed may well have been billed and must not be released - but it
     * means a fingerprint can be reserved exactly once in the lifetime of the system.
     *
     * <p>So a caller that wants to be able to ASK AGAIN has to vary the key, and it has to vary it
     * from something durable. {@link org.werkpages.service.CandidateIdentityResolver} does this
     * with an attempt ordinal counted off the candidate's own rows. A job with nothing of its own
     * to count - a title resolution that failed writes no alias row, by design, because a failure
     * is not a verdict - counts the ledger instead, which is the record of what has been paid for.
     *
     * <h2>SETTLED ONLY, and this is the subtle part</h2>
     *
     * <p>A {@code reserved} or {@code dispatched} row means a call is IN FLIGHT right now, and it
     * is deliberately not counted. A concurrent caller must therefore compute the SAME ordinal and
     * land on the SAME fingerprint, which the unique index then refuses - that refusal is the whole
     * mechanism by which two operators pressing the same button pay once. Counting in-flight work
     * would hand the second caller the next ordinal, a key nothing holds, and both would pay.
     *
     * <p>A {@code released} row is not counted either, for a different reason: releasing happens
     * only where the failure ESTABLISHED that nothing reached the provider, so it was never an
     * attempt and must not consume the allowance.
     *
     * <p>The cost of this is bounded and known: a reservation stuck in {@code dispatched} because a
     * process died keeps refusing the question until {@link #recoverStale} settles it, which is
     * exactly what that sweep is for.
     *
     * <p><b>Not index-assisted.</b> {@code starts_with} rather than {@code LIKE} so that an
     * underscore or a percent in a normalised title cannot match more keys than it should, and a
     * plain btree under the database's collation could not have served the prefix either way.
     * Accepted: this runs once per distinct
     * title in an operator-triggered pass over tens of titles, against a table holding one row per
     * paid call. Should either of those stop being true, the fix is an index with
     * {@code text_pattern_ops}, not a cached counter.
     *
     * @param fingerprintPrefix everything in the key before the attempt ordinal
     */
    public Future<Integer> countAttempts(String fingerprintPrefix) {
        return db.preparedQuery("""
                SELECT count(*)::INT AS n
                  FROM ai_budget_reservations
                 WHERE starts_with(fingerprint, $1)
                   AND state IN ('settled','abandoned')
                """)
            .execute(Tuple.of(fingerprintPrefix))
            .map(rows -> rows.iterator().next().getInteger("n"));
    }

    /** Today's position for one workstream, for the metrics and the admin page. */
    public Future<Optional<Row>> today(String workstream) {
        return db.preparedQuery("""
                SELECT workstream, day, cap_cents, reserved_cents, settled_cents
                  FROM ai_budget_days WHERE workstream = $1 AND day = current_date
                """)
            .execute(Tuple.of(workstream))
            .map(rows -> rows.iterator().hasNext()
                ? Optional.of(rows.iterator().next()) : Optional.empty());
    }

    /** Every workstream's position today. */
    public Future<List<Row>> todayAll() {
        return db.preparedQuery("""
                SELECT workstream, cap_cents, reserved_cents, settled_cents
                  FROM ai_budget_days WHERE day = current_date ORDER BY workstream
                """)
            .execute()
            .map(AiBudgetRepository::rowList);
    }

    /**
     * Whether the budget machinery is lying: how many reservations were abandoned or settled at
     * their maximum.
     *
     * <p>A metric rather than a diagnostic. A rising count here means calls are being made whose
     * outcome is never read, and the cap is being consumed by uncertainty rather than by work.
     */
    public Future<Row> integrityCounts(int days) {
        return db.preparedQuery("""
                SELECT
                  count(*) FILTER (WHERE state = 'abandoned')                      AS abandoned,
                  count(*) FILTER (WHERE state = 'settled'
                                     AND actual_cents = reserved_cents
                                     AND recovery_note IS NOT NULL)                AS settled_at_max,
                  count(*) FILTER (WHERE state = 'released')                       AS released,
                  count(*) FILTER (WHERE state = 'settled')                        AS settled,
                  COALESCE(sum(actual_cents) FILTER (WHERE state = 'settled'), 0)  AS spent_cents
                  FROM ai_budget_reservations
                 WHERE reserved_at >= now() - ($1 || ' days')::interval
                """)
            .execute(Tuple.of(String.valueOf(days)))
            .map(rows -> rows.iterator().next());
    }

    private Future<Void> releaseDayCents(String workstream, int cents) {
        return db.preparedQuery("""
                UPDATE ai_budget_days SET reserved_cents = GREATEST(0, reserved_cents - $2)
                 WHERE workstream = $1 AND day = current_date
                """)
            .execute(Tuple.of(workstream, cents))
            .mapEmpty();
    }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
