package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The short-lived buffer of what visitors typed while searching.
 *
 * <h2>An observation is not a manager, and that is the entire point</h2>
 *
 * <p>The anonymous search capture writes a {@code pending_approval} row into {@code managers} about
 * 1.5 seconds after somebody stops typing. 780 of ~810 manager submissions in the 30 days to
 * 2026-12-02 arrived that way, and 132 were sitting in the moderation queue: about 76 of them
 * keystrokes of one name being corrected, 37 duplicates. Every one read as a person to review.
 *
 * <p>Recording an observation as an observation is what lets code tell a keystroke from a person.
 *
 * <h2>Fire and forget, always</h2>
 *
 * <p>Section 10 of the search-flow document: a visitor only knows they are searching, so no
 * challenge or error may appear on this path. Every write here therefore recovers to success. A
 * failed observation costs one row of learning; a failed search costs the visitor their search.
 */
public class SearchObservationRepository {

    private final SqlClient db;

    public SearchObservationRepository(SqlClient db) {
        this.db = db;
    }

    /**
     * Records one observation and returns its id, or null when it could not be written.
     *
     * <p>Null rather than a failure, for the reason above. The caller treats a null as "we learned
     * nothing from this one" and carries on.
     *
     * @param episodeToken     groups a sitting. Null when sessionStorage was unavailable
     * @param searchAttemptId  identifies ONE search operation, so a selection can resolve its own
     *                         subject rather than every candidate in the session
     * @param correlationId    pairs this with the legacy pending row the same request wrote
     */
    public Future<Long> record(UUID episodeToken, UUID searchAttemptId, UUID correlationId,
                               String kind, JsonObject payload, Long companyId, UUID userId,
                               Long selectedManagerId) {
        return db.preparedQuery("""
                INSERT INTO search_observations
                  (episode_token, search_attempt_id, correlation_id, kind, payload,
                   company_id, user_id, selected_manager_id)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
                RETURNING id
                """)
            .execute(Tuple.of(episodeToken, searchAttemptId, correlationId, kind,
                              payload == null ? new JsonObject() : payload,
                              companyId, userId, selectedManagerId))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next().getLong("id") : null)
            .otherwise(failure -> {
                System.err.println("search observation not recorded: " + failure.getMessage());
                return null;
            });
    }

    /**
     * One sitting's observations, newest last, bounded.
     *
     * <p>The window is applied to the gap between CONSECUTIVE observations rather than to the age
     * of the first, which is what makes a long careful session one session: somebody typing for
     * twenty minutes with no gap over ten is one sitting, and a tab reopened an hour later is not.
     * The gap arithmetic is in {@code SessionAssembler}; this returns the token's rows in order and
     * lets the caller cut them.
     *
     * <p>Bounded by the caller's limit because an unbounded session makes an unbounded identity
     * call, and a bounded reservation needs a bounded input.
     */
    public Future<List<Row>> byEpisode(UUID episodeToken, int limit) {
        if (episodeToken == null) return Future.succeededFuture(List.of());
        return db.preparedQuery("""
                SELECT id, episode_token, search_attempt_id, correlation_id, kind, payload,
                       company_id, user_id, selected_manager_id, observed_at
                  FROM search_observations
                 WHERE episode_token = $1
                 ORDER BY observed_at, id
                 LIMIT $2
                """)
            .execute(Tuple.of(episodeToken, limit))
            .map(SearchObservationRepository::rowList);
    }

    /** One observation by id, or null when it has expired. */
    public Future<Row> byId(long id) {
        return db.preparedQuery("""
                SELECT id, episode_token, search_attempt_id, correlation_id, kind, payload,
                       company_id, user_id, selected_manager_id, observed_at
                  FROM search_observations WHERE id = $1
                """)
            .execute(Tuple.of(id))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Episode tokens with observations that no candidate has consumed yet, oldest first.
     *
     * <p>The pipeline's work queue, and it reads {@code processed_at} rather than the absence of a
     * membership row.
     *
     * <p>Membership was the first answer and it was wrong. An observation the gate refuses -
     * suppressed, high profile, not a name - produces no candidate and therefore no membership row,
     * so it stays unprocessed forever. Reading oldest first, those rows sort to the front of every
     * batch and starve the queue for the seven days until retention removes them: a handful of
     * suppressed searches would stop the pipeline seeing anything new.
     *
     * <p>The marker costs one UPDATE per sitting, off the hot search path - the sweep writes it, not
     * the request - and it holds nothing about the person.
     */
    public Future<List<UUID>> unprocessedEpisodes(int limit) {
        return db.preparedQuery("""
                SELECT o.episode_token
                  FROM search_observations o
                 WHERE o.episode_token IS NOT NULL
                   AND o.processed_at IS NULL
                 GROUP BY o.episode_token
                 ORDER BY min(o.observed_at)
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(rows -> {
                List<UUID> out = new ArrayList<>();
                for (Row r : rows) out.add(r.getUUID("episode_token"));
                return out;
            });
    }

    /**
     * Tokenless observations no candidate has consumed, oldest first.
     *
     * <p>They cluster with nothing by themselves, which is the documented consequence of a browser
     * without sessionStorage. They are still processed: each becomes its own single-observation
     * session, goes through cross-session retrieval like any other, and can join an existing
     * candidate on content. Dropping them would silently discard every private-window search.
     */
    public Future<List<Row>> unprocessedTokenless(int limit) {
        return db.preparedQuery("""
                SELECT o.id, o.episode_token, o.search_attempt_id, o.correlation_id, o.kind,
                       o.payload, o.company_id, o.user_id, o.selected_manager_id, o.observed_at
                  FROM search_observations o
                 WHERE o.episode_token IS NULL
                   AND o.processed_at IS NULL
                 ORDER BY o.observed_at, o.id
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(SearchObservationRepository::rowList);
    }

    /**
     * Marks a sitting's observations as considered, whatever the outcome was.
     *
     * <p>Called on every path, including the ones that create nothing. An observation the gate
     * refused is still an observation the pipeline has finished with, and the alternative is a work
     * queue that re-reads it every two minutes for a week.
     */
    public Future<Integer> markEpisodeProcessed(UUID episodeToken) {
        if (episodeToken == null) return Future.succeededFuture(0);
        return db.preparedQuery("""
                UPDATE search_observations SET processed_at = now()
                 WHERE episode_token = $1 AND processed_at IS NULL
                """)
            .execute(Tuple.of(episodeToken))
            .map(RowSet::rowCount)
            .otherwise(0);
    }

    /** The same, for the tokenless observations that each form their own sitting. */
    public Future<Integer> markProcessed(List<Long> observationIds) {
        if (observationIds == null || observationIds.isEmpty()) {
            return Future.succeededFuture(0);
        }
        return db.preparedQuery("""
                UPDATE search_observations SET processed_at = now()
                 WHERE id = ANY($1) AND processed_at IS NULL
                """)
            .execute(Tuple.of(observationIds.toArray(new Long[0])))
            .map(RowSet::rowCount)
            .otherwise(0);
    }

    /**
     * Deletes observations past the retention window.
     *
     * <p>DELETE rather than nulling the payload. A row whose only meaningful column is empty is a
     * row that still says somebody searched at a particular second, and the structure worth keeping
     * is already in {@code candidate_observations}, which has no foreign key here precisely so it
     * survives this.
     *
     * @return how many were removed
     */
    public Future<Integer> deleteExpired(int retentionDays, int batchLimit) {
        return db.preparedQuery("""
                DELETE FROM search_observations
                 WHERE id IN (
                   SELECT id FROM search_observations
                    WHERE observed_at < now() - ($1 || ' days')::interval
                    ORDER BY observed_at
                    LIMIT $2)
                """)
            .execute(Tuple.of(String.valueOf(retentionDays), batchLimit))
            .map(RowSet::rowCount);
    }

    /**
     * Erases every observation naming a person, for a removal request.
     *
     * <p>Matched on the normalised name inside the payload rather than on an id, because the point
     * of a removal request is that no row should be reachable from the person's name afterwards,
     * and the payload is the only place the name lives.
     *
     * <p>Runs on the caller's connection so the erasure and the suppression insert are one
     * transaction. Half an erasure is worse than none: it leaves the data and loses the record that
     * removal was asked for.
     */
    public Future<Integer> eraseByNormalizedName(SqlConnection conn, String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return Future.succeededFuture(0);
        }
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                DELETE FROM search_observations
                 WHERE lower(regexp_replace(trim(coalesce(payload->>'name','')), '\\s+', ' ', 'g'))
                       = $1
                """)
            .execute(Tuple.of(normalizedName))
            .map(RowSet::rowCount);
    }

    /**
     * The dual-write reconciliation, pairwise and NOT by count.
     *
     * <p>Comparing aggregate counts cannot work. The two streams are deliberately not equivalent -
     * this one also records explicit searches, company selections and manager selections - and a
     * missing observation plus a duplicate manager write cancel out in a count and read as zero
     * drift. So each side carries the correlation id written by the one request that produced both,
     * and reconciliation looks for unpaired records on either side.
     *
     * @return a row with {@code observations_without_manager} and {@code managers_without_observation}
     */
    public Future<Row> reconcileDualWrite(int windowHours) {
        return db.preparedQuery("""
                WITH window_bounds AS (
                    SELECT now() - ($1 || ' hours')::interval AS since
                ),
                obs AS (
                    SELECT correlation_id
                      FROM search_observations, window_bounds
                     WHERE observed_at >= window_bounds.since
                       AND correlation_id IS NOT NULL
                       -- Only the kinds the legacy path also wrote. A company selection has no
                       -- paired manager row by design and would read as drift forever.
                       AND kind IN ('snapshot','search_submitted')
                ),
                mgr AS (
                    SELECT capture_correlation_id AS correlation_id
                      FROM managers, window_bounds
                     WHERE created_at >= window_bounds.since
                       AND capture_correlation_id IS NOT NULL
                )
                SELECT
                  (SELECT count(*) FROM obs
                    WHERE NOT EXISTS (SELECT 1 FROM mgr WHERE mgr.correlation_id = obs.correlation_id))
                    AS observations_without_manager,
                  (SELECT count(*) FROM mgr
                    WHERE NOT EXISTS (SELECT 1 FROM obs WHERE obs.correlation_id = mgr.correlation_id))
                    AS managers_without_observation,
                  (SELECT count(*) FROM obs) AS observations_in_window,
                  (SELECT count(*) FROM mgr) AS managers_in_window
                """)
            .execute(Tuple.of(String.valueOf(windowHours)))
            .map(rows -> rows.iterator().next());
    }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
