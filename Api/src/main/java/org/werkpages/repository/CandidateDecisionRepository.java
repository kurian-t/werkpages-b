package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The append-only audit: what was decided about a candidate, by whom, under which policy, and why.
 *
 * <p>The longest-lived table in the pipeline, and the only one that may outlive the content it
 * decided about. After an erasure it holds the decision, its policy version and its reason, and
 * none of the erased values - which is the honest limit on reversibility: you can audit which rule
 * was wrong, and you cannot reconstruct what it was wrong about.
 *
 * <h2>The reason is required and is prose</h2>
 *
 * <p>Not an enum. A decision with no stated reason is unreviewable, and six months from now the
 * action alone will not explain why anybody thought it was right. It is also what survives expiry,
 * so it is the only remaining explanation of why a published profile says what it says.
 *
 * <h2>Shadow decisions are recorded and are never acts</h2>
 *
 * <p>The engine evaluates C+ from the first deployment and records what it <em>would</em> have
 * published, with {@code shadow = true}. That costs nothing extra: it is deterministic code over
 * findings already paid for. The column exists so a shadow decision can never be mistaken for a
 * publication, and the constraint {@code candidate_decision_shadow_is_engine} makes an admin
 * shadow-acting unrepresentable.
 *
 * <p>Worth stating plainly, because it is easy to oversell: shadow mode tells you what C+ would
 * have done. It cannot tell you how often it would have been <em>wrong</em>, which needs
 * independent ground truth this system cannot produce. A week of decisions that look right
 * establishes nothing about the false-publication rate.
 */
public class CandidateDecisionRepository {

    public static final String ACTION_PUBLISH   = "publish";
    public static final String ACTION_ASSOCIATE = "associate";
    public static final String ACTION_CORRECT   = "correct";
    public static final String ACTION_DISMISS   = "dismiss";
    public static final String ACTION_DEFER     = "defer";
    public static final String ACTION_ESCALATE  = "escalate";
    public static final String ACTION_SPLIT     = "split";
    public static final String ACTION_COMBINE   = "combine";
    public static final String ACTION_UNDO      = "undo";
    public static final String ACTION_LOCK      = "lock";
    public static final String ACTION_UNLOCK    = "unlock";
    public static final String ACTION_EXPIRE    = "expire";

    public static final String BY_ENGINE = "engine";
    public static final String BY_ADMIN  = "admin";

    private final SqlClient db;

    public CandidateDecisionRepository(SqlClient db) {
        this.db = db;
    }

