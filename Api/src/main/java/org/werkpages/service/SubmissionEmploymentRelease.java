package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.werkpages.repository.EmploymentStatusResolver;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * APPROVING A SUBMITTED MANAGER ACCEPTS THE EMPLOYMENT THAT SUBMISSION ASSERTED, and releases the
 * rating that was waiting on it.
 *
 * <h2>The bug this exists to close</h2>
 *
 * <p>Adding a manager writes three things: the pending {@code managers} row, a {@code
 * career_history} row in state {@code proposed}, and the submitter's rating, claimed against that
 * role. The rating is held, correctly - {@code rating_role_is_publishable} requires {@code
 * ch.state = 'accepted'}, and nobody has accepted that the job existed yet.
 *
 * <p>{@code applyApproval} then re-slugged the manager, recalculated and notified the submitter,
 * and <b>never touched the employment</b>. So the profile went live while its only employment was
 * still {@code proposed} and its only rating was still held. {@code recalculate} counts live
 * ratings, so the manager published with no rating and no average, and the submitter was told
 * their profile was approved while their own contribution stayed invisible.
 *
 * <p>Nothing was lost - {@code ModerationService.acceptEmployment} releases held ratings whenever
 * an admin works the proposed-employments queue, and that path was always correct. The defect was
 * that the two decisions were never linked, so release depended on an admin realising that
 * approving a profile left a second job to do in another tab.
 *
 * <h2>Why approval may accept this employment, and only this one</h2>
 *
 * <p>Approving a submitted profile IS accepting the employment it asserts: the manager row's
 * company and title come from that submission, and the admin reading the queue is looking at
 * exactly those fields. Publishing them as the manager's company and title while refusing to
 * accept the employment they came from is one decision recorded two incompatible ways.
 *
 * <p>So the scope is narrow and deliberate: a {@code proposed} role on this manager that some
 * rating by the manager's own {@code submitted_by} is claimed against. Any other proposed role -
 * an employment a different contributor asserted, or one added later - is somebody else's claim
 * about this person and stays in the proposed-employments queue for a moderator. Approving a
 * profile is not a decision about those.
 *
 * <p><b>The database stays the only authority on publication.</b> Nothing here decides a rating
 * may go public; it accepts an employment and then asks {@code rating_role_is_publishable}, so a
 * rating held for any other reason - an unresolved claim, a blocking conflict - stays held.
 */
public final class SubmissionEmploymentRelease {

    private SubmissionEmploymentRelease() {}

    /** Stateless, for the same reason {@code ReviewDisposition}'s other callers construct it in place. */
    private static final ReviewDisposition DISPOSITIONS = new ReviewDisposition();

    /** What happened, for the approval response and the logs. */
    public record Outcome(int employmentsAccepted, int ratingsPublished) {
        static final Outcome NOTHING = new Outcome(0, 0);
    }

    /**
     * Runs in its own transaction, because {@code applyApproval} has none.
     *
     * <p>A no-op for every manager whose submission asserted no employment, which includes every
     * profile created before role claims existed.
     */
    public static Future<Outcome> onApproval(SqlClient db, long managerId) {
        if (!(db instanceof Pool pool)) {
            /*
              FAIL SOFT, LOUDLY. Only a Pool can open a transaction, and releasing ratings outside
              one is not an option - but this sits in the middle of approval, so throwing takes
              approval down with it. It did: AdminService is handed Database.getClient(), which is
              not a Pool, and the first run of the regression test for this feature failed with
              "needs a Pool" from inside applyApproval. Approving ANY manager would have thrown in
              production.
              The wiring is fixed where it belongs, in MainVerticle, and this stays as the guard
              that a future miswiring costs a log line rather than the admin queue.
            */
            System.err.println("\u26a0 Held-rating release skipped for manager " + managerId
                + ": AdminService was wired with a client that cannot open a transaction");
            return Future.succeededFuture(Outcome.NOTHING);
        }
        return pool.withTransaction(tx -> inTransaction(tx, managerId));
    }

    public static Future<Outcome> inTransaction(SqlConnection tx, long managerId) {
        return submittedProposedRoles(tx, managerId).compose(roleIds -> {
            Future<Outcome> chain = Future.succeededFuture(Outcome.NOTHING);
            for (long roleId : roleIds) {
                chain = chain.compose(sofar -> acceptOne(tx, managerId, roleId)
                    .map(accepted -> new Outcome(sofar.employmentsAccepted() + accepted,
                                                 sofar.ratingsPublished())));
            }
            return chain;
        }).compose(out -> releaseForSubmittedRoles(tx, managerId)
            .map(published -> new Outcome(out.employmentsAccepted(), published)));
    }

    /**
     * The roles this submission itself asserted.
     *
     * <p>{@code r.user_id = m.submitted_by} is the whole test, and it is deliberately an identity
     * check rather than a visibility one: a pending profile is served only to its submitter and to
     * admins, but visibility is not an authorization boundary and must not be the thing deciding
     * whose employment gets accepted without a moderator.
     *
     * <p>DISTINCT rather than GROUP BY, and no {@code FOR UPDATE} here: PostgreSQL refuses row
     * locking alongside either, so the rows are locked one at a time below in the canonical order.
     */
    private static Future<List<Long>> submittedProposedRoles(SqlConnection tx, long managerId) {
        return tx.preparedQuery("""
                SELECT DISTINCT ch.id
                  FROM career_history ch
                  JOIN managers    m  ON m.id = ch.manager_id
                  JOIN role_claims rc ON rc.resolved_role_id = ch.id
                  JOIN reviews     r  ON r.claim_id = rc.id
                 WHERE ch.manager_id = $1
                   AND ch.state = 'proposed'
                   AND r.deleted_at IS NULL
                   AND m.submitted_by IS NOT NULL
                   AND r.user_id = m.submitted_by
                 ORDER BY ch.id
                """)
            .execute(Tuple.of(managerId))
            .map(rs -> {
                List<Long> ids = new ArrayList<>();
                for (Row r : rs) ids.add(r.getLong("id"));
                return ids;
            });
    }

