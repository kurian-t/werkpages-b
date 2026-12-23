package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import org.werkpages.repository.EmploymentStatusResolver;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Merging two manager profiles, and merging two employment roles.
 *
 * <h2>What this replaces, and why it had to be replaced before role-bearing ratings go live</h2>
 *
 * <p>{@code ManagerRepository.mergeInto} repointed {@code reviews.manager_id} at the survivor,
 * skipped any rating that would collide on company, title and user-or-author, soft-deleted those,
 * and reported them only as a count of "parked". It touched {@code career_history} zero times. So
 * it moved ratings, abandoned jobs, and took real opinions out of public view over a conflict
 * nobody was ever shown.
 *
 * <p>It also becomes actively unsafe the moment any rating carries a claim.
 * {@code reviews_claim_is_the_managers} is DEFERRABLE INITIALLY IMMEDIATE, and that merge updated
 * {@code reviews.manager_id} while touching neither {@code role_claims.manager_id} nor
 * {@code career_history.manager_id}. Every moved rating would then name a claim whose manager is
 * still the absorbed profile, the key would refuse it, and the merge would fail outright. That is
 * why the merge is rebuilt in phase 3, while nothing yet writes a claim: there is nothing to
 * reconcile, so the rebuild can be proved against constructed data rather than discovered against
 * real data.
 *
 * <h2>The promise</h2>
 *
 * <p><b>Nothing a person wrote is deleted, and nothing is silently removed from view.</b> A rating
 * that cannot stay live is <em>held</em> and marked with what it collided with; the row moves to
 * the survivor with everything else. A role that has an equivalent on the survivor is superseded
 * and <em>moved</em>, because it is still that person's history. A claim keeps
 * {@code selected_role_id} and {@code original_manager_id} for ever: what the contributor chose,
 * and the profile they chose it against, survive any number of merges.
 *
 * <h2>Why one transaction, and why constraints are deferred rather than ordered around</h2>
 *
 * <p>There is no update order whose intermediate state satisfies the composite keys: whichever
 * side moves first leaves rows whose parent does not yet carry the new {@code manager_id}.
 * Deferring is the correct answer rather than a workaround, and the three composites are set
 * DEFERRED for the length of the transaction so the end state is what gets checked.
 *
 * <h2>The lock protocol</h2>
 *
 * <p>Acquisition follows the canonical order - companies, managers, career_history, role_claims,
 * captured_drafts, capture_attempts, reviews, role_conflicts, role_conflict_claims, then the
 * aggregates - and ascending id within a table. Ascending id alone is not enough: it stops two
 * transactions of the same shape from deadlocking and says nothing about two that visit the same
 * tables in a different sequence. A submission that upserted its claim and then locked the role
 * deadlocked against a merge that locked roles and then claims, and neither transaction was wrong
 * on its own.
 *
 * <p>Roles are taken FOR UPDATE, which is the state-change side of the protocol and conflicts with
 * the FOR SHARE a publication takes, so a merge and a publication of the same role serialise.
 *
 * <p>A deadlock or serialization failure retries the whole transaction, at most three times, with
 * jittered backoff. Nothing is partially applied because each attempt is one transaction. After
 * the final attempt the caller gets the error: the one thing never done is catching it and
 * continuing, which would leave the roles moved and the ratings behind.
 */
public final class ManagerMergeService {

    /** Rev 268: "at most three times, with jittered backoff". */
    private static final int MAX_ATTEMPTS = 3;

    private static final String DEADLOCK_DETECTED      = "40P01";
    private static final String SERIALIZATION_FAILURE  = "40001";

    private final Pool db;

    /**
     * Disposition is NEVER written here in raw SQL, and that is not a style preference.
     * {@link ReviewDisposition} owns the column together with {@code gate_eligible},
     * {@code live_since} and the location-statistics projection. Three files used to write the
     * column directly and none of them met the projection obligation, so holding a rating left it
     * counted in the location figures it had just been removed from. A merge that held ratings in
     * raw SQL would reintroduce exactly that, on the path that holds the most ratings at once.
     */
    private final ReviewDisposition dispositions = new ReviewDisposition();

    public ManagerMergeService(SqlClient db) {
        this.db = (Pool) db;
    }

    // ── Manager merge ─────────────────────────────────────────────────────────

    /**
     * Merges {@code absorbedId} into {@code survivorId}, or changes nothing.
     *
     * @return the manifest: what moved, what was superseded, what was redirected, what is held.
     *         An admin has to be able to say which happened, because a merge that silently picks
     *         a winner between two ratings looks exactly like a merge that lost one.
     */
    public Future<JsonObject> mergeManagers(long survivorId, long absorbedId, UUID adminId) {
        return mergeManagers(survivorId, absorbedId, adminId, java.util.List.of());
    }

    /**
     * The same merge, with the roles placed as an admin arranged them.
     *
     * <p>An empty arrangement is the behaviour above and the two are deliberately one method: a
     * merge with an arrangement is not a different operation, it is this one told where the roles
     * go. See {@link RoleArrangement}.
     */
    public Future<JsonObject> mergeManagers(long survivorId, long absorbedId, UUID adminId,
                                            java.util.List<RoleArrangement> arrangement) {
        if (survivorId == absorbedId) {
            return Future.failedFuture(new IllegalArgumentException(
                "A manager cannot be merged into itself"));
        }
        return withRetry(() -> db.withTransaction(conn ->
            mergeManagersOnce(conn, survivorId, absorbedId, adminId, arrangement)), 1);
    }

    private Future<JsonObject> mergeManagersOnce(SqlConnection conn, long survivor, long absorbed,
                                                 UUID adminId,
                                                 java.util.List<RoleArrangement> arrangement) {
        Counts n = new Counts();
        return deferTheComposites(conn)
            // 2. managers, BOTH identities, ascending id, so two concurrent merges over an
            //    overlapping pair cannot deadlock. FOR UPDATE and not FOR SHARE: this transaction
            //    ends by rewriting both managers' cached aggregates, and acquiring share early to
            //    upgrade later is its own deadlock.
            .compose(v -> conn.preparedQuery("""
                    SELECT id, name, slug FROM managers
                     WHERE id IN ($1, $2) ORDER BY id FOR UPDATE
                    """).execute(Tuple.of(survivor, absorbed)))
            .compose(locked -> {
                if (locked.rowCount() < 2) {
                    return Future.failedFuture(new IllegalStateException(
                        "One or both managers no longer exist, so the merge was cancelled."));
                }
                String survivorName = null, absorbedName = null, absorbedSlug = null;
                for (Row r : locked) {
                    if (r.getLong("id") == survivor) survivorName = r.getString("name");
                    else { absorbedName = r.getString("name"); absorbedSlug = r.getString("slug"); }
                }
                // 2a. THE EVENT IS WRITTEN NOW, not at the end, because
                //     claim_resolution_events.merge_event_id references it and the audit trigger
                //     fires during the claim redirection below. Writing it last left that foreign
                //     key unresolvable. Its counts start at zero and are rewritten at the end:
                //     they are NOT NULL, and nothing knows them yet.
                return conn.preparedQuery("""
                        INSERT INTO manager_merge_events
                            (survivor_id, absorbed_id, survivor_name, absorbed_name, absorbed_slug,
                             roles_moved, roles_superseded, claims_moved, claims_redirected,
                             ratings_moved, ratings_held, merged_by)
                        VALUES ($1,$2,$3,$4,$5,0,0,0,0,0,0,$6) RETURNING id
                        """)
                    .execute(Tuple.of(survivor, absorbed, survivorName,
                                      absorbedName, absorbedSlug == null ? "" : absorbedSlug,
                                      adminId))
                    .map(rs -> rs.iterator().next().getLong("id"));
            })
            .compose(eventId -> {
                n.eventId = eventId;
                // Read by record_claim_resolution(), which stamps every event it writes during
                // this transaction with the merge that caused it.
                return conn.preparedQuery("SELECT set_config('rmm.merge_event_id', $1, true)")
                    .execute(Tuple.of(String.valueOf(eventId)));
            })
            // 3, 4. career_history then role_claims, the canonical order, ascending id.
            .compose(v -> conn.preparedQuery("""
                    SELECT id FROM career_history WHERE manager_id IN ($1, $2)
                     ORDER BY id FOR UPDATE
                    """).execute(Tuple.of(survivor, absorbed)))
            .compose(v -> conn.preparedQuery("""
                    SELECT id FROM role_claims WHERE manager_id IN ($1, $2)
                     ORDER BY id FOR UPDATE
                    """).execute(Tuple.of(survivor, absorbed)))
            // 3b. THE JOBS THAT LIVE ONLY ON THE MANAGER RECORDS, written down before the
            //     plan is built so every step below treats them as ordinary employments.
            //     Without this the merge dropped one of two different jobs entirely.
            .compose(v -> materialiseHeadlineEmployments(conn, survivor, absorbed, n))
            .compose(v -> planEquivalentRoles(conn, survivor, absorbed))
            // 4. EVERY claim moves, resolved or not. An unresolved claim on the absorbed manager
            //    is still an assertion about that person, and that person is now the survivor.
            //    original_manager_id and selected_role_id are not touched anywhere in here.
            .compose(v -> conn.preparedQuery(
                    "UPDATE role_claims SET manager_id = $1, updated_at = now() WHERE manager_id = $2")
                .execute(Tuple.of(survivor, absorbed)))
            .compose(moved -> { n.claimsMoved = moved.rowCount(); return moveRoles(conn, survivor, absorbed, n); })
            .compose(v -> redirectClaims(conn, adminId, n))
            // 4f. THE RATING ALLOWANCE, at role_claims' position in the canonical order, which is
            //     where rev 268 puts it. It must run while opportunity_one_per_ordinal is deferred.
            .compose(v -> reconcileOpportunities(conn, survivor, absorbed, n))
            .compose(v -> moveDraftsAndAttempts(conn, survivor, absorbed))
            .compose(v -> reconcileLegacyCollisions(conn, survivor, absorbed, adminId, n))
            // 6b. THE SYNTHETIC SEED, retired BEFORE anything moves. The order is the whole point:
            //     the losing seed is retired while it still belongs to the absorbed manager, so the
            //     narrowed unique index is already free when the reviews move below.
            .compose(v -> retireAbsorbedSeed(conn, survivor, absorbed, n))
            // 7. reviews. Legacy ratings with no claim move by manager_id, as they always did.
            .compose(v -> conn.preparedQuery(
                    "UPDATE reviews SET manager_id = $1 WHERE manager_id = $2")
                .execute(Tuple.of(survivor, absorbed)))
            .compose(moved -> { n.ratingsMoved = moved.rowCount(); return holdDuplicateClaimRatings(conn, n); })
            .compose(v -> reconcileConflicts(conn, survivor, absorbed, adminId, n))
            .compose(v -> openDuplicateRatingTasks(conn, survivor, adminId, n))
            .compose(v -> resolveMergedEmployment(conn))
            // 9a. THE ARRANGEMENT, if an admin gave one. After everything has moved, so the rows
            //     it addresses are final; before the headline, so the headline follows what they
            //     said rather than what the dates imply.
            .compose(v -> applyArrangement(conn, survivor, arrangement, adminId, n))
            // 9b. THE HEADLINE FOLLOWS THE MOST RECENT EMPLOYMENT, now that both profiles'
            //     employments belong to the survivor.
            .compose(v -> adoptMostRecentRole(conn, survivor, n))
            // Identity. Kept, never deleted: reviews.manager_id cascades, and deleting the row is
            // what used to destroy everything that could not move.
            .compose(v -> conn.preparedQuery("""
                    UPDATE managers SET approval_status = 'rejected', merged_into = $2,
                                        updated_at = now()
                     WHERE id = $1
                    """).execute(Tuple.of(absorbed, survivor)))
            // 10. AGGREGATES, for BOTH managers, through the same recalculation every other path
            //     uses, on THIS connection. The manager rows are already held FOR UPDATE from
            //     step 2, so this takes no new lock and cannot reorder against anything.
            .compose(v -> recalculate(conn, survivor))
            .compose(v -> recalculate(conn, absorbed))
            .compose(v -> conn.preparedQuery("""
                    UPDATE manager_merge_events
                       SET roles_moved = $2, roles_superseded = $3, claims_moved = $4,
                           claims_redirected = $5, ratings_moved = $6, ratings_held = $7
                     WHERE id = $1
                    """).execute(Tuple.of(n.eventId, n.rolesMoved, n.rolesSuperseded,
                                          n.claimsMoved, n.claimsRedirected, n.ratingsMoved,
                                          n.ratingsHeld)))
            .map(v -> n.toJson());
    }