    /**
     * Records a decision.
     *
     * <p>Takes the caller's connection, because for a publication the candidate state change, the
     * approval and this row are ONE transaction. A partial outcome - a manager created with no
     * decision recorded, or a candidate marked approved with no manager - is precisely what
     * {@code candidate_approved_has_manager} exists to make impossible, and recording the decision
     * outside the transaction would reintroduce it by the back door.
     */
    public Future<Long> record(SqlConnection conn, long candidateId, int candidateRevision,
                               String action, String decidedBy, UUID adminUserId,
                               int policyVersion, String reason, List<Long> evidenceIds,
                               boolean shadow, Long counterpartCandidateId) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                INSERT INTO candidate_decisions
                  (candidate_id, candidate_revision, action, decided_by, admin_user_id,
                   policy_version, reason, evidence_ids, shadow, counterpart_candidate_id)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)
                RETURNING id
                """)
            .execute(Tuple.of(candidateId, candidateRevision, action, decidedBy, adminUserId,
                              policyVersion, reason,
                              evidenceIds == null ? null : evidenceIds.toArray(new Long[0]),
                              shadow, counterpartCandidateId))
            .map(rows -> rows.iterator().next().getLong("id"));
    }

    /** An engine decision, which has no admin and is the common case. */
    public Future<Long> recordEngine(SqlConnection conn, long candidateId, int candidateRevision,
                                     String action, int policyVersion, String reason,
                                     List<Long> evidenceIds, boolean shadow) {
        return record(conn, candidateId, candidateRevision, action, BY_ENGINE, null,
                      policyVersion, reason, evidenceIds, shadow, null);
    }

    /** An admin decision, which names the admin. */
    public Future<Long> recordAdmin(SqlConnection conn, long candidateId, int candidateRevision,
                                    String action, UUID adminUserId, int policyVersion,
                                    String reason, Long counterpartCandidateId) {
        return record(conn, candidateId, candidateRevision, action, BY_ADMIN, adminUserId,
                      policyVersion, reason, null, false, counterpartCandidateId);
    }


    /**
     * Records that a stage FAILED, at most once per candidate revision per distinct reason.
     *
     * <h2>Why this exists</h2>
     *
     * <p>A swallowed stage failure is invisible and therefore permanent. {@code
     * ManagerDiscoveryService.resolveIdentity} recovers from any failure by writing one line to
     * stderr and carrying the candidate forward untouched, which is the right behaviour - a stage
     * that could not answer must not be read as having answered "no", and the candidate must stay
     * retryable. But untouched also meant unrecorded, and "Column city does not exist" ran on every
     * candidate on every pass in production while every table said the pipeline was simply quiet.
     *
     * <h2>Why {@code defer}, and why not a new action</h2>
     *
     * <p>{@code defer} is what actually happened: the stage declined to decide and the candidate
     * waits. {@code action} carries a CHECK constraint, so a {@code stage_failed} action would need
     * a migration in a stream this repository does not own, for a value that would mean the same
     * thing to every reader of the trail. The reason text is prefixed so the failures are one
     * {@code LIKE} away:
     *
     * <pre>SELECT * FROM candidate_decisions WHERE reason LIKE 'stage failed:%'</pre>
     *
     * <h2>Why deduplicated, and on what</h2>
     *
     * <p>The failure mode this is for repeats every pass, so recording unconditionally would turn
     * one bug into millions of rows and bury the trail it is supposed to make readable. The key is
     * (candidate, revision, reason): a failure that is still the same failure against the same row
     * is the same fact, already on the record. A DIFFERENT message, or the same message after the
     * candidate moved, is new information and is written.
     *
     * <p>Deliberately NOT keyed on time: "once an hour" would make the row count depend on the
     * sweep interval, and section 1 of this work exists because a sweep interval was changed.
     *
     * <p>Not idempotent by constraint but by {@code WHERE NOT EXISTS}, which is honest about what it
     * is: two concurrent passes over one candidate could both insert, and two identical rows in an
     * audit trail is a cosmetic fault, not a correctness one. A unique index would need a
     * migration and would forbid a legitimate repeat after a revision rolled over.
     *
     * @return the new row's id, or null when the identical failure was already recorded
     */
    public Future<Long> recordStageFailure(long candidateId, int candidateRevision,
                                           int policyVersion, String reason) {
        String text = reason == null || reason.isBlank()
            ? "stage failed: no message"
            : "stage failed: " + reason;
        return db.preparedQuery("""
                INSERT INTO candidate_decisions
                  (candidate_id, candidate_revision, action, decided_by, policy_version, reason)
                SELECT $1, $2, $3, $4, $5, $6
                 WHERE NOT EXISTS (
                   SELECT 1 FROM candidate_decisions
                    WHERE candidate_id = $1 AND candidate_revision = $2 AND reason = $6
                 )
                RETURNING id
                """)
            .execute(Tuple.of(candidateId, candidateRevision, ACTION_DEFER, BY_ENGINE,
                              policyVersion, text))
            .map(rows -> rows.rowCount() == 0 ? null : rows.iterator().next().getLong("id"));
    }

    /** A candidate's full history, newest first. What the admin card shows when expanded. */
    public Future<List<Row>> historyOf(long candidateId) {
        return db.preparedQuery("""
                SELECT d.id, d.candidate_revision, d.action, d.decided_by, d.admin_user_id,
                       d.policy_version, d.reason, d.evidence_ids, d.shadow,
                       d.counterpart_candidate_id, d.decided_at,
                       u.username AS admin_username
                  FROM candidate_decisions d
                  LEFT JOIN users u ON u.id = d.admin_user_id
                 WHERE d.candidate_id = $1
                 ORDER BY d.decided_at DESC, d.id DESC
                """)
            .execute(Tuple.of(candidateId))
            .map(CandidateDecisionRepository::rowList);
    }

    /**
     * The shadow-mode review: what the inactive policy would have published.
     *
     * <p>Read beside the queue rather than instead of it. The question it answers is "would this
     * have published things I recognise", and the question it cannot answer is "how often would it
     * have been wrong".
     */
    public Future<List<Row>> shadowDecisions(int days, int limit) {
        return db.preparedQuery("""
                SELECT d.id, d.candidate_id, d.action, d.policy_version, d.reason, d.decided_at,
                       c.fields, c.confidences, c.state, c.distinct_sessions
                  FROM candidate_decisions d
                  JOIN manager_candidates c ON c.id = d.candidate_id
                 WHERE d.shadow
                   AND d.decided_at >= now() - ($1 || ' days')::interval
                 ORDER BY d.decided_at DESC
                 LIMIT $2
                """)
            .execute(Tuple.of(String.valueOf(days), limit))
            .map(CandidateDecisionRepository::rowList);
    }

    /**
     * The metrics that answer "is this working", which are not the metrics that answer "is this
     * cheap".
     *
     * <p>Cost per call looked excellent on 2026-12-02 and hid the problem completely: 1,098 verdicts
     * at about 2.7 cents each, and roughly 950 of them about already-published rows the mode could
     * not act on. Cost per RESOLVED candidate is the number that would have shown it, and the
     * escalation rate is the number the whole project is for.
     */
    public Future<Row> metrics(int days) {
        return db.preparedQuery("""
                SELECT
                  count(*) FILTER (WHERE action = 'publish'   AND NOT shadow) AS published,
                  count(*) FILTER (WHERE action = 'associate' AND NOT shadow) AS associated,
                  count(*) FILTER (WHERE action = 'dismiss'   AND NOT shadow) AS dismissed,
                  count(*) FILTER (WHERE action = 'defer'     AND NOT shadow) AS deferred,
                  count(*) FILTER (WHERE action = 'escalate'  AND NOT shadow) AS escalated,
                  count(*) FILTER (WHERE action = 'publish'   AND shadow)     AS shadow_publishes,
                  -- Incorrect resolution, as far as it can be known: a split or an undo is
                  -- somebody saying the pipeline got it wrong, and it is the only data-integrity
                  -- signal available without ground truth.
                  count(*) FILTER (WHERE action IN ('split','undo'))          AS corrections,
                  count(DISTINCT candidate_id)                                AS candidates_touched
                  FROM candidate_decisions
                 WHERE decided_at >= now() - ($1 || ' days')::interval
                """)
            .execute(Tuple.of(String.valueOf(days)))
            .map(rows -> rows.iterator().next());
    }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