    /**
     * Accept one role. Releasing is a separate, scoped step below.
     *
     * <p>Manager first, then the role: the canonical lock order {@code ModerationService} documents,
     * so an approval and a concurrent moderation of the same manager serialise rather than
     * deadlocking.
     */
    private static Future<Integer> acceptOne(SqlConnection tx, long managerId, long roleId) {
        // Returns 1 if it accepted this employment, 0 if a moderator got there first.
        return tx.preparedQuery("SELECT id FROM managers WHERE id = $1 FOR UPDATE")
            .execute(Tuple.of(managerId))
            .compose(v -> tx.preparedQuery(
                    "SELECT id, state FROM career_history WHERE id = $1 FOR UPDATE")
                .execute(Tuple.of(roleId)))
            .compose(rs -> {
                if (!rs.iterator().hasNext()) return Future.succeededFuture(0);
                // Re-read under the lock: a moderator may have accepted or rejected it between
                // the scan above and this statement, and theirs is the decision that stands.
                if (!"proposed".equals(rs.iterator().next().getString("state"))) {
                    return Future.succeededFuture(0);
                }
                return tx.preparedQuery(
                        "UPDATE career_history SET state = 'accepted', updated_at = now() WHERE id = $1")
                    .execute(Tuple.of(roleId))
                    /*
                      Status becomes answerable only once the employment is accepted, and it is
                      resolved here, before anything is released - the same order
                      ModerationService.acceptEmployment uses, and for the same reason: a proposed
                      role carries no status, so releasing first would publish a rating against an
                      employment with nothing resolved about it.
                    */
                    .compose(v -> EmploymentStatusResolver.resolveRole(tx, roleId))
                    // No release here. There is exactly ONE release, below, for the whole manager
                    // and carrying the manager-is-live guard, so accepting several employments
                    // cannot publish through an unguarded path and the rule is stated once.
                    .map(v -> 1);
            });
    }


    /**
     * Release the ratings that were waiting on THIS SUBMISSION'S employments. Nothing else.
     *
     * <p>Four conditions, and the last two are the ones that keep this safe:
     *
     * <ol>
     *   <li>the rating is held and not deleted;</li>
     *   <li>the database says its employment is settled - {@code rating_role_is_publishable} is
     *       still the only authority on that;</li>
     *   <li>it reaches its employment through a role on THIS manager that the submitter asserted,
     *       by claim or as a withdrawn rating's kept role. An employment somebody else proposed is
     *       not approval's to act on;</li>
     *   <li><b>no open proof challenge.</b> This is the condition whose absence would have been a
     *       security regression. A rating held because the author appears to be rating a public
     *       figure, or a flagged account, is held by {@code ProofOfWorkService} and has NOTHING to
     *       do with the employment - and {@code rating_role_is_publishable} answers TRUE for a
     *       legacy rating, so a release that asked only that question would have published every
     *       proof-of-work hold the moment an admin approved the profile. The gate exists to make
     *       the contribution gate expensive to cheat; approving a manager is not proof of
     *       employment.</li>
     * </ol>
     *
     * <p>A rating still held after this is held by something approval does not settle, and the
     * held-ratings queue says what.
     */
    private static Future<Integer> releaseForSubmittedRoles(SqlConnection tx, long managerId) {
        return tx.preparedQuery("""
                SELECT r.id
                  FROM reviews r
                  JOIN managers m ON m.id = r.manager_id
                 WHERE r.manager_id = $1
                   AND r.disposition = 'held' AND r.deleted_at IS NULL
                   AND m.approval_status IN ('approved','ghost')
                   AND rating_role_is_publishable(r.id)
                   AND EXISTS (
                         SELECT 1 FROM career_history ch
                          WHERE ch.manager_id = m.id
                            AND (ch.id = r.withdrawn_role_id
                                 OR ch.id = (SELECT rc.resolved_role_id FROM role_claims rc
                                              WHERE rc.id = r.claim_id))
                            AND EXISTS (SELECT 1 FROM role_claims rc2
                                          JOIN reviews r2 ON r2.claim_id = rc2.id
                                         WHERE rc2.resolved_role_id = ch.id
                                           AND r2.user_id = m.submitted_by))
                   AND NOT EXISTS (
                         SELECT 1 FROM manager_proof_challenges c
                          WHERE c.review_id = r.id
                            AND c.status IN ('open','admin_review'))
                 ORDER BY r.id
                """)
            .execute(Tuple.of(managerId))
            .compose(rs -> publishAll(tx, rs));
    }

    private static Future<Integer> publishAll(SqlConnection tx, io.vertx.sqlclient.RowSet<Row> rs) {
        List<UUID> ids = new ArrayList<>();
        for (Row r : rs) ids.add(r.getUUID("id"));
        Future<Void> chain = Future.succeededFuture();
        for (UUID id : ids) {
            // Through ReviewDisposition, never a direct column write: it keeps gate_eligible and
            // live_since coherent against reviews_state_coherent and moves the location
            // projection in the same transaction.
            chain = chain.compose(v -> DISPOSITIONS.set(tx, id, ReviewDisposition.LIVE));
        }
        return chain.map(v -> ids.size());
    }
}