    // ── what the merge will produce, before it produces it ────────────────────

    /**
     * THE ROLES THE MERGED PROFILE WILL HAVE, without merging anything.
     *
     * <h2>Why this runs the real merge and throws the result away</h2>
     *
     * <p>The admin is asked to arrange the roles, so the list they arrange has to be the list they
     * will get. Several of those roles do not exist yet and cannot be read: a headline employment
     * becomes a row only when {@link #materialiseHeadlineEmployments} writes it, an equivalent role
     * is superseded and drops out only when {@link #planEquivalentRoles} and {@link #moveRoles}
     * say so, and both decisions are made by rules with real subtlety in them - the narrowest
     * defensible equivalence, the one-directional duplicate suppression, the employer that has to
     * resolve or refuse.
     *
     * <p>Reimplementing those rules here to predict their outcome would be a second copy of the
     * hardest logic in this file, and the two would drift. The preview would then show one thing
     * and the merge do another, which is a worse failure than having no preview: an admin would
     * have arranged roles against a list that was never going to exist.
     *
     * <p>So the merge RUNS, in a transaction that is then rolled back. The answer is exactly what
     * will happen, by construction, because it is what happened.
     *
     * <h2>How the rollback is forced</h2>
     *
     * <p>{@code withTransaction} commits a succeeded future and rolls back a failed one, so the
     * roles are carried out inside a deliberate failure and unwrapped by {@code recover}. That is
     * the only control this API gives over the outcome, and the alternative - taking a connection
     * and managing BEGIN and ROLLBACK by hand - loses the pool's guarantee that the connection is
     * returned even when something throws.
     *
     * <p>Nothing escapes the rollback. Every statement in {@link #mergeManagersOnce} runs on this
     * connection, including the merge event, the claim resolution log and the aggregate
     * recalculation, so all of it disappears with the transaction. The two temp tables the merge
     * builds, {@code role_plan} and {@code opp_plan}, are {@code ON COMMIT DROP} and are created
     * inside this transaction, so the rollback removes them outright - which matters, because a
     * temp table surviving on a pooled connection would make the NEXT merge on it fail with
     * "relation already exists". Sequence values are consumed and not given back, which is the one
     * trace a preview leaves, and an id nobody will ever use costs nothing. <b>Only {@code mergeManagersOnce} is called</b>, never the public entry point, so the
     * retry wrapper does not turn one preview into three.
     *
     * <h2>What it does not do</h2>
     *
     * <p>It takes the same locks the merge takes, for as long as the merge takes, and it refuses
     * for the same reasons - an employer that cannot be resolved refuses the preview exactly as it
     * refuses the merge, which is the honest moment to find out.
     *
     * @return one entry per role the merged profile will show, in the order the trajectory would
     *         draw them, each naming the employer and title that identify it, how many periods it
     *         covers, what is known about its dates and standing, and which profile it came from
     */
    public Future<io.vertx.core.json.JsonArray> previewMerge(long survivorId, long absorbedId,
                                                             UUID adminId) {
        if (survivorId == absorbedId) {
            return Future.failedFuture(new IllegalArgumentException(
                "A manager cannot be merged into itself"));
        }
        return db.<io.vertx.core.json.JsonArray>withTransaction(conn ->
                pairsOf(conn, absorbedId)
                    .compose(fromAbsorbed -> pairsOf(conn, survivorId)
                        .compose(fromSurvivor ->
                            mergeManagersOnce(conn, survivorId, absorbedId, adminId,
                                              java.util.List.of())
                                .compose(v -> arrangeableRoles(conn, survivorId,
                                                               fromSurvivor, fromAbsorbed))))
                    .compose(roles -> Future.failedFuture(new PreviewOnly(roles))))
            .recover(err -> err instanceof PreviewOnly p
                ? Future.succeededFuture(p.roles)
                : Future.failedFuture(err));
    }

    /**
     * Carries a finished preview out through the rollback.
     *
     * <p>Not an error anybody handles: {@link #previewMerge} is the only thing that throws it and
     * the only thing that catches it, one line apart. No stack trace, because it is control flow
     * rather than a failure and filling one in on a hot admin path buys nothing.
     */
    private static final class PreviewOnly extends RuntimeException {
        final transient io.vertx.core.json.JsonArray roles;
        PreviewOnly(io.vertx.core.json.JsonArray roles) {
            super(null, null, false, false);
            this.roles = roles;
        }
    }

    /**
     * The (employer, normalised title) pairs a profile asserts, BEFORE anything moves.
     *
     * <p>Its recorded employments and the job on the manager record itself, which is the one the
     * merge is about to materialise. Read for both sides so the preview can say where each role
     * came from: after the merge they all belong to the survivor and that question can no longer
     * be answered.
     */
    private Future<java.util.Set<String>> pairsOf(SqlConnection conn, long managerId) {
        return conn.preparedQuery("""
                SELECT ch.company_id::text || '|' || ch.title_key AS pair
                  FROM career_history ch
                 WHERE ch.manager_id = $1 AND ch.state IN ('proposed','accepted')
                UNION
                SELECT m.company_id::text || '|' || normalise_title(m.title) AS pair
                  FROM managers m
                 WHERE m.id = $1 AND m.company_id IS NOT NULL
                   AND COALESCE(BTRIM(m.title), '') <> ''
                """).execute(Tuple.of(managerId))
            .map(rs -> {
                java.util.Set<String> out = new java.util.HashSet<>();
                for (Row r : rs) out.add(r.getString("pair"));
                return out;
            });
    }

    /**
     * The survivor's live roles, grouped the way a trajectory tile groups them.
     *
     * <p>Grouped on {@code (company_id, title_key)} because that is the identity the arrangement
     * sends back and the identity the segments query already draws a tile on, so what the admin
     * arranges is one-to-one with what they will see.
     *
     * <p>Superseded rows are excluded. A superseded role is still that person's history and is
     * still in the database - the merge never deletes one - but it is not a tile on the trajectory
     * and there is nothing about it for an admin to place.
     */
    private Future<io.vertx.core.json.JsonArray> arrangeableRoles(
            SqlConnection conn, long survivor,
            java.util.Set<String> fromSurvivor, java.util.Set<String> fromAbsorbed) {
        return conn.preparedQuery("""
                SELECT ch.company_id                         AS company_id,
                       MIN(ch.title)                         AS title,
                       MIN(ch.company)                       AS company,
                       ch.title_key                          AS title_key,
                       count(*)::int                         AS periods,
                       MIN(ch.start_day)::text               AS start_date,
                       MAX(ch.end_day)::text                 AS end_date,
                       BOOL_OR(ch.employment_status = 'ongoing') AS ongoing,
                       BOOL_OR(ch.employment_status = 'ended')   AS ended,
                       MIN(ch.display_order)                 AS display_order
                  FROM career_history ch
                 WHERE ch.manager_id = $1
                   AND ch.state IN ('proposed','accepted')
                 GROUP BY ch.company_id, ch.title_key
                 /*
                   THE ORDER THE TRAJECTORY WOULD DRAW, so the admin starts from what the profile
                   actually shows and only changes what they mean to change. It mirrors
                   compareCareerStages: a stated order wins, then the current job goes last, then
                   dates ascending, and an undated job with nothing to say about it is oldest.
                 */
                 ORDER BY MIN(ch.display_order) ASC NULLS LAST,
                          BOOL_OR(ch.employment_status = 'ongoing') ASC,
                          MIN(ch.start_day) ASC NULLS FIRST,
                          MIN(ch.title)
                """).execute(Tuple.of(survivor))
            .map(rs -> {
                io.vertx.core.json.JsonArray out = new io.vertx.core.json.JsonArray();
                int position = 1;
                for (Row r : rs) {
                    String pair = r.getLong("company_id") + "|" + r.getString("title_key");
                    boolean absorbed = fromAbsorbed.contains(pair);
                    boolean survivorSide = fromSurvivor.contains(pair);
                    out.add(new JsonObject()
                        .put("companyId",    r.getLong("company_id"))
                        .put("company",      r.getString("company"))
                        .put("title",        r.getString("title"))
                        /* How many career_history rows this one tile is. More than one and a single
                           pair of dates cannot be applied to it; see applyArrangement. */
                        .put("periods",      r.getInteger("periods"))
                        .put("startDate",    r.getString("start_date"))
                        .put("endDate",      r.getString("end_date"))
                        /*
                          The standing as RECORDED, in the arrangement's own vocabulary, so the
                          dialog can preselect it and an admin who changes nothing changes nothing.
                        */
                        .put("standing",     Boolean.TRUE.equals(r.getBoolean("ongoing"))
                                                 ? RoleArrangement.CURRENT
                                             : Boolean.TRUE.equals(r.getBoolean("ended"))
                                                 ? RoleArrangement.PAST
                                                 : RoleArrangement.UNKNOWN)
                        .put("order",        position++)
                        /*
                          Which profile asserted it. "both" is the ordinary duplicate - one job
                          recorded twice - and is worth saying, because an admin seeing one tile
                          where they expected two has not lost anything.
                        */
                        .put("from",         absorbed && survivorSide ? "both"
                                           : absorbed ? "absorbed" : "survivor"));
                }
                return out;
            });
    }

    // ── the arrangement an admin confirms when they merge ─────────────────────

    /**
     * ONE ROLE, AS THE ADMIN PLACED IT.
     *
     * <h2>Why the merge asks at all</h2>
     *
     * <p>The jobs a merge brings together usually have no dates. A manager record asserts WHERE
     * somebody works and never SINCE WHEN, so an employment materialised from one has nothing to
     * order it by and nothing that says whether it is still held. The trajectory then fell back to
     * its documented assumption - no date means older - and drew the job an admin had just approved
     * as the person's OLDEST position, under a header still naming the employer they had left.
     *
     * <p>Reported twice as the merge discarding the new role. It was never discarded. It could not
     * be placed, and the one party who knew where it belonged was never asked. So now they are.
     *
     * <h2>Identified by employer and title, not by row id</h2>
     *
     * <p>The preview is generated BEFORE the merge, and the roles it shows do not all exist yet:
     * a headline employment becomes a {@code career_history} row only when
     * {@link #materialiseHeadlineEmployments} writes it. There is therefore no id to send back for
     * precisely the roles this feature exists to place. {@code (company_id, title_key)} is stable
     * across the merge, survives materialisation and supersession, and is the same pair the
     * segments query already groups a trajectory tile on.
     *
     * @param companyId the employer, which is never null: {@code career_history.company_id} is NOT
     *                  NULL and the preview only ever emits roles that resolved to one
     * @param title     the title as shown; matched through {@code normalise_title}, so the exact
     *                  spelling the admin saw does not have to be echoed back byte for byte
     * @param order     the position in the trajectory, ascending = oldest first, matching
     *                  {@code compareCareerStages}
     * @param startDate when they started, or null to leave whatever is recorded alone
     * @param endDate   when they left, or null to leave whatever is recorded alone
     * @param standing  {@code current}, {@code past}, or {@code unknown}. At most one entry may be
     *                  current, and that one becomes the profile's headline.
     *                  <p><b>{@code unknown} writes nothing at all</b>, and the third value is
     *                  there so that it can. With a boolean, every role an admin did not mark
     *                  current would be recorded as ENDED, which asserts the person holds no job
     *                  anywhere - a statement nobody made by declining to pick one. An admin who
     *                  does not know leaves the employment question exactly as they found it.
     */
    public record RoleArrangement(long companyId, String title, int order,
                                  java.time.LocalDate startDate, java.time.LocalDate endDate,
                                  String standing) {

        public static final String CURRENT = "current";
        public static final String PAST    = "past";
        public static final String UNKNOWN = "unknown";

        public RoleArrangement {
            standing = standing == null ? UNKNOWN : standing;
            if (!standing.equals(CURRENT) && !standing.equals(PAST) && !standing.equals(UNKNOWN)) {
                throw new IllegalArgumentException(
                    "A role is current, past or unknown, not \"" + standing + "\".");
            }
        }

        public boolean isCurrent() { return CURRENT.equals(standing); }
        /** Whether this entry has anything to say about the employment question. */
        public boolean statesStanding() { return !UNKNOWN.equals(standing); }
    }

    /**
     * Writes the arrangement onto the survivor's roles.
     *
     * <h2>Where it runs, and why there</h2>
     *
     * <p>After every move and supersession, so the rows it addresses are final and all belong to
     * the survivor; before {@link #adoptMostRecentRole}, so the headline follows what the admin
     * said rather than what the dates imply.
     *
     * <h2>What it writes, and what it refuses to write</h2>
     *
     * <ul>
     *   <li><b>display_order</b> always, because placing the roles is the whole point;</li>
     *   <li><b>the dates</b> only where given. A null date leaves the recorded one alone rather
     *       than clearing it: the dialog sends back every role whether or not the admin touched
     *       its dates, and treating "not filled in" as "delete what is there" would quietly strip
     *       dates a contributor supplied;</li>
     *   <li><b>the employment status</b>, which is the current/past answer. {@code current} writes
     *       {@code ongoing}; past writes {@code ended}. Both are grounded, because
     *       {@code employment_status_is_grounded} requires a basis, an as-of and a resolved-at for
     *       anything that is not unknown or disputed, and it is a CHECK, so it fires on this very
     *       UPDATE.</li>
     * </ul>
     *
     * <p>The basis for a past role is {@code end_date} where the admin gave one and
     * {@code moderator} where they did not, which is the honest distinction: one is grounded in a
     * stated date, the other in a person's decision today. {@code status_claim_id} is cleared on
     * both, because {@code employment_status_claim_basis_pairs} makes naming a claim exclusive to
     * {@code contributor_claim} - a role whose status was grounded in a contributor's claim and is
     * now being decided by a moderator must stop pointing at that claim or the CHECK refuses the
     * row. {@code status_resolved_by} carries the admin, which is what the status event log reads
     * off the row; writing it from the application instead would make the log skippable.
     *
     * <h2>Why a group of several rows refuses a date</h2>
     *
     * <p>One (employer, title) pair can be several {@code career_history} rows: somebody can leave
     * an employer and return to the same title years later, and
     * {@code career_unique_known_employment} permits exactly that, being UNIQUE on
     * {@code (manager_id, company_id, title_key, start_day)}. Writing one start date across such a
     * group would give two live periods the same start day and the index would refuse it - after
     * the merge had already moved everything, inside the same transaction, as a constraint
     * violation naming an index instead of a problem.
     *
     * <p>So it is refused up front, naming the role and saying what to do. The whole transaction
     * rolls back, which is why this can be strict: nothing is half applied. The preview reports how
     * many rows each entry covers, so the dialog can disable those date fields rather than let
     * somebody fill in a form that is going to be rejected.
     */
    private Future<Void> applyArrangement(SqlConnection conn, long survivor,
                                          java.util.List<RoleArrangement> arrangement,
                                          UUID adminId, Counts n) {
        if (arrangement == null || arrangement.isEmpty()) return Future.succeededFuture();

        long currents = arrangement.stream().filter(RoleArrangement::isCurrent).count();
        if (currents > 1) {
            return Future.failedFuture(new IllegalArgumentException(
                "Only one role can be the current one, and " + currents + " were marked current."));
        }

        Future<Void> chain = Future.succeededFuture();
        for (RoleArrangement r : arrangement) {
            chain = chain.compose(v -> applyOneRole(conn, survivor, r, adminId, n));
        }
        return chain;
    }

    private Future<Void> applyOneRole(SqlConnection conn, long survivor, RoleArrangement r,
                                      UUID adminId, Counts n) {
        boolean datesGiven = r.startDate() != null || r.endDate() != null;
        return conn.preparedQuery("""
                SELECT count(*)::int AS c FROM career_history
                 WHERE manager_id = $1 AND company_id = $2
                   AND title_key = normalise_title($3)
                   AND state IN ('proposed','accepted')
                """).execute(Tuple.of(survivor, r.companyId(), r.title()))
            .compose(rs -> {
                int covered = rs.iterator().next().getInteger("c");
                if (covered == 0) {
                    /*
                      NOT AN ERROR, and that is deliberate. The preview is generated before the
                      merge and the merge can legitimately end with fewer roles than it showed: an
                      equivalent role is superseded, and a superseded row is excluded here on
                      purpose because it is no longer part of the person's live trajectory. An
                      entry with nothing left to address has already been honoured by the merge
                      doing what it does.
                    */
                    return Future.succeededFuture();
                }
                if (covered > 1 && datesGiven) {
                    return Future.failedFuture(new IllegalArgumentException(
                        "\"" + r.title() + "\" is recorded as " + covered + " separate periods at "
                        + "this employer, so a single pair of dates cannot be applied to it. Merge "
                        + "without dates for that role and edit the periods individually on the "
                        + "profile."));
                }
                return writeOneRole(conn, survivor, r, adminId, n);
            });
    }

    private Future<Void> writeOneRole(SqlConnection conn, long survivor, RoleArrangement r,
                                      UUID adminId, Counts n) {
        /*
          The status triple, decided here rather than in SQL so the three columns cannot drift
          apart into a combination employment_status_is_grounded refuses.
        */
        boolean writeStatus = r.statesStanding();
        String status = r.isCurrent() ? "ongoing" : "ended";
        String basis  = r.isCurrent() ? "moderator"
                      : (r.endDate() != null ? "end_date" : "moderator");
        // THE DATE THE EVIDENCE SPEAKS TO, not when it was recorded, per the column's own comment.
        java.time.OffsetDateTime asOf = (!r.isCurrent() && r.endDate() != null)
            ? r.endDate().atStartOfDay().atOffset(java.time.ZoneOffset.UTC)
            : java.time.OffsetDateTime.now();

        return conn.preparedQuery("""
                UPDATE career_history
                   SET display_order = $4,
                       start_date = COALESCE($5::timestamptz, start_date),
                       end_date   = COALESCE($6::timestamptz, end_date),
                       /*
                         period_known follows the dates rather than being sent separately, because
                         career_period_known_has_a_date ties the two together and two writers for
                         one invariant is how they come apart.
                       */
                       period_known = COALESCE($5::timestamptz, start_date) IS NOT NULL,
                       /*
                         ALL SIX MOVE TOGETHER OR NONE DO. $11 is false for an 'unknown' standing,
                         and then every status column keeps the value it already had: an admin who
                         did not say is not recorded as having said "ended". Written as CASE rather
                         than as a second statement so there is one definition of the row's status
                         shape and employment_status_is_grounded can only ever see a complete one.
                       */
                       employment_status  = CASE WHEN $11 THEN $7 ELSE employment_status END,
                       status_basis       = CASE WHEN $11 THEN $8 ELSE status_basis END,
                       status_as_of       = CASE WHEN $11 THEN $9 ELSE status_as_of END,
                       status_resolved_at = CASE WHEN $11 THEN now() ELSE status_resolved_at END,
                       status_resolved_by = CASE WHEN $11 THEN $10 ELSE status_resolved_by END,
                       -- Exclusive to contributor_claim; see employment_status_claim_basis_pairs.
                       status_claim_id    = CASE WHEN $11 THEN NULL ELSE status_claim_id END,
                       updated_at = now()
                 WHERE manager_id = $1 AND company_id = $2
                   AND title_key = normalise_title($3)
                   AND state IN ('proposed','accepted')
                """)
            .execute(Tuple.of(survivor, r.companyId(), r.title(), r.order())
                .addValue(r.startDate() == null ? null
                          : r.startDate().atStartOfDay().atOffset(java.time.ZoneOffset.UTC))
                .addValue(r.endDate() == null ? null
                          : r.endDate().atStartOfDay().atOffset(java.time.ZoneOffset.UTC))
                .addValue(status).addValue(basis).addValue(asOf).addValue(adminId)
                .addValue(writeStatus))
            .map(updated -> { n.rolesArranged += updated.rowCount(); return null; });
    }

    /**
     * Points the survivor's headline at whichever employment is now the most recent.
     *
     * <p>A merge can bring across a job more recent than anything the survivor had. The two
     * profiles are one person, so after the move the survivor's own {@code title} and
     * {@code company} - the name and role at the top of the profile - must describe that person's
     * latest known job, not whichever of the two rows happened to survive. Without this the
     * trajectory showed the newer employment while the headline above it still named the older
     * one, on the same page, about the same person.
     *
     * <p><b>An undated employment never wins.</b> {@code period_known} is required, so a row
     * nobody has dated cannot displace a dated one - the same assumption the trajectory orders by,
     * and for the same reason: an employment is undated precisely when nobody rated it, and
     * promoting it to the headline would overstate what is known about where somebody works now.
     * Among dated rows the latest {@code start_day} wins, an ongoing row breaks a tie, and the
     * highest id breaks that.
     *
     * <p>Superseded rows are excluded: a row the merge retired as a duplicate is history, not a
     * current post.
     *
     * <p>Writes nothing when the survivor's headline already names that employment, so a merge
     * that changes nothing about the current job touches no column and fires no trigger.
     *
     * <p>The logo travels with the employer. Leaving {@code company_logo_url} behind would put the
     * previous employer's mark beside the new employer's name in the header, which is the exact
     * class of defect the career tiles already carry comments about. The companies row is the
     * authority and the stored snapshot is only a fallback, so it is replaced only when the
     * company has one.
     *
     * <p>No slug concern: {@code managers_auto_slug_trg} is BEFORE INSERT only, so changing the
     * company here cannot rewrite the slug and cannot break an existing URL.
     */
    private Future<Void> adoptMostRecentRole(SqlConnection conn, long survivor, Counts n) {
        return conn.preparedQuery("""
                UPDATE managers m
                   SET title            = r.title,
                       company          = r.company,
                       company_id       = r.company_id,
                       company_logo_url = COALESCE(r.logo_url, m.company_logo_url),
                       /*
                         AND WHERE THAT JOB IS, because the header names a place as well as an
                         employer and it was left pointing at the old one.

                         A profile that moved to a new employer went on showing the country, state
                         and city of the job it had left, which on a cross-border move is simply
                         the wrong country on the page. The role carries its own declared location
                         (V109) and that is the location of the job now being named above it.

                         COALESCE so a role that declares nothing never BLANKS a location the
                         manager already had: an unstated location is not a statement that there
                         is none, and clearing it would drop the row out of country filtering
                         altogether. Only a stated one moves anything.
                       */
                       country = COALESCE(r.declared_country, m.country),
                       state   = COALESCE(r.declared_state,   m.state),
                       city    = COALESCE(r.declared_city,    m.city),
                       updated_at       = now()
                  FROM (
                        SELECT ch.title, ch.company, ch.company_id, c.logo_url,
                               ch.declared_country, ch.declared_state, ch.declared_city
                          FROM career_history ch
                          LEFT JOIN companies c ON c.id = ch.company_id
                         WHERE ch.manager_id = $1
                           AND ch.state IN ('proposed','accepted')
                           /*
                             A PERIOD, OR A STATEMENT THAT IT IS ONGOING. Either is evidence; a
                             row carrying neither is not.

                             This read `AND ch.period_known` alone, and that is what kept an
                             approved job change off the top of the profile. An employment
                             materialised from a manager record never has dates - a headline says
                             where somebody works, never since when - so the one job an admin had
                             just accepted was the one job that could not be named here, and the
                             headline went on naming the employer they had left.

                             'ongoing' is a stronger answer about the present than any start date,
                             which is why it is ordered first below rather than merely admitted.
                           */
                           AND (ch.period_known OR ch.employment_status = 'ongoing')
                         ORDER BY (ch.employment_status = 'ongoing') DESC,
                                  /*
                                    NULLS LAST, which matters only now that an undated row can
                                    reach this ORDER BY at all: DESC puts NULL first in Postgres,
                                    so without it an undated employment with no status would
                                    outrank every dated one.
                                  */
                                  ch.start_day DESC NULLS LAST,
                                  (ch.end_day IS NULL) DESC,
                                  ch.id DESC
                         LIMIT 1
                       ) r
                 WHERE m.id = $1
                   AND (m.title <> r.title
                        OR m.company_id IS DISTINCT FROM r.company_id)
                """).execute(Tuple.of(survivor))
            .map(updated -> { n.headlineUpdated = updated.rowCount() == 1; return null; });
    }

    /**
     * SET CONSTRAINTS for the four keys a merge legitimately passes through an invalid intermediate
     * state for.
     *
     * <p>FOUR, as rev 268 lists. Three are the composite foreign keys that tie a rating's claim and
     * withdrawn role to its manager. The fourth, {@code opportunity_one_per_ordinal}, is different
     * in kind: it is a unique constraint, and it is deferred because the opportunity
     * move-and-renumber is checked DURING the move rather than after it. A contributor holding
     * ordinal 1 on both subjects collides the instant the first row moves, so "move then renumber"
     * cannot execute at all without this.
     *
     * <p>It arrived with V104 (phase 4). Phase 3 shipped with three because the table did not yet
     * exist and deferring a constraint that does not exist is an error.
     */
    private Future<RowSet<Row>> deferTheComposites(SqlConnection conn) {
        return conn.query("""
                SET CONSTRAINTS reviews_claim_is_the_managers,
                                reviews_withdrawn_role_is_the_managers,
                                claim_resolved_role_matches,
                                opportunity_one_per_ordinal DEFERRED
                """).execute();
    }

    /**
     * The rating allowance, reconciled across both profiles.
     *
     * <p><b>A merge must not hand anybody a fresh allowance, and duplicate profiles are exactly how
     * that would happen.</b> Two opportunities per contributor per subject is the policy, so a
     * contributor who exercised two on each of what turns out to be one person is capped at two,
     * and the excess is recorded rather than deleted.
     *
     * <p><b>Why the survivor's own rows are in the plan.</b> The ranking is by when each opportunity
     * was actually opened, not by which profile happened to win the merge, so a survivor
     * opportunity can be retired in favour of an earlier absorbed one. That is what makes 2+1 and
     * 2+2 correct: the policy counts the two earliest exercises, not the two that sat on the
     * surviving row.
     *
     * <p><b>Why this is not an UPDATE with a renumber afterwards.</b> That was specified and it is
     * not executable: the unique constraint is checked during the move. It is deferred above, which
     * lets intermediate duplicates exist so that only the committed state is checked, and the move
     * and the renumber then happen in ONE statement.
     *
     * <p><b>Why a temp table rather than a CTE.</b> Three statements need the same ranking, and a
     * CTE lives for exactly one statement.
     *
     * <p><b>Idempotency, by construction rather than by a provenance column.</b> Re-running after a
     * successful merge matches only the survivor's rows, reproduces the same {@code rn} from the
     * same {@code (opened_at, id)}, finds nothing above 2 to retire, and rewrites the values
     * already present. The retirement table is append-only, so a second run cannot duplicate an
     * audit row either, because it inserts none. This is why the table needs no identity column,
     * and it is why the three columns that were proposed as one are absent: each held a rating id
     * next to a contributor id, which recovers the author of an anonymised rating in a single join.
     *
     * <p><b>Retiring an opportunity does not retire a rating.</b> Stated because conflating them
     * would corrupt the figures. Every historical rating stays exactly as it is and remains
     * publicly counted against the survivor; this table governs only how many times somebody may
     * submit in future.
     */
    private Future<Void> reconcileOpportunities(SqlConnection conn, long survivor, long absorbed,
                                                Counts n) {
        return conn.query("""
                CREATE TEMP TABLE opp_plan (
                  opp_id  BIGINT PRIMARY KEY,
                  user_id UUID   NOT NULL,
                  rn      INT    NOT NULL
                ) ON COMMIT DROP
                """).execute()
            // 1. PLAN. The whole candidate set per contributor across BOTH subjects, ranked by the
            //    order the opportunities were actually opened.
            .compose(v -> conn.preparedQuery("""
                    INSERT INTO opp_plan (opp_id, user_id, rn)
                    SELECT o.id, o.user_id,
                           row_number() OVER (PARTITION BY o.user_id
                                                  ORDER BY o.opened_at, o.id)
                      FROM rating_opportunities o
                     WHERE o.subject_type = 'manager'
                       AND o.subject_id IN ($1, $2)
                    """).execute(Tuple.of(survivor, absorbed)))
            // 2. RECORD what will not fit, BEFORE removing it. The event id is passed explicitly
            //    rather than read from the GUC: this statement is the merge's own, so the value is
            //    in hand, and an empty GUC cast to BIGINT is the defect phase 3 had to correct in
            //    record_claim_resolution.
            .compose(v -> conn.preparedQuery("""
                    INSERT INTO rating_opportunity_retirements
                           (user_id, subject_type, former_subject_id, surviving_subject_id,
                            former_ordinal, opened_at, manager_merge_event_id)
                    SELECT o.user_id, o.subject_type, o.subject_id, $1,
                           o.ordinal, o.opened_at, $2
                      FROM rating_opportunities o JOIN opp_plan p ON p.opp_id = o.id
                     WHERE p.rn > 2
                    """).execute(Tuple.of(survivor, n.eventId)))
            .compose(retired -> {
                n.opportunitiesRetired = retired.rowCount();
                return conn.query("""
                        DELETE FROM rating_opportunities o USING opp_plan p
                         WHERE o.id = p.opp_id AND p.rn > 2
                        """).execute();
            })
            // 3. MOVE AND RENUMBER IN ONE STATEMENT. Safe only because the constraint is deferred.
            .compose(v -> conn.preparedQuery("""
                    UPDATE rating_opportunities o
                       SET subject_id = $1,
                           ordinal    = p.rn
                      FROM opp_plan p
                     WHERE o.id = p.opp_id AND p.rn <= 2
                    """).execute(Tuple.of(survivor)))
            .compose(moved -> {
                n.opportunitiesMoved = moved.rowCount();
                // The temp table is ON COMMIT DROP, and a retry runs in a new transaction, so
                // there is nothing to clean up here. Dropped explicitly all the same, because a
                // merge of roles can run on the same pooled connection within one transaction.
                return conn.query("DROP TABLE IF EXISTS opp_plan").execute();
            })
            /*
              4. AND THE PARTICIPATION RECORDS, which must move or the merge hands back a rating
                 the contributor already relinquished.

              The failure without this: a contributor unlinks their rating of manager A, so they
              may never rate A again. An administrator then merges A into B. The participation row
              still names A, which no longer exists as a subject anybody can rate, and nothing
              names B - so the contributor may now rate B, which IS the manager they relinquished.
              Duplicate prevention would survive exactly until the next merge.

              Simpler than the opportunity move above because there is no ordinal to renumber: the
              key is (user, subject_type, subject_id) and the only question on collision is which
              flags survive.

                gate_eligible  OR, because either contribution earning the gate is enough
                unlinked_at    the EARLIEST non-null, because relinquishment is not undone by
                               having also participated elsewhere, and the first forfeit is the
                               one that happened
                first_rated_at the earliest, same reasoning
            */
            .compose(v -> conn.preparedQuery("""
                    INSERT INTO rating_participation
                           (user_id, subject_type, subject_id, first_rated_at, gate_eligible, unlinked_at)
                    SELECT p.user_id, 'manager', $1, p.first_rated_at, p.gate_eligible, p.unlinked_at
                      FROM rating_participation p
                     WHERE p.subject_type = 'manager' AND p.subject_id = $2
                    ON CONFLICT (user_id, subject_type, subject_id) DO UPDATE
                       SET gate_eligible  = rating_participation.gate_eligible OR excluded.gate_eligible,
                           unlinked_at    = LEAST(rating_participation.unlinked_at, excluded.unlinked_at),
                           first_rated_at = LEAST(rating_participation.first_rated_at, excluded.first_rated_at)
                    """).execute(Tuple.of(survivor, absorbed)))
            // The absorbed subject's rows are now redundant: the survivor carries the merged fact.
            .compose(v -> conn.preparedQuery(
                    "DELETE FROM rating_participation WHERE subject_type = 'manager' AND subject_id = $1")
                .execute(Tuple.of(absorbed)))
            .mapEmpty();
    }

    /**
     * Which absorbed roles have an equivalent on the survivor.
     *
     * <p><b>Equivalence is exactly what {@code career_unique_known_employment} would refuse</b>:
     * the same employer, the same normalised title and the same canonical calendar day, among rows
     * the index actually covers - a known period, in state proposed or accepted. That is a
     * deliberate choice of the narrowest defensible rule. Two unknown-period roles at one employer
     * under one title are NOT equivalent, because an unknown date is not evidence of sameness and
     * the index lets them coexist; calling them equivalent would merge employment records the
     * database is content to keep apart, which is the kind of guess this whole design exists to
     * remove.
     *
     * <p>A temp table rather than a CTE: four later statements read this mapping, and a CTE lives
     * for exactly one statement.
     */
    /**
     * Write down the jobs that live ONLY on the two manager records, before anything moves.
     *
     * <h2>The bug this closes</h2>
     *
     * <p>A manager's current job is asserted by {@code managers.company} / {@code managers.title} /
     * {@code managers.company_id}, and nothing writes it into {@code career_history} until
     * something materialises it. So for a profile whose job was never materialised there was no row
     * for {@link #moveRoles} to move, the merge moved nothing, and marking the absorbed row
     * {@code merged_into} dropped that employment with no record it had ever been asserted. The
     * merge reported success. {@link #adoptMostRecentRole} reads {@code career_history} alone, so
     * it cannot restore what was never written - and worse, when the absorbed side DID have a
     * dated row, adopting it overwrote the survivor's own headline job, losing that one too.
     *
     * <p>Reported by the user as the merge keeping only one of two different roles.
     *
     * <h2>Why here, and why onto each manager's own row</h2>
     *
     * <p>Before {@link #planEquivalentRoles}, so these rows are ordinary employments by the time
     * the plan is built and every later step treats them exactly as it treats any other: the
     * absorbed one moves in {@link #moveRoles}, equivalence is judged by the same strict rule, and
     * the headline follows whatever turns out to be most recent. Nothing downstream needs to know
     * this ran, which is the point - a merge with a special case for headline employments would be
     * a second set of rules to keep in step.
     *
     * <p>Each onto its OWN manager, not both onto the survivor, for the same reason. The absorbed
     * row is a normal absorbed employment and gets moved by the normal machinery.
     *
     * <h2>And the absorbed side is scoped to the pair</h2>
     *
     * <p>The commonest merge is two profiles for one person at the SAME employer under the same
     * title. Materialising both headlines blindly would put that one job on the profile twice, and
     * {@code career_unique_known_employment} would not stop it: that index covers only rows with a
     * known period, and a headline never has one. So the absorbed headline is written only when the
     * employment is not already on the record for either side - the pair being the right scope
     * precisely because an admin has just declared these two rows to be one person.
     *
     * <p>The survivor goes first and is scoped to itself, so the suppression is one-directional:
     * the survivor's own job is always written, and it is the duplicate that is skipped.
     */
    /*
      AND IT SAYS NOTHING ABOUT PRESENT EMPLOYMENT. StatusFromRecord.LEAVE_UNKNOWN: an admin
      merging two profiles has said they are one person, not that the person still works
      anywhere, and the only status basis available to a materialisation is 'moderator' stamped
      now() - so asserting it would have the merge manufacture a fresh employment determination
      on the admin's behalf, dated today, stronger than anything either profile carried.
      aSupersededRolesStatusNoLongerCounts caught precisely that and was right to.
    */
    private Future<Void> materialiseHeadlineEmployments(SqlConnection conn, long survivor,
                                                        long absorbed, Counts n) {
        String sourceRef = "merge:" + n.eventId;
        /*
          ONLY THE ABSORBED SIDE CAN LOSE AN EMPLOYMENT, so only it can refuse.

          A merge retires the absorbed manager row and keeps the survivor's. The survivor's
          headline assertion therefore survives on its own row whatever happens here, and refusing
          a merge because the SURVIVOR's employer text does not resolve blocks an operation that
          was never going to lose anything. That is what it did: five pre-existing merge tests
          broke, every one of them a pair at the same employer.
        */
        return employerFor(conn, survivor)
            .compose(survivorEmployer -> requireResolvableEmployer(conn, absorbed, survivor)
                .compose(absorbedEmployer -> statesACurrentJob(conn, absorbed)
                    .compose(absorbedIsASubmission ->
                        EmploymentMaterialisation.write(conn, survivor, survivorEmployer,
                                new long[] { survivor }, sourceRef,
                                EmploymentMaterialisation.StatusFromRecord.LEAVE_UNKNOWN)
                            .compose(survivorRow -> {
                                if (survivorRow != null) n.headlinesMaterialised++;
                                return EmploymentMaterialisation.write(conn, absorbed,
                                        absorbedEmployer, new long[] { survivor, absorbed },
                                        sourceRef,
                                        absorbedIsASubmission
                                            ? EmploymentMaterialisation.StatusFromRecord.ASSERT
                                            : EmploymentMaterialisation.StatusFromRecord
                                                  .LEAVE_UNKNOWN);
                            })
                            .map(absorbedRow -> {
                                if (absorbedRow != null) n.headlinesMaterialised++;
                                return null;
                            }))));
    }

    /**
     * Whether the absorbed row is a SUBMISSION STATING WHERE SOMEBODY WORKS NOW.
     *
     * <h2>The bug this closes, which is the second report of the same loss</h2>
     *
     * <p>Reported by the user: a manager in the pending queue, same name as a published profile,
     * different employer and different title, because the person had changed jobs. Approving it
     * offered the merge, the merge was taken, and "the new title, positione etc WAS NOT KEPT ...
     * no remenance of the new role appeared - just the old one".
     *
     * <p>The employment itself was never lost - {@link #materialiseHeadlineEmployments} writes it
     * and {@code bothHeadlineEmploymentsSurviveAMerge} proves it. What was lost is any statement
     * that it is the job they hold NOW, and without that statement two separate rules each hid it:
     * {@link #adoptMostRecentRole} would not promote an undated employment to the headline, so the
     * top of the profile went on naming the old job; and the trajectory orders an undated stage as
     * the oldest, so the new job drew at the far end of their history. Kept in the database,
     * invisible on the page, which from the outside is indistinguishable from discarded.
     *
     * <h2>Why a submission may assert it when a merge may not</h2>
     *
     * <p>{@link #materialiseHeadlineEmployments} deliberately refuses to assert present employment,
     * because an admin merging two profiles has said they are one person and nothing more. That is
     * right, and it stays right, for two profiles that were both already published.
     *
     * <p>It is not right here. A pending submission is somebody writing down where this person
     * works, now, and an admin deciding that submission is accepting that statement. The basis is
     * honestly {@code moderator} stamped {@code now()}, because a moderator is what decided it.
     * Declining to record it does not leave the question open: it leaves the OLD employer asserted
     * and the new one mute, which is a worse answer than either.
     *
     * <h2>What is excluded, and why each exclusion is needed</h2>
     *
     * <ul>
     *   <li><b>Anything already published</b> - approved, ghost, rejected. Only a row still
     *       awaiting a decision is a submission being decided;</li>
     *   <li><b>A title nobody stated.</b> {@code title_is_fallback} (V133) marks the placeholder
     *       the discovery pipeline stores because {@code managers.title} is NOT NULL. Asserting a
     *       researched placeholder as somebody's current job is exactly the manufactured
     *       determination the refusal above exists to prevent;</li>
     *   <li><b>An empty title</b>, which a search-created row carries when nobody typed one.</li>
     * </ul>
     *
     * <p>{@code managers.status} is NOT checked here. {@link EmploymentMaterialisation} already
     * requires {@code status = 'active'} before it writes {@code ongoing}, so a submission about
     * somebody recorded as retired records no present employment, and duplicating that test here
     * would be a second place for the rule to drift.
     */
    private Future<Boolean> statesACurrentJob(SqlConnection conn, long managerId) {
        return conn.preparedQuery("""
                SELECT approval_status = 'pending_approval'
                   AND NOT title_is_fallback
                   AND COALESCE(TRIM(title), '') <> '' AS stated
                  FROM managers WHERE id = $1
                """).execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().hasNext()
                       && Boolean.TRUE.equals(rs.iterator().next().getBoolean("stated")));
    }

    /**
     * The employer a manager record names, or a refusal that names it back.
     *
     * <p>Three outcomes, and the two that are not refusals matter as much as the one that is:
     *
     * <ul>
     *   <li><b>linked, or resolvable from the text</b> - carry on. Resolution is an exact
     *       case-insensitive match on {@code companies_name_ci}'s own key, which is UNIQUE, so
     *       there is at most one candidate and nothing to disambiguate. No fuzzy matching;</li>
     *   <li><b>no employer named at all</b> - carry on. There is no employment to preserve, so
     *       there is nothing to refuse about. <b>This is the case the refusal must not swallow:</b>
     *       reading "no company_id" as "refuse" would block every merge of a profile that never
     *       named an employer, which is a large and entirely ordinary population;</li>
     *   <li><b>named, and the platform does not hold it</b> - REFUSE, naming the employer and what
     *       to do. The merge is one transaction, so refusing here leaves both profiles exactly as
     *       they were, down to the merge event.</li>
     * </ul>
     *
     * <p>It does not create the company. The platform has one company-creation path,
     * {@code companyRepo.findOrCreate}, reached from the manager-creation flows; a merge inventing
     * its own would be a second source of truth for companies, and the row would appear in the
     * public companies list and in search having been verified by nobody. Refusing hands the admin
     * a decision they can actually make - create the company properly, then merge - instead of
     * quietly manufacturing a record or quietly dropping a job.
     */
    private Future<EmploymentMaterialisation.Employer> employerFor(SqlConnection conn,
                                                                   long managerId) {
        return EmploymentMaterialisation.resolveEmployer(conn, managerId).map(resolved ->
            resolved instanceof EmploymentMaterialisation.Employer e
                ? e : EmploymentMaterialisation.Employer.NONE);
    }

    private Future<EmploymentMaterialisation.Employer> requireResolvableEmployer(
            SqlConnection conn, long managerId, long survivorId) {
        return EmploymentMaterialisation.resolveEmployer(conn, managerId).compose(resolved -> {
            if (resolved instanceof EmploymentMaterialisation.Employer.Unknown unknown) {
                /*
                  IS THERE ACTUALLY ANYTHING TO LOSE? Only refuse when the absorbed record asserts
                  an employment the survivor does not already carry. Two profiles for one person at
                  the SAME employer under the same title - the commonest merge there is - lose
                  nothing when one is retired, because the survivor goes on asserting that job.
                  Refusing those was over-reach, and the same refinement the association path
                  needed.
                */
                return alreadyAssertedBySurvivor(conn, managerId, survivorId).compose(covered -> {
                    if (Boolean.TRUE.equals(covered)) {
                        return Future.succeededFuture(EmploymentMaterialisation.Employer.NONE);
                    }
                    return Future.<EmploymentMaterialisation.Employer>failedFuture(
                        new IllegalStateException(
                    "This merge would lose an employment. Manager " + managerId + " records its "
                  + "employer as \"" + unknown.namedText() + "\", and there is no company by that "
                  + "name on the platform, so that job cannot be written into the career history "
                  + "and the merge would silently discard it. Add \"" + unknown.namedText()
                  + "\" as a company first, or correct the employer on that profile, then merge "
                  + "again. Nothing has been changed."));
                });
            }
            return Future.succeededFuture((EmploymentMaterialisation.Employer) resolved);
        });
    }

    /**
     * Whether the survivor already asserts the employment the absorbed record names.
     *
     * <p>Compared on the employer TEXT and the normalised title, because this is the case where
     * neither side resolves to a companies row - there is no id to compare. Checks the survivor's
     * own manager record and its career history, since either is enough for the employment to
     * survive the merge.
     */
    private Future<Boolean> alreadyAssertedBySurvivor(SqlConnection conn, long absorbedId,
                                                      long survivorId) {
        return conn.preparedQuery("""
                SELECT EXISTS (
                    SELECT 1 FROM managers a, managers s
                     WHERE a.id = $1 AND s.id = $2
                       AND lower(btrim(coalesce(s.company,''))) = lower(btrim(coalesce(a.company,'')))
                       AND normalise_title(s.title) = normalise_title(a.title)
                ) OR EXISTS (
                    SELECT 1 FROM managers a, career_history ch
                     WHERE a.id = $1 AND ch.manager_id = $2
                       AND ch.state IN ('proposed','accepted')
                       AND lower(btrim(coalesce(ch.company,''))) = lower(btrim(coalesce(a.company,'')))
                       AND ch.title_key = normalise_title(a.title)
                ) AS covered
                """)
            .execute(Tuple.of(absorbedId, survivorId))
            .map(rs -> rs.iterator().next().getBoolean("covered"));
    }

    private Future<Void> planEquivalentRoles(SqlConnection conn, long survivor, long absorbed) {
        return conn.query("""
                CREATE TEMP TABLE role_plan (
                  absorbed_role   BIGINT PRIMARY KEY,
                  equivalent_role BIGINT NOT NULL
                ) ON COMMIT DROP
                """).execute()
            .compose(v -> conn.preparedQuery("""
                    INSERT INTO role_plan (absorbed_role, equivalent_role)
                    SELECT a.id, s.id
                      FROM career_history a
                      JOIN career_history s
                        ON s.manager_id = $1 AND a.manager_id = $2
                       AND s.company_id = a.company_id
                       AND s.title_key  = a.title_key
                       AND s.start_day  = a.start_day
                       AND s.period_known AND a.period_known
                       AND s.state IN ('proposed','accepted')
                       AND a.state IN ('proposed','accepted')
                    """).execute(Tuple.of(survivor, absorbed)))
            .mapEmpty();
    }

    private Future<Void> moveRoles(SqlConnection conn, long survivor, long absorbed, Counts n) {
        // 4a. A role with no equivalent on the survivor: it moves, unchanged.
        return conn.preparedQuery("""
                UPDATE career_history SET manager_id = $1, updated_at = now()
                 WHERE manager_id = $2
                   AND id NOT IN (SELECT absorbed_role FROM role_plan)
                """).execute(Tuple.of(survivor, absorbed))
            .compose(moved -> {
                n.rolesMoved = moved.rowCount();
                // 4b. An equivalent exists. The absorbed role is retired AND MOVED. Retiring it
                //     without moving manager_id would leave it owned by the absorbed profile while
                //     the claims pointing at it have moved to the survivor, which
                //     claim_resolved_role_matches refuses. A retired role is still that person's
                //     history, and the person is now the survivor.
                return conn.preparedQuery("""
                        UPDATE career_history
                           SET manager_id = $1, state = 'superseded',
                               superseded_by = p.equivalent_role, updated_at = now()
                          FROM role_plan p
                         WHERE career_history.id = p.absorbed_role
                        """).execute(Tuple.of(survivor));
            })
            .map(superseded -> { n.rolesSuperseded = superseded.rowCount(); return null; });
    }

    /**
     * Re-derive the employment status of every role this merge redirected evidence onto.
     *
     * <h2>Why a merge has to do this at all</h2>
     *
     * <p>A merge moves claims. {@link #redirectClaims} points a contributor's resolved claim at
     * the survivor's equivalent role, and the duplicate handling below unlinks the ones that
     * could not move. Both change what the surviving role's employment is grounded IN, and a
     * status resolved before the merge was resolved without that evidence.
     *
     * <p>Leaving it is a stale assertion about somebody's present employment: the role goes on
     * saying what it said while a resolved claim sits pointing straight at it, until some
     * unrelated acceptance or correction happens to touch the same row. That is the failure the
     * evidence-dated model exists to prevent, and a merge is exactly the operation that creates
     * it, because it is the one that moves evidence between roles.
     *
     * <p>It can also produce a CONTRADICTION that did not exist before: the survivor's record
     * says the job ended, and the claim that just arrived says the manager was still there later.
     * Re-deriving raises the dispute, which is the only honest outcome. A merge does not get to
     * pick a side, and nor does it get to leave the question unasked.
     *
     * <h2>Which roles</h2>
     *
     * <p>Every {@code equivalent_role} in {@code role_plan}, which is the plan both merges build:
     * those are the roles that gained or lost claims. A role that merely MOVED keeps its own
     * evidence and its own answer, so it is deliberately not re-derived.
     *
     * <p>Last, after the conflict reconciliation, so a dispute raised here is a new question
     * about the merged state rather than something the reconciliation then tries to fold.
     */
    private Future<Void> resolveMergedEmployment(SqlConnection conn) {
        return conn.query("SELECT DISTINCT equivalent_role FROM role_plan ORDER BY 1")
            .execute()
            .compose(rows -> {
                Future<Void> chain = Future.succeededFuture();
                for (Row r : rows) {
                    long roleId = r.getLong("equivalent_role");
                    chain = chain.compose(v -> EmploymentStatusResolver.resolveRole(conn, roleId));
                }
                return chain;
            });
    }

    private Future<Void> redirectClaims(SqlConnection conn, UUID adminId, Counts n) {
        // 4c. Redirect the claims that resolved to a now-superseded role. This is a
        //     CANONICALIZATION, so it is audited rather than forbidden:
        //     claim_selection_is_honoured_or_canonicalized would otherwise refuse a claim that
        //     selected role #10 resolving to role #20, and setting the three canonicalized_*
        //     columns is what makes it legal. selected_role_id stays exactly as it was, so the
        //     contributor's own choice and the platform's current answer are both readable with
        //     the link between them explicit.
        //
        //     Set-based over role_plan rather than rev 268's per-pair statement, which is the same
        //     statement run once per equivalence instead of once per merge.
        //
        //     The exclusion is the contributor who ALREADY holds a claim on the equivalent role:
        //     redirecting theirs would violate role_claims_one_per_contributor_per_role. Those are
        //     handled immediately below.
        return conn.preparedQuery("""
                UPDATE role_claims c
                   SET resolved_role_id   = p.equivalent_role,
                       canonicalized_at   = now(),
                       canonicalized_by   = $1,
                       canonicalized_from = p.absorbed_role,
                       updated_at         = now()
                  FROM role_plan p
                 WHERE c.resolved_role_id = p.absorbed_role
                   AND (c.user_id IS NULL OR NOT EXISTS (
                         SELECT 1 FROM role_claims t
                          WHERE t.resolved_role_id = p.equivalent_role
                            AND t.user_id = c.user_id
                            AND t.id <> c.id))
                """).execute(Tuple.of(adminId))
            .compose(redirected -> {
                n.claimsRedirected = redirected.rowCount();
                // 4c-bis. WITHDRAWN RATINGS FOLLOW CANONICALIZATION TOO. They have no claim, so
                //     the statement above cannot reach them, and one left pointing at a superseded
                //     role is attributed to a role nothing else uses. The role trigger would then
                //     hold it - correctly, but for the wrong reason.
                return conn.query("""
                        UPDATE reviews r
                           SET withdrawn_role_id = p.equivalent_role
                          FROM role_plan p
                         WHERE r.withdrawn_role_id = p.absorbed_role
                        """).execute();
            })
            .compose(v -> conn.query("""
                    CREATE TEMP TABLE dup_claims (claim_id BIGINT PRIMARY KEY) ON COMMIT DROP
                    """).execute())
            // 4e. A claim that could not be redirected is marked duplicate and UNLINKED, so
            //     nothing points at a superseded role. IT MUST ALSO NAME ITS TARGET:
            //     claim_duplicate_names_its_target refuses resolution 'duplicate' with a null
            //     duplicate_of_claim_id outright, so the earlier version of this statement could
            //     not run at all. The target is by construction the same contributor's claim on
            //     the equivalent role - the one that blocked the redirect above.
            //
            //     The audit row is written by record_claim_resolution(), which DERIVES the event
            //     kind from the transition: a source role and no destination is 'unlinked'. That
            //     derivation is what lets a merge unlink a duplicate without failing the audit
            //     that records it.
            .compose(v -> conn.preparedQuery("""
                    WITH leftovers AS (
                      SELECT x.id,
                             (SELECT k.id FROM role_claims k
                               WHERE k.resolved_role_id = p.equivalent_role
                                 AND k.user_id = x.user_id AND k.id <> x.id
                               ORDER BY k.id LIMIT 1) AS keeper
                        FROM role_claims x
                        JOIN role_plan p ON x.resolved_role_id = p.absorbed_role
                    ), upd AS (
                      UPDATE role_claims a
                         SET resolved_role_id      = NULL,
                             resolution            = 'duplicate',
                             duplicate_of_claim_id = l.keeper,
                             resolved_at           = now(),
                             resolved_by           = $1,
                             updated_at            = now()
                        FROM leftovers l
                       WHERE a.id = l.id
                       RETURNING a.id
                    )
                    INSERT INTO dup_claims (claim_id) SELECT id FROM upd
                    """).execute(Tuple.of(adminId)))
            .mapEmpty();
    }

    /** 5, 6. Drafts and attempts, BEFORE reviews, to satisfy the canonical order. */
    /**
     * Retire the absorbed profile's synthetic seed when the survivor already has an active one.
     *
     * <p><b>A seed is a placeholder, not an opinion.</b> It is system-generated, carries no
     * contributor, and exists to give a new ghost profile something to show until real ratings
     * arrive. So unlike every other row this merge touches, a redundant one may stop being public.
     * What may never happen is a real contribution being hidden, and this statement cannot touch
     * one: it requires {@code weight = TRUE}, which only {@code createSeedReview} ever sets.
     *
     * <p><b>Why the survivor's is preferred.</b> It is the one the surviving profile has been
     * showing, and its expiry clock is the one that matches that profile's real-review history.
     * {@code weight_expires_on} starts once, when the first real rating arrives, so adopting the
     * absorbed profile's seed would import a countdown measured against a different history.
     *
     * <p><b>Why it is retired rather than deleted, and never demoted.</b> Deleting would destroy
     * the record that the profile was ever seeded. Demoting it with {@code weight = FALSE} would be
     * worse than either: that is exactly how this schema says "a real contributor rating", and
     * {@code describeCareerStage} counts {@code real_reviews} as
     * {@code NOT (user_id IS NULL AND weight = TRUE)} with no {@code deleted_at} filter, so a
     * demoted seed would be counted as a genuine opinion on the admin screen even while
     * soft-deleted. <b>A synthetic rating is never converted into a real one.</b>
     *
     * <p><b>Why the reason is not optional.</b> The restoration sweep restores exactly those rows
     * with {@code deleted_reason IS NULL}. Without a reason this seed would be republished by the
     * next sweep and would then collide with the survivor's on the narrowed index, which is the
     * original defect returning by a slower route.
     *
     * <p>Idempotent: a second merge finds the absorbed seed already soft-deleted, and the
     * {@code deleted_at IS NULL} predicate excludes it, so nothing is retired twice.
     */
    private Future<Void> retireAbsorbedSeed(SqlConnection conn, long survivor, long absorbed,
                                            Counts n) {
        return conn.preparedQuery(
                "UPDATE reviews a "
                + "   SET deleted_at = now(), "
                + "       deleted_reason = 'superseded_seed_on_merge', "
                + "       dates_hidden = TRUE "
                + " WHERE a.manager_id = $2 "
                + "   AND a.weight = TRUE "
                + "   AND a.deleted_at IS NULL "
                + "   AND EXISTS (SELECT 1 FROM reviews s "
                + "                WHERE s.manager_id = $1 "
                + "                  AND s.weight = TRUE "
                + "                  AND s.deleted_at IS NULL)")
            .execute(Tuple.of(survivor, absorbed))
            .map(rs -> { n.seedsRetired = rs.rowCount(); return (Void) null; });
    }

    private Future<Void> moveDraftsAndAttempts(SqlConnection conn, long survivor, long absorbed) {
        return conn.preparedQuery(
                "UPDATE captured_drafts SET manager_id = $1 WHERE manager_id = $2")
            .execute(Tuple.of(survivor, absorbed))
            .compose(v -> conn.preparedQuery(
                    "UPDATE capture_attempts SET manager_id = $1 WHERE manager_id = $2")
                .execute(Tuple.of(survivor, absorbed)))
            .mapEmpty();
    }

    /**
     * 6a. LEGACY UNIQUENESS, reconciled BEFORE the move.
     *
     * <p>The two narrowed legacy indexes do not mention disposition, so holding a rating does not
     * take it out of them: two legacy ratings by one contributor, of two profiles that turn out to
     * be one person, collide the moment {@code manager_id} moves, and the move fails before
     * anything can reconcile them. {@code legacy_dedup_state} is the mark that excludes the loser
     * from the index while keeping the row.
     *
     * <p><b>Both contributions are preserved.</b> The loser is ALWAYS the absorbed side, never
     * whichever is older: a merge must never retract a rating already published on the surviving
     * profile.
     */
    private Future<Void> reconcileLegacyCollisions(SqlConnection conn, long survivor, long absorbed,
                                                   UUID adminId, Counts n) {
        return conn.preparedQuery("""
                WITH edges AS (
                  -- ONE ROW PER (absorbed rating, survivor rating) COLLISION, not per pair of
                  -- equals. One absorbed rating can collide with DIFFERENT survivor ratings
                  -- through the two indexes at once: through the user index with one and the
                  -- author index with another.
                  SELECT a.id AS loser_id, b.id AS keeper_id, b.created_at AS keeper_created_at,
                         -- HOW STRONG THE EVIDENCE IS. The same account is proof of one person.
                         -- A shared display name is not, and a moderator has to tell them apart.
                         (a.user_id IS NOT NULL AND a.user_id = b.user_id) AS same_account
                    FROM reviews a
                    JOIN reviews b
                      ON a.manager_id = $2 AND b.manager_id = $1
                     -- role_basis, NOT role_required. role_required = FALSE is true of a WITHDRAWN
                     -- rating too, and the legacy indexes were narrowed to role_basis = 'legacy'
                     -- for exactly that reason. A detector keyed differently from the indexes it
                     -- enforces would hold a withdrawn rating against a legacy one it cannot
                     -- collide with in either index.
                     AND a.role_basis = 'legacy' AND b.role_basis = 'legacy'
                     AND a.weight = FALSE AND b.weight = FALSE
                     AND a.legacy_dedup_state = 'indexed'
                     AND b.legacy_dedup_state = 'indexed'
                     -- THE INDEX'S REMAINING TWO PREDICATES. A detector keyed differently from
                     -- the index it enforces holds a rating against one it cannot collide with,
                     -- and holding takes a published rating off the surface and files a
                     -- review_supersessions row saying it was a duplicate on merge. Neither of
                     -- these was here:
                     --
                     --   author_erased   V107 added it to the index so two people who rated one
                     --                   manager identically could both delete their accounts.
                     --                   An erased rating is OUT of the index, so pairing a live
                     --                   rating with one retracted a rating for nothing. This
                     --                   was a real mismatch, found by the V111 parity check.
                     --   deleted_reason  V111 adds it, so a permanently dead rating leaves the
                     --                   index. A WITHDRAWN row (no reason) stays indexed and
                     --                   stays eligible here, because it is coming back in three
                     --                   days and can genuinely collide after a merge.
                     AND NOT a.author_erased AND NOT b.author_erased
                     AND a.deleted_reason IS NULL AND b.deleted_reason IS NULL
                     AND lower(trim(coalesce(a.manager_title,  '')))
                       = lower(trim(coalesce(b.manager_title,  '')))
                     AND lower(trim(coalesce(a.manager_company,'')))
                       = lower(trim(coalesce(b.manager_company,'')))
                     AND (
                            -- index 1, signed-in only: the same account
                            (a.user_id IS NOT NULL AND a.user_id = b.user_id)
                            -- index 2, EVERY legacy row: the same author string. This is the half
                            -- an earlier detector missed - that index has no user_id predicate,
                            -- so two different accounts sharing a display name collide, and so do
                            -- a signed-in and an anonymous rating sharing one.
                         OR (a.author IS NOT NULL AND b.author IS NOT NULL
                             AND lower(trim(a.author)) = lower(trim(b.author)))
                     )
                ), chosen AS (
                  -- Deterministic, so a replayed merge picks the same keeper: the earliest
                  -- surviving rating the loser collides with, and same_account true when ANY of
                  -- its collisions is account-level evidence.
                  SELECT loser_id,
                         (array_agg(keeper_id ORDER BY keeper_created_at, keeper_id))[1] AS keeper_id,
                         bool_or(same_account) AS same_account
                    FROM edges GROUP BY loser_id
                )
                UPDATE reviews r
                   SET merge_duplicate_of = c.keeper_id,
                       legacy_dedup_state = 'held_duplicate'
                  FROM chosen c WHERE r.id = c.loser_id
                 RETURNING r.id, c.keeper_id, c.same_account
                """).execute(Tuple.of(survivor, absorbed))
            .compose(marked -> {
                List<UUID> losers = new ArrayList<>();
                for (Row r : marked) losers.add(r.getUUID("id"));
                n.ratingsHeld += losers.size();
                // Held through ReviewDisposition, one at a time, on this connection: it owns
                // gate_eligible, live_since and the location projection alongside the column.
                return holdAll(conn, losers);
            })
            // The record of what happened to it, which is the moderator's evidence. 'KEPT' is the
            // point: the row survives, held and marked, and a human decides whether the shared
            // author string meant one person.
            .compose(v -> conn.preparedQuery("""
                    INSERT INTO review_supersessions
                        (cause, superseded_review_id, superseded_row_kept, replaced_by,
                         merge_event_id, by)
                    SELECT 'duplicate_on_merge', r.id, TRUE, r.merge_duplicate_of, $1, $2
                      FROM reviews r
                     WHERE r.legacy_dedup_state = 'held_duplicate'
                       AND r.manager_id IN ($3, $4)
                       AND NOT EXISTS (SELECT 1 FROM review_supersessions s
                                        WHERE s.superseded_review_id = r.id)
                    """).execute(Tuple.of(n.eventId, adminId, survivor, absorbed)))
            .map(inserted -> { n.supersessionsRecorded = inserted.rowCount(); return null; });
    }

    /** Step 7's second half: a rating whose claim became a duplicate cannot stay live. */
    private Future<Void> holdDuplicateClaimRatings(SqlConnection conn, Counts n) {
        // Keyed on the claims this transaction actually marked, captured in dup_claims, rather
        // than on rev 268's "resolved_by = admin AND resolved_at >= merge started" window. The
        // window is a heuristic that would also catch a claim the same admin resolved by hand in
        // another transaction a moment earlier; the temp table is exact.
        return conn.query("""
                SELECT r.id FROM reviews r
                 WHERE r.claim_id IN (SELECT claim_id FROM dup_claims)
                   AND r.disposition = 'live'
                """).execute()
            .compose(rows -> {
                List<UUID> ids = new ArrayList<>();
                for (Row r : rows) ids.add(r.getUUID("id"));
                n.ratingsHeld += ids.size();
                return holdAll(conn, ids);
            });
    }

    /**
     * 8a. The absorbed manager's existing conflict tasks.
     *
     * <p>{@code case_key} is generated from {@code manager_id}, so an open task left on the
     * absorbed id describes an employment nobody can reach, while the next submission against the
     * survivor opens a SECOND task for the same dispute: a stale queue on one side and a duplicate
     * on the other. Resolved tasks are repointed too - they are history, and the denormalised
     * {@code manager_name} keeps the name that was decided about, but their {@code case_key} has to
     * follow the survivor or the sweep's suppression rule stops finding them and reopens disputes a
     * moderator has closed.
     */
    private Future<Void> reconcileConflicts(SqlConnection conn, long survivor, long absorbed,
                                            UUID adminId, Counts n) {
        // A TEMP TABLE, not a CTE: the three statements below all read this mapping.
        return conn.query("""
                CREATE TEMP TABLE colliding (
                  absorbed_task BIGINT PRIMARY KEY, surviving_task BIGINT NOT NULL
                ) ON COMMIT DROP
                """).execute()
            .compose(v -> conn.preparedQuery("""
                    INSERT INTO colliding (absorbed_task, surviving_task)
                    SELECT a.id, min(s.id)
                      FROM role_conflicts a
                      JOIN role_conflicts s
                        ON s.manager_id = $1 AND a.manager_id = $2
                       AND s.resolved_at IS NULL AND a.resolved_at IS NULL
                       AND s.kind = a.kind
                       AND s.company_id IS NOT DISTINCT FROM a.company_id
                       AND s.title_key = a.title_key AND s.period_key = a.period_key
                     GROUP BY a.id
                    """).execute(Tuple.of(survivor, absorbed)))
            // Memberships move to the surviving task. SUBJECT WINS: if a claim is the subject of
            // either task it is the subject of the merged one, because the stronger statement
            // about a rating must not be weakened by a merge.
            .compose(v -> conn.query("""
                    INSERT INTO role_conflict_claims (conflict_id, claim_id, role)
                    SELECT c.surviving_task, rcc.claim_id, rcc.role
                      FROM colliding c
                      JOIN role_conflict_claims rcc ON rcc.conflict_id = c.absorbed_task
                        ON CONFLICT (conflict_id, claim_id) DO UPDATE
                           SET role = CASE WHEN role_conflict_claims.role = 'subject'
                                             OR EXCLUDED.role = 'subject' THEN 'subject'
                                           ELSE 'evidence' END
                    """).execute())
            .compose(v -> conn.query("""
                    INSERT INTO role_conflict_reviews (conflict_id, review_id)
                    SELECT c.surviving_task, rcr.review_id
                      FROM colliding c
                      JOIN role_conflict_reviews rcr ON rcr.conflict_id = c.absorbed_task
                        ON CONFLICT DO NOTHING
                    """).execute())
            // The folded task closes, saying where it went. Its own memberships are NOT deleted:
            // role_conflict_claims is RESTRICT on purpose and the evidence of what was once asked
            // outlives the queue item.
            .compose(v -> conn.preparedQuery("""
                    UPDATE role_conflicts
                       SET resolved_at = now(), resolution = 'merged', resolved_by = $1,
                           superseded_by_conflict_id = c.surviving_task, manager_id = $2
                      FROM colliding c WHERE role_conflicts.id = c.absorbed_task
                    """).execute(Tuple.of(adminId, survivor)))
            .compose(folded -> {
                n.conflictsFolded = folded.rowCount();
                // 8a.ii Everything else just moves. The partial unique index covers open tasks
                //       only, so repointing closed ones cannot collide.
                return conn.preparedQuery(
                        "UPDATE role_conflicts SET manager_id = $1 WHERE manager_id = $2")
                    .execute(Tuple.of(survivor, absorbed));
            })
            .map(moved -> { n.conflictsMoved = moved.rowCount(); return null; });
    }

    /**
     * 8b. One moderation task per employment disputed by a duplicated CLAIM.
     *
     * <p>Subject and evidence are what make this transaction able to commit at all. The absorbed
     * contributor's claim, whose rating is now held, is the SUBJECT; the keeper claim, whose rating
     * stays live, is EVIDENCE. {@code duplicate_rating_on_merge} is a publication-blocking kind, so
     * linking the keeper as a subject would make {@code rating_is_publishable()} refuse its
     * still-live rating and the merge would fail at COMMIT having done everything right.
     *
     * <p><b>This covers the claim-level duplicates from step 4e and NOT the legacy collisions from
     * step 6a, and that is a resolution of a contradiction in rev 268 rather than an omission.</b>
     * Step 8b there says to open this task "per disputed employment from step 6a" and to link "the
     * absorbed claim" as its subject - but step 6a is narrowed to {@code role_basis = 'legacy'} on
     * both sides, and a legacy rating has no claim by definition. A blocking task with no subject
     * claim is refused outright by {@code assert_blocking_has_a_subject}, and
     * {@code role_conflict_reviews} is evidence-only and deliberately cannot hold a rating. So the
     * task is opened where there is a claim to be its subject; a legacy collision's record is the
     * held rating, its {@code merge_duplicate_of} marker and its {@code review_supersessions} row,
     * which is exactly the provenance that table's {@code duplicate_on_merge} cause describes.
     */
    private Future<Void> openDuplicateRatingTasks(SqlConnection conn, long survivor, UUID adminId,
                                                  Counts n) {
        // The disputed employments first, then one upsert each.
        //
        // Per row rather than one set-based INSERT ... RETURNING, deliberately: joining the
        // returned rows back to their inputs would mean reconstructing case_key in application
        // SQL, and a generated column's expression duplicated anywhere is an expression that can
        // drift. On a drift the join would silently match nothing and no task would be opened,
        // which is the kind of failure that looks like "there was no conflict". The set here is
        // the duplicate claims of one merge, so the loop costs nothing.
        return conn.query("""
                SELECT d.claim_id              AS subject_claim,
                       a.duplicate_of_claim_id AS evidence_claim,
                       ch.id                   AS role_id,
                       a.company_id, a.title_key, a.title,
                       COALESCE(ch.start_day::text, 'unknown') AS period_key,
                       m.name  AS manager_name,
                       co.name AS company_name
                  FROM dup_claims d
                  JOIN role_claims a     ON a.id  = d.claim_id
                  JOIN role_claims k     ON k.id  = a.duplicate_of_claim_id
                  JOIN career_history ch ON ch.id = k.resolved_role_id
                  JOIN managers  m       ON m.id  = a.manager_id
                  JOIN companies co      ON co.id = a.company_id
                """).execute()
            .compose(rows -> {
                Future<Void> chain = Future.succeededFuture();
                List<Row> disputed = new ArrayList<>();
                for (Row r : rows) disputed.add(r);
                n.conflictsOpened = disputed.size();
                for (Row d : disputed) {
                    chain = chain.compose(v -> conn.preparedQuery("""
                            INSERT INTO role_conflicts
                                (kind, manager_id, company_id, title_key, period_key, role_id,
                                 manager_name, company_name, title, note)
                            VALUES ('duplicate_rating_on_merge', $1, $2, $3, $4, $5, $6, $7, $8,
                                    'Opened by a manager merge: one contributor holds two claims '
                                    || 'on this employment. The held rating is the subject; the '
                                    || 'live one is evidence.')
                                -- One OPEN task per disputed employment per kind. Two absorbed
                                -- claims duplicated onto one role share a case_key, so the second
                                -- is a no-op upsert rather than a unique violation, and the
                                -- RETURNING hands back the task that already exists.
                                ON CONFLICT (case_key, kind) WHERE resolved_at IS NULL
                                DO UPDATE SET note = role_conflicts.note
                             RETURNING id
                            """)
                        .execute(Tuple.of(survivor, d.getLong("company_id"),
                                          d.getString("title_key"), d.getString("period_key"),
                                          d.getLong("role_id"), d.getString("manager_name"),
                                          d.getString("company_name"), d.getString("title")))
                        .map(rs -> rs.iterator().next().getLong("id"))
                        .compose(conflictId -> conn.preparedQuery("""
                                INSERT INTO role_conflict_claims (conflict_id, claim_id, role)
                                VALUES ($1, $2, 'subject')
                                    ON CONFLICT (conflict_id, claim_id)
                                    DO UPDATE SET role = 'subject'
                                """)
                            .execute(Tuple.of(conflictId, d.getLong("subject_claim")))
                            .compose(x -> d.getLong("evidence_claim") == null
                                ? Future.succeededFuture()
                                : conn.preparedQuery("""
                                    INSERT INTO role_conflict_claims (conflict_id, claim_id, role)
                                    VALUES ($1, $2, 'evidence')
                                        ON CONFLICT (conflict_id, claim_id) DO NOTHING
                                    """)
                                    .execute(Tuple.of(conflictId, d.getLong("evidence_claim")))
                                    .mapEmpty())
                            .mapEmpty()));
                }
                return chain;
            });
    }

    // ── Role merge ────────────────────────────────────────────────────────────

    /**
     * Merges one employment role into another on the SAME manager.
     *
     * <p>Rev 268: "Same rules, smaller scope: two roles on one manager, one supersedes the other,
     * claims and ratings repoint, duplicate-contributor collisions recorded. This is also how the
     * ambiguous-resolution and unknown-period conflict queues are worked."
     *
     * <p>Every rule from the manager merge applies here with the manager held constant: the
     * superseded role is kept and pointed at its replacement, claims are redirected with the
     * canonicalization audited, a contributor who already holds a claim on the keeper has theirs
     * marked duplicate and its rating held, and withdrawn ratings follow the redirection.
     *
     * <p>There is no new endpoint for this. It is the operation the moderation queues will call in
     * phase 4, and wiring a UI to it now is phase 4's work.
     */
    public Future<JsonObject> mergeRoles(long managerId, long keepRoleId, long supersededRoleId,
                                         UUID adminId) {
        if (keepRoleId == supersededRoleId) {
            return Future.failedFuture(new IllegalArgumentException(
                "A role cannot be merged into itself"));
        }
        return withRetry(() -> db.withTransaction(conn ->
            mergeRolesOnce(conn, managerId, keepRoleId, supersededRoleId, adminId)), 1);
    }

    private Future<JsonObject> mergeRolesOnce(SqlConnection conn, long managerId, long keepRoleId,
                                              long supersededRoleId, UUID adminId) {
        Counts n = new Counts();
        return deferTheComposites(conn)
            // The canonical order, starting at managers even though this changes no manager row:
            // step 10 rewrites its aggregates, and taking the strongest mode at first acquisition
            // is what stops two of these from deadlocking on the upgrade.
            .compose(v -> conn.preparedQuery(
                    "SELECT id FROM managers WHERE id = $1 FOR UPDATE")
                .execute(Tuple.of(managerId)))
            .compose(v -> conn.preparedQuery("""
                    SELECT id, manager_id, company_id, state, title,
                           period_known, start_day
                      FROM career_history
                     WHERE id IN ($1, $2) ORDER BY id FOR UPDATE
                    """).execute(Tuple.of(keepRoleId, supersededRoleId)))
            .compose(roles -> {
                if (roles.rowCount() < 2) {
                    return Future.failedFuture(new IllegalStateException(
                        "One or both roles no longer exist, so nothing was merged."));
                }
                Long keepCompany = null, goneCompany = null;
                String keepTitle = null, goneTitle = null;
                boolean keepPeriodKnown = false, gonePeriodKnown = false;
                java.time.LocalDate keepStart = null, goneStart = null;
                for (Row r : roles) {
                    if (r.getLong("manager_id") != managerId) {
                        return Future.failedFuture(new IllegalStateException(
                            "Both roles must belong to the same manager."));
                    }
                    if (r.getLong("id") == keepRoleId) {
                        keepCompany     = r.getLong("company_id");
                        keepTitle       = r.getString("title");
                        keepPeriodKnown = Boolean.TRUE.equals(r.getBoolean("period_known"));
                        keepStart       = r.getLocalDate("start_day");
                    } else {
                        goneCompany     = r.getLong("company_id");
                        goneTitle       = r.getString("title");
                        gonePeriodKnown = Boolean.TRUE.equals(r.getBoolean("period_known"));
                        goneStart       = r.getLocalDate("start_day");
                    }
                }
                // The employer is part of an employment's identity, and claim_resolved_role_matches
                // keys on it. Merging across employers would silently move a rating's attribution
                // to a different company, which is the failure the whole analytics correction
                // exists to prevent.
                if (!keepCompany.equals(goneCompany)) {
                    return Future.failedFuture(new IllegalStateException(
                        "These roles are at different employers and cannot be merged. Correct the "
                        + "employer on one of them first."));
                }
                /*
                  AND THE EMPLOYER ALONE DOES NOT ESTABLISH THAT TWO ROWS ARE ONE EMPLOYMENT.

                  This check did not exist. The four above let an admin merge "Dispatch Manager"
                  into "Dispatch Director" at one employer, and redirectClaims below then sets
                  resolved_role_id = equivalent_role for every claim on the absorbed row - so
                  every rating of the manager job was reattributed to the director job, live, with
                  nothing in the audit saying a different job had been named.

                  A PROMOTION IS THE ORDINARY CASE of two rows at one employer that are two
                  different jobs, and it is the case the attribution most has to survive: an
                  opinion about somebody as Engineering Manager from 2020 to 2023 is not an
                  opinion about the Engineering Director they became.

                  No test saw it because every other role-merge test seeds both rows with the SAME
                  title, so the suite exercised the merge thoroughly and never asked the question.

                  WHY THE TITLE ALONE IS NOT THE TEST EITHER, and this is the part worth
                  reading before tightening it further. An admin merging a duplicate very often
                  has two rows whose WORDING differs completely and which are still one job:
                  "Depot Supervisor" and "Dispatch Lead" recorded for the same employment, one of
                  them simply wrong. Refusing on unequal titles would block the single most common
                  legitimate use of this operation, which is why the first attempt at this guard
                  was wrong and why ModerationIntegrationTest caught it.

                  What separates the two cases is the DATES, which is exactly what the manager
                  merge already keys on (company_id + title_key + start_day, both periods known).
                  Two rows with two different KNOWN start days are two successive jobs. Two rows
                  sharing a start day, or either period unknown, are one employment recorded
                  twice. So the refusal is: the titles name different jobs AND the dates
                  positively say these are two of them.

                  sameRole, not title_key equality, so that "Ops Director" and "Director of
                  Operations" pass as one job spelled two ways. It is the same helper the
                  correction path uses, so the two notions of "the same role" cannot drift apart.

                  WHAT THIS DOES NOT CATCH, stated rather than glossed: a promotion where the
                  later role carries no dates is indistinguishable, from the data alone, from a
                  duplicate with the wrong title, and it is allowed. The data has to say "two
                  jobs" before the platform overrides an admin who has deliberately chosen two
                  rows. Where it does say so, the admin's route is to correct the title or the
                  dates FIRST, through the career editor's 'correct' intent, which keeps the row
                  id and so leaves every rating attached by construction.
                */
                boolean titlesNameOneJob = TitleEquivalence.sameRole(keepTitle, goneTitle);
                boolean datesSayTwoJobs  = keepPeriodKnown && gonePeriodKnown
                                        && keepStart != null && goneStart != null
                                        && !keepStart.equals(goneStart);
                if (!titlesNameOneJob && datesSayTwoJobs) {
                    return Future.failedFuture(new IllegalStateException(
                        "\"" + goneTitle + "\" (from " + goneStart + ") and \"" + keepTitle
                        + "\" (from " + keepStart + ") are different jobs at this employer, not "
                        + "one job recorded twice, so merging them would move the ratings of one "
                        + "onto the other. If they are the same job, correct the title or the "
                        + "dates on one of them first, then merge."));
                }
                return conn.preparedQuery("""
                        SELECT id FROM role_claims WHERE manager_id = $1 ORDER BY id FOR UPDATE
                        """).execute(Tuple.of(managerId));
            })
            // The same plan the manager merge builds, with one hand-made row: this caller has
            // already decided which role supersedes which, so there is nothing to detect.
            .compose(v -> conn.query("""
                    CREATE TEMP TABLE role_plan (
                      absorbed_role   BIGINT PRIMARY KEY,
                      equivalent_role BIGINT NOT NULL
                    ) ON COMMIT DROP
                    """).execute())
            .compose(v -> conn.preparedQuery(
                    "INSERT INTO role_plan (absorbed_role, equivalent_role) VALUES ($1, $2)")
                .execute(Tuple.of(supersededRoleId, keepRoleId)))
            .compose(v -> conn.preparedQuery("""
                    UPDATE career_history
                       SET state = 'superseded', superseded_by = $2, updated_at = now()
                     WHERE id = $1
                    """).execute(Tuple.of(supersededRoleId, keepRoleId)))
            .compose(superseded -> { n.rolesSuperseded = superseded.rowCount();
                                     return redirectClaims(conn, adminId, n); })
            .compose(v -> holdDuplicateClaimRatings(conn, n))
            .compose(v -> conn.query("""
                    CREATE TEMP TABLE colliding (
                      absorbed_task BIGINT PRIMARY KEY, surviving_task BIGINT NOT NULL
                    ) ON COMMIT DROP
                    """).execute())
            .compose(v -> openDuplicateRatingTasks(conn, managerId, adminId, n))
            .compose(v -> resolveMergedEmployment(conn))
            .compose(v -> recalculate(conn, managerId))
            .map(v -> n.toJson());
    }

    // ── Shared plumbing ───────────────────────────────────────────────────────

    private Future<Void> holdAll(SqlConnection conn, List<UUID> reviewIds) {
        Future<Void> chain = Future.succeededFuture();
        for (UUID id : reviewIds) {
            chain = chain.compose(v -> dispositions.set(conn, id, ReviewDisposition.HELD));
        }
        return chain;
    }

    /**
     * The cached aggregates, rewritten from the ratings that are now live on the manager.
     *
     * <p>Rev 268 writes this as {@code PERFORM recalc_managers(ARRAY[...])}. No such function
     * exists in this database: the recalculation lives in application code, and this is the same
     * statement {@code ManagerRepository.mergeInlineRecalculate} runs - run here on the merge's own
     * connection, and for BOTH managers rather than only the survivor.
     */
    private Future<Void> recalculate(SqlConnection conn, long managerId) {
        return conn.preparedQuery("""
                UPDATE managers SET
                    reviews_count     = sub.cnt,
                    overall_rating    = sub.overall_rating,
                    category_averages = sub.cats::jsonb
                FROM (
                    SELECT
                        COUNT(*)::INTEGER AS cnt,
                        ROUND(AVG(overall_rating)::NUMERIC, 1) AS overall_rating,
                        json_build_object(
                            'Communication Style',               ROUND(AVG(communication_style)::NUMERIC,1),
                            'Perceived Approachability',         ROUND(AVG(perceived_approachability)::NUMERIC,1),
                            'Perceived Clarity of Expectations', ROUND(AVG(perceived_clarity_of_expectations)::NUMERIC,1),
                            'Feedback Style',                    ROUND(AVG(feedback_style)::NUMERIC,1),
                            'Perceived Supportiveness',          ROUND(AVG(perceived_supportiveness)::NUMERIC,1),
                            'Decision Making Style',             ROUND(AVG(decision_making_style)::NUMERIC,1),
                            'Organization and Planning Style',   ROUND(AVG(organization_and_planning_style)::NUMERIC,1),
                            'Delegation Style',                  ROUND(AVG(delegation_style)::NUMERIC,1),
                            'Perceived Professional Demeanor',   ROUND(AVG(perceived_professional_demeanor)::NUMERIC,1),
                            'Overall Working Experience',        ROUND(AVG(overall_working_experience)::NUMERIC,1)
                        )::text AS cats
                    FROM reviews
                     WHERE manager_id = $1 AND deleted_at IS NULL AND disposition = 'live'
                ) sub
                WHERE managers.id = $1
                """).execute(Tuple.of(managerId)).mapEmpty();
    }

    /**
     * Retries the whole transaction on a deadlock or serialization failure, at most three times.
     *
     * <p>Nothing is partially applied, because each attempt is one transaction. After the final
     * attempt the caller gets the error rather than a success: the one thing never done is catching
     * the failure and continuing, which would leave the roles moved and the ratings behind.
     *
     * <p>The backoff is jittered so two merges that deadlocked do not retry in lockstep and
     * deadlock again. It is scheduled on the Vert.x context rather than slept on, because this runs
     * on an event loop; with no context - a plain test thread - it retries immediately, which is
     * correct but unjittered.
     */
    private Future<JsonObject> withRetry(java.util.function.Supplier<Future<JsonObject>> attempt,
                                         int attemptNo) {
        return attempt.get().recover(err -> {
            if (attemptNo >= MAX_ATTEMPTS || !isRetriable(err)) return Future.failedFuture(err);
            long backoffMs = (1L << (attemptNo - 1)) * 20L
                           + ThreadLocalRandom.current().nextLong(20L);
            io.vertx.core.Context ctx = io.vertx.core.Vertx.currentContext();
            if (ctx == null) return withRetry(attempt, attemptNo + 1);
            io.vertx.core.Promise<JsonObject> retried = io.vertx.core.Promise.promise();
            ctx.owner().setTimer(backoffMs, t ->
                withRetry(attempt, attemptNo + 1).onComplete(retried));
            return retried.future();
        });
    }

    private static boolean isRetriable(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof PgException pg
                && (DEADLOCK_DETECTED.equals(pg.getSqlState())
                 || SERIALIZATION_FAILURE.equals(pg.getSqlState()))) {
                return true;
            }
        }
        return false;
    }

    /** The manifest. Every number here is something an admin may have to be told. */
    private static final class Counts {
        long eventId;
        int rolesMoved, rolesSuperseded, claimsMoved, claimsRedirected;
        int ratingsMoved, ratingsHeld, supersessionsRecorded;
        int conflictsFolded, conflictsMoved, conflictsOpened;
        int opportunitiesMoved, opportunitiesRetired;
        int seedsRetired;
        /** Whether the survivor's own title and company moved to a newer employment. */
        boolean headlineUpdated;
        /**
         * Jobs that existed only on a manager record and are now in the career history.
         *
         * <p>Reported because it is the count an admin needs to sanity-check the merge they
         * just ran: it is how many employments would have been lost before this existed.
         */
        int headlinesMaterialised;
        /**
         * Roles the admin's arrangement actually wrote to.
         *
         * <p>Reported because an arrangement that silently matched nothing looks exactly like one
         * that was applied, and the pair an entry names is resolved in SQL rather than by the
         * caller: a typed title or a superseded role is a row that is not there, and the admin has
         * to be able to tell that from a merge that did as it was told.
         */
        int rolesArranged;

        JsonObject toJson() {
            return new JsonObject()
                .put("rolesArranged",     rolesArranged)
                .put("mergeEventId",      eventId)
                // 'moved' and 'parked' keep the names the previous merge reported, because the
                // admin client reads them. 'parked' no longer means soft-deleted: it is the count
                // of ratings held and marked, every one of which is still there.
                .put("moved",             ratingsMoved)
                .put("parked",            ratingsHeld)
                .put("headlineUpdated",   headlineUpdated)
                .put("headlinesMaterialised", headlinesMaterialised)
                .put("rolesMoved",        rolesMoved)
                .put("rolesSuperseded",   rolesSuperseded)
                .put("claimsMoved",       claimsMoved)
                .put("claimsRedirected",  claimsRedirected)
                .put("ratingsHeld",       ratingsHeld)
                .put("supersessions",     supersessionsRecorded)
                .put("conflictsFolded",   conflictsFolded)
                .put("conflictsMoved",    conflictsMoved)
                .put("conflictsOpened",   conflictsOpened)
                .put("opportunitiesMoved",   opportunitiesMoved)
                .put("opportunitiesRetired", opportunitiesRetired)
                .put("seedsRetired",         seedsRetired);
        }
    }
}
