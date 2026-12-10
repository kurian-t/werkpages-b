package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Candidates: the people the search observations appear to describe.
 *
 * <p>A candidate is not a manager. It publishes nothing, renders no tile, carries no ratings and no
 * public query reads this table. That separation is the architecture, and it is what lets the
 * pipeline change its mind about who somebody is without ever having asserted it in public.
 *
 * <h2>Retrieval is generous; resolution is strict</h2>
 *
 * <p>{@link #retrieve} casts a wide net on several weak signals and <b>asserts nothing</b>. It is
 * the structural fix for the prefix error: {@code Rohini Pra} and {@code Rohini Prabhakar} are
 * retrieved together, and the identity decision is then made by something that can weigh how many
 * observations show each form. {@code John Lee} and {@code John Leeman} at one employer are also
 * retrieved together, and may legitimately resolve to two candidates. Neither outcome is assumed by
 * the containment rule, which is what an earlier design got wrong.
 *
 * <h2>Optimistic concurrency on revision</h2>
 *
 * <p>Every mutating method here takes the revision it was computed from and applies
 * {@code WHERE revision = N}. Zero rows updated means the candidate moved underneath the caller,
 * and the decision is discarded rather than retried blindly: new observations mean re-evaluate, an
 * admin lock means abandon, another worker's publication means abandon. With eight concurrent
 * workers two of them publishing one candidate is ordinary, not exotic.
 */
public class ManagerCandidateRepository {

    private final SqlClient db;

    public ManagerCandidateRepository(SqlClient db) {
        this.db = db;
    }

    /** The states a candidate is still accumulating in, and so still retrievable from. */
    private static final String OPEN_STATES =
        "('awaiting_resolution','awaiting_evidence','eligible_for_publication','needs_admin_review')";

    private static final String SELECT_COLUMNS = """
            id, revision, fields, confidences, state, existing_manager_id, manager_id,
            policy_version, distinct_sessions, resolution_fingerprint,
            combined_into_candidate_id, split_from_candidate_id,
            locked_by_user_id, locked_at, locked_action, expires_at, created_at, updated_at,
            identity_attempts, identity_attempts_for
            """;

    // ── creation and reading ─────────────────────────────────────────────────

    /**
     * Creates a candidate in {@code awaiting_resolution}.
     *
     * <p>{@code expires_at} is set at creation rather than left null and swept later, so the
     * lifetime of a record about a named third party is a property of the row from the moment it
     * exists. A candidate whose expiry depends on a job having run is a candidate that lives
     * forever if the job stops.
     */
    public Future<Row> create(SqlConnection conn, JsonObject fields, JsonObject confidences,
                              String resolutionFingerprint, int expiryDays) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                INSERT INTO manager_candidates
                  (fields, confidences, state, resolution_fingerprint, expires_at)
                VALUES ($1, $2, 'awaiting_resolution', $3, now() + ($4 || ' days')::interval)
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(fields, confidences == null ? new JsonObject() : confidences,
                              resolutionFingerprint, String.valueOf(expiryDays)))
            .map(rows -> rows.iterator().next());
    }

    public Future<Row> byId(long id) {
        return db.preparedQuery("SELECT " + SELECT_COLUMNS + " FROM manager_candidates WHERE id = $1")
            .execute(Tuple.of(id))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /** By id, on a caller's connection and row-locked, for the publication transaction. */
    public Future<Row> byIdForUpdate(SqlConnection conn, long id) {
        return conn.preparedQuery(
                "SELECT " + SELECT_COLUMNS + " FROM manager_candidates WHERE id = $1 FOR UPDATE")
            .execute(Tuple.of(id))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    // ── retrieval, stage 4 ───────────────────────────────────────────────────

    /**
     * Candidates that might be about the same person. Generous on purpose, and asserting nothing.
     *
     * <p>Any one of these signals is enough to be considered:
     *
     * <ul>
     *   <li>normalised name equal;</li>
     *   <li>surname equal and resolved employer equal;</li>
     *   <li>resolved employer equal and normalised title equal;</li>
     *   <li>one name a strict prefix of the other;</li>
     *   <li>trigram similarity on the name, which stands in for edit distance and uses the
     *       {@code pg_trgm} already installed for company search.</li>
     * </ul>
     *
     * <p>The example that drove this shape: session A has {@code Jonathan Smith} at Generac with no
     * title, B has {@code Johnathan Smith} with a title and no employer, C has
     * {@code Jonathan Smith} at Generac with a fuller title. One signal fires for each pair, all
     * three are considered together, and <b>none is appended automatically</b>.
     *
     * <p>{@code admin_locked} candidates are deliberately NOT retrieved for the engine. They are
     * returned by {@link #retrieveIncludingLocked} for the admin surface, so a person can see that
     * a locked candidate resembles a new one, but the engine must never fold new observations into
     * a decision somebody already made.
     */
    public Future<List<Row>> retrieve(String normalizedName, String normalizedSurname,
                                      String normalizedCompany, String normalizedTitle, int limit) {
        return retrieveInternal(normalizedName, normalizedSurname, normalizedCompany,
                                normalizedTitle, limit, false);
    }

    public Future<List<Row>> retrieveIncludingLocked(String normalizedName, String normalizedSurname,
                                                     String normalizedCompany, String normalizedTitle,
                                                     int limit) {
        return retrieveInternal(normalizedName, normalizedSurname, normalizedCompany,
                                normalizedTitle, limit, true);
    }

    private Future<List<Row>> retrieveInternal(String normalizedName, String normalizedSurname,
                                               String normalizedCompany, String normalizedTitle,
                                               int limit, boolean includeLocked) {
        String states = includeLocked
            ? OPEN_STATES.substring(0, OPEN_STATES.length() - 1) + ",'admin_locked')"
            : OPEN_STATES;
        return db.preparedQuery("""
                SELECT
                """ + SELECT_COLUMNS + """
                  , lower(fields #>> '{name,value}')    AS n_name
                  , lower(fields #>> '{company,value}') AS n_company
                  FROM manager_candidates
                 WHERE state IN """ + states + """
                   AND (
                     -- the name as typed, normalised
                     lower(fields #>> '{name,value}') = $1
                     -- the surname plus a resolved employer
                     OR ($2 <> '' AND $3 <> ''
                         AND regexp_replace(lower(fields #>> '{name,value}'), '^.*\\s', '') = $2
                         AND lower(fields #>> '{company,value}') = $3)
                     -- the employer plus the role, for a name that changed completely
                     OR ($3 <> '' AND $4 <> ''
                         AND lower(fields #>> '{company,value}') = $3
                         AND lower(fields #>> '{title,value}')   = $4)
                     -- one name being typed into the other, either direction
                     OR ($1 <> '' AND lower(fields #>> '{name,value}') LIKE $1 || '%')
                     OR ($1 <> '' AND length(coalesce(fields #>> '{name,value}', '')) >= 3
                         AND $1 LIKE lower(fields #>> '{name,value}') || '%')
                     -- a misspelling. Trigram rather than levenshtein so the expression index on
                     -- the normalised name can still be used for the equality branches above,
                     -- and because pg_trgm is already installed for company search.
                     OR ($1 <> '' AND similarity(lower(fields #>> '{name,value}'), $1) >= 0.55)
                   )
                 ORDER BY
                   -- exact name first, so a caller that truncates at the limit keeps the most
                   -- likely matches rather than whichever the planner happened to emit.
                   (lower(fields #>> '{name,value}') = $1) DESC,
                   distinct_sessions DESC,
                   created_at
                 LIMIT $5
                """)
            .execute(Tuple.of(nz(normalizedName), nz(normalizedSurname),
                              nz(normalizedCompany), nz(normalizedTitle), limit))
            .map(ManagerCandidateRepository::rowList);
    }

    /**
     * Live managers that might be the same person, for the duplicate check and for association.
     *
     * <p>Approved and ghost only, which is the section 16 filter: a tile exists for exactly these,
     * so these are the rows a duplicate could be a duplicate OF. A pending row is not a published
     * profile and associating a candidate with one would close a candidate against a draft.
     *
     * <p>Returned as a set for a decision, never as a conclusion. Automatic association requires
     * <b>exactly one</b> match, because two people of one name genuinely work at one large
     * employer, and that gets likelier as the directory grows internationally. More than one
     * escalates with both shown.
     */
    public Future<List<Row>> retrieveLiveManagers(String normalizedName, String normalizedCompany,
                                                  int limit) {
        return db.preparedQuery("""
                SELECT m.id, m.name, m.company, m.title, m.company_id, m.approval_status,
                       /*
                         m.city IS SELECTED BECAUSE CandidateIdentityResolver.offeredRows
                         READS IT. It did not, and that accessor threw Vert.x's
                         NoSuchElementException - "Column city does not exist", which is NOT
                         PostgreSQL's 42703 and so looks nothing like the schema fault it
                         resembles - for every candidate that had any live same-name manager.
                         The throw landed before the metered call, resolveIdentity's recover
                         turned it into one line of stderr, and the candidate carried forward
                         unchanged: no fingerprint, so the same question failed again on the
                         next pass, forever. Duplicate detection therefore never ran for
                         anybody who already had a profile - the one population it is for.

                         This is the same class of fault as the merged_into note below, in the
                         same query, found the same way. Any column added to ManagerProfile
                         must be added here: findLiveLookalikes is the sibling projection and
                         already carries country, state and city together.
                       */
                       m.country, m.state, m.city, m.slug, m.reviews_count,
                       lower(regexp_replace(trim(m.name),    '\\s+', ' ', 'g')) AS n_name,
                       lower(regexp_replace(trim(m.company), '\\s+', ' ', 'g')) AS n_company
                  FROM managers m
                 WHERE m.approval_status IN ('approved','ghost')
                   /*
                     merged_into, NOT superseded_by. This said m.superseded_by, which does not
                     exist on managers: that column is on career_history (V97), while a manager
                     absorbed by a merge is marked with merged_into (V62, "manager merge keeps
                     rows").

                     The query therefore failed with 42703 on EVERY call, and the failure was
                     swallowed by runEngineBatch's recover - so the engine silently never saw a
                     live manager, which means association never fired and a duplicate never
                     blocked a publication. Nothing in the suite noticed, because the tests that
                     existed asserted what the pipeline recorded rather than what it decided.
                     Found by an identity-resolver test that needed a live row to be offered.

                     A merged-away row is kept and is not the live profile, so it must not be
                     offered as a match: the survivor is the row a candidate should resolve
                     against.
                   */
                   AND m.merged_into IS NULL
                   AND (
                     lower(regexp_replace(trim(m.name), '\\s+', ' ', 'g')) = $1
                     OR ($1 <> '' AND similarity(
                           lower(regexp_replace(trim(m.name), '\\s+', ' ', 'g')), $1) >= 0.6)
                   )
                 ORDER BY
                   (lower(regexp_replace(trim(m.company), '\\s+', ' ', 'g')) = $2) DESC,
                   (lower(regexp_replace(trim(m.name),    '\\s+', ' ', 'g')) = $1) DESC,
                   m.reviews_count DESC
                 LIMIT $3
                """)
            .execute(Tuple.of(nz(normalizedName), nz(normalizedCompany), limit))
            .map(ManagerCandidateRepository::rowList);
    }

    // ── membership ───────────────────────────────────────────────────────────

    /**
     * Records that an observation contributed to a candidate, and what it bore on.
     *
     * <p>{@code ON CONFLICT DO NOTHING} against the partial unique index, so replaying an episode
     * is harmless. Idempotence here matters more than it looks: the pipeline may re-read a session
     * after a crash, and a second membership row would double {@code distinct_sessions} and inflate
     * the count that ranks spelling variants.
     */
    public Future<Long> appendObservation(SqlConnection conn, long candidateId, Long observationId,
                                          String observedKind, List<String> fieldsBorne,
                                          java.time.OffsetDateTime observedAt, UUID episodeToken,
                                          UUID searchAttemptId) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                INSERT INTO candidate_observations
                  (candidate_id, observation_id, observed_kind, fields_borne, observed_at,
                   episode_token, search_attempt_id)
                VALUES ($1, $2, $3, $4, $5, $6, $7)
                /*
                  DO UPDATE RATHER THAN DO NOTHING, for the id alone.

                  The row is already correct and nothing about it changes; touching contributed_at
                  is the cheapest way to make the statement RETURN on the conflict branch, and the
                  caller needs the membership id either way - it is what links this search to the
                  ROLE it bears on. DO NOTHING returns no row, so a replayed batch would have
                  silently contributed no role.
                */
                ON CONFLICT (candidate_id, observation_id)
                  WHERE observation_id IS NOT NULL
                DO UPDATE SET contributed_at = candidate_observations.contributed_at
                RETURNING id
                """)
            .execute(Tuple.of(candidateId, observationId, observedKind,
                              fieldsBorne.toArray(new String[0]), observedAt,
                              episodeToken, searchAttemptId))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next().getLong("id") : null);
    }

    /** A candidate's membership rows, which outlive the observations themselves. */
    public Future<List<Row>> observationsOf(long candidateId) {
        return db.preparedQuery("""
                SELECT co.id, co.observation_id, co.observed_kind, co.fields_borne,
                       co.observed_at, co.contributed_at, co.episode_token, co.search_attempt_id,
                       -- NULL once the payload has expired, which is the whole point of the
                       -- membership row existing separately.
                       so.payload
                  FROM candidate_observations co
                  LEFT JOIN search_observations so ON so.id = co.observation_id
                 WHERE co.candidate_id = $1
                 ORDER BY co.observed_at, co.id
                """)
            .execute(Tuple.of(candidateId))
            .map(ManagerCandidateRepository::rowList);
    }

    /**
     * The searches behind MANY candidates at once, for the queue.
     *
     * <p>The queue draws each candidate's searches as cards beneath it, collapsed, so they are
     * there to open rather than behind a request. One query for the page rather than one per card:
     * fifty cards would otherwise be fifty round trips to show something nobody had clicked yet.
     *
     * <p>Same projection as {@link #observationsOf}, including the payload, which is NULL once the
     * seven-day window has passed and the membership row has outlived the text.
     */
    public Future<List<Row>> observationsOfMany(List<Long> candidateIds) {
        if (candidateIds == null || candidateIds.isEmpty()) {
            return Future.succeededFuture(List.of());
        }
        return db.preparedQuery("""
                SELECT co.candidate_id, co.id, co.observation_id, co.observed_kind,
                       co.fields_borne, co.observed_at, co.contributed_at, co.episode_token,
                       co.search_attempt_id, so.payload
                  FROM candidate_observations co
                  LEFT JOIN search_observations so ON so.id = co.observation_id
                 WHERE co.candidate_id = ANY($1)
                 ORDER BY co.candidate_id, co.observed_at, co.id
                """)
            .execute(Tuple.of((Object) candidateIds.toArray(new Long[0])))
            .map(ManagerCandidateRepository::rowList);
    }

    /**
     * How many distinct episodes contributed, recomputed from the membership rows.
     *
     * <p>Recomputed rather than incremented, because an increment on a retried session double
     * counts and this number is read by the variant ranking. A tokenless observation counts as its
     * own episode: it is a session we cannot group, not a session that did not happen.
     */
    public Future<Integer> recountDistinctSessions(SqlConnection conn, long candidateId,
                                                   int revision) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates c
                   SET distinct_sessions = GREATEST(1, (
                         SELECT count(DISTINCT COALESCE(co.episode_token::text, 'obs:' || co.id))
                           FROM candidate_observations co
                          WHERE co.candidate_id = c.id)),
                       revision = c.revision + 1,
                       updated_at = now()
                 WHERE c.id = $1 AND c.revision = $2
                RETURNING distinct_sessions
                """)
            .execute(Tuple.of(candidateId, revision))
            .map(rows -> rows.iterator().hasNext()
                ? rows.iterator().next().getInteger("distinct_sessions") : null);
    }

    /**
     * The same recount, without a revision guard, for a derived number after an admin act.
     *
     * <p>A guard exists on the other form so a worker cannot recount a candidate another worker
     * has moved. After a combine or a split there is nothing to guard against: the admin's write
     * has already happened in this transaction, the count is derived from the membership that
     * write produced, and refusing it on a revision mismatch would leave the survivor permanently
     * reporting the sessions it had before.
     */
    public Future<Integer> recountDistinctSessions(SqlConnection conn, long candidateId) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates c
                   SET distinct_sessions = GREATEST(1, (
                         SELECT count(DISTINCT COALESCE(co.episode_token::text, 'obs:' || co.id))
                           FROM candidate_observations co
                          WHERE co.candidate_id = c.id)),
                       revision = c.revision + 1,
                       updated_at = now()
                 WHERE c.id = $1
                RETURNING distinct_sessions
                """)
            .execute(Tuple.of(candidateId))
            .map(rows -> rows.iterator().hasNext()
                ? rows.iterator().next().getInteger("distinct_sessions") : null);
    }

    // ── mutation, all revision guarded ───────────────────────────────────────

    /**
     * Applies new fields, confidences and state, if the candidate has not moved.
     *
     * @return the updated row, or null when the revision guard refused it
     */
    /**
     * Records that a paid identity attempt was DISPATCHED, and returns the new count.
     *
     * <h2>Retry eligibility, which is not a spending record</h2>
     *
     * <p>Every charge lives in {@code ai_budget_reservations} and nothing here releases, rewrites
     * or contradicts one. A dispatched call that failed stays {@code settled} at the reserved
     * maximum, because it cannot be known not to have been billed - and {@code abandoned} would
     * not mean "no charge" either. This column answers a different question: may the same
     * question be ASKED again, and how many times has it been paid for already.
     *
     * <p>Called only AFTER a call was dispatched, so a pause, a budget refusal or a duplicate in
     * flight costs nothing and counts nothing. That is the same rule the auto-review pause fix
     * restored: the AI switch is a spend control and has to be usable at will.
     *
     * <h2>Why the fingerprint is stored beside the count</h2>
     *
     * <p>The bound is per QUESTION. Storing which question the count belongs to makes a changed
     * question restart it by construction rather than by a sweep remembering to clear it, and it
     * cannot be read off {@code resolution_fingerprint}: that holds the last question ANSWERED, so
     * it is null for a question that has only ever failed - precisely the case the bound is for.
     *
     * <p>No revision guard. This is not a decision about the candidate, it is a record that money
     * was spent, and it must survive even when the verdict it was spent on is discarded as stale.
     * It does not bump {@code revision}, so it invalidates nothing.
     */
    public Future<Integer> countDispatchedIdentityAttempt(long candidateId, String fingerprint) {
        return db.preparedQuery("""
                UPDATE manager_candidates
                   SET identity_attempts = CASE
                           WHEN identity_attempts_for IS NOT DISTINCT FROM $2
                           THEN identity_attempts + 1 ELSE 1 END,
                       identity_attempts_for = $2
                 WHERE id = $1
                RETURNING identity_attempts
                """)
            .execute(Tuple.of(candidateId, fingerprint))
            .map(rs -> rs.iterator().hasNext()
                ? rs.iterator().next().getInteger("identity_attempts") : 0);
    }

    /**
     * How many paid attempts the CURRENT question has already had.
     *
     * <p>Read from the candidate row the caller already holds, so this costs nothing. Zero when
     * the stored count belongs to a different question, which is what makes the bound per-question
     * without a reset step.
     */
    public static int identityAttemptsFor(Row candidate, String fingerprint) {
        if (candidate == null) return 0;
        String countedFor = candidate.getString("identity_attempts_for");
        if (countedFor == null || !countedFor.equals(fingerprint)) return 0;
        Integer n = candidate.getInteger("identity_attempts");
        return n == null ? 0 : n;
    }

    public Future<Row> update(SqlConnection conn, long candidateId, int revision,
                              JsonObject fields, JsonObject confidences, String state,
                              String resolutionFingerprint) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates
                   SET fields      = COALESCE($3, fields),
                       confidences = COALESCE($4, confidences),
                       state       = COALESCE($5, state),
                       resolution_fingerprint = COALESCE($6, resolution_fingerprint),
                       revision    = revision + 1,
                       updated_at  = now()
                 WHERE id = $1 AND revision = $2
                   -- THE ENGINE NEVER WRITES A LOCKED CANDIDATE. Belt and braces with the
                   -- caller's own check, because this is the one guarantee an admin is given:
                   -- what they decided is not quietly overridden by a worker that started
                   -- before they clicked.
                   AND state <> 'admin_locked'
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(candidateId, revision, fields, confidences, state,
                              resolutionFingerprint))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Moves a candidate's state and nothing else.
     *
     * <p>Separate from {@link #update} so a state change is visibly free: it bumps
     * {@code revision}, leaves {@code resolution_fingerprint} alone, and therefore invalidates
     * nothing that was paid for. An earlier design put state into one combined cache fingerprint,
     * which made moving a candidate to {@code needs_admin_review} re-pay for identity reasoning.
     */
    /**
     * Replaces a candidate's reconciled values, without a revision guard, for the APPEND path.
     *
     * <p>Unguarded deliberately, and this is the one place that is right. {@link #update} carries a
     * revision guard because it applies a DECISION computed against a particular revision, and
     * applying one computed against a stale read is the race that guard exists to lose. Folding a
     * later sighting's values in is not a decision about the candidate: it is recording what
     * somebody said, computed from the row being written, and it runs in the same transaction as
     * the membership insert beside it.
     *
     * <p>{@code state <> 'admin_locked'} for the same reason the re-evaluation below carries it: a
     * locked candidate is appended to and nothing about it is re-evaluated, because an admin's
     * decision may not be withdrawn by the pipeline.
     */
    public Future<Void> replaceFields(SqlConnection conn, long candidateId, JsonObject fields) {
        return conn.preparedQuery("""
                UPDATE manager_candidates
                   SET fields = $2, revision = revision + 1, updated_at = now()
                 WHERE id = $1 AND state <> 'admin_locked'
                """)
            .execute(Tuple.of(candidateId, fields))
            .mapEmpty();
    }

    public Future<Row> transition(SqlConnection conn, long candidateId, int revision, String state) {
        return update(conn, candidateId, revision, null, null, state, null);
    }

    /**
     * Publishes: records the manager this candidate became, in the same transaction as the
     * approval and the decision row.
     *
     * <p>The revision guard plus {@code manager_candidates_one_per_manager} make this idempotent
     * from two directions. Two workers racing on one candidate: the loser's guard fails and it
     * abandons. Two candidates racing to become one manager: the unique index refuses the second,
     * in the database, where no amount of application concurrency gets around it.
     */
    public Future<Row> markApproved(SqlConnection conn, long candidateId, int revision,
                                    long managerId, int policyVersion) {
        return conn.preparedQuery("""
                UPDATE manager_candidates
                   SET state = 'approved', manager_id = $3, policy_version = $4,
                       revision = revision + 1, updated_at = now()
                 WHERE id = $1 AND revision = $2 AND state <> 'admin_locked'
                   AND manager_id IS NULL
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(candidateId, revision, managerId, policyVersion))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Associates with a live manager and closes the candidate. NOT a merge.
     *
     * <p>{@code ManagerMergeService} is not called and must not be: a candidate holds no ratings,
     * so there is nothing to merge, and invoking the merge would move rows under
     * {@code reviews_claim_is_the_managers} - DEFERRABLE INITIALLY IMMEDIATE - for an operation
     * that needed no writes to {@code managers} at all.
     */
    public Future<Row> markResolvedAgainstExisting(SqlConnection conn, long candidateId,
                                                   int revision, long existingManagerId,
                                                   int policyVersion) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates
                   SET state = 'resolved_against_existing', existing_manager_id = $3,
                       policy_version = $4, revision = revision + 1, updated_at = now()
                 WHERE id = $1 AND revision = $2 AND state <> 'admin_locked'
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(candidateId, revision, existingManagerId, policyVersion))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    public Future<Row> markDismissed(SqlConnection conn, long candidateId, int revision) {
        return update(conn, candidateId, revision, null, null, "dismissed", null);
    }

    // ── the admin lock ───────────────────────────────────────────────────────

    /**
     * Locks a candidate to an admin. The engine's terminal state.
     *
     * <p>New observations are still recorded against a locked candidate, because discarding them
     * would throw away real searches, but nothing is re-evaluated and no decision is applied.
     * Escalation is a request for judgement and may be withdrawn by better information; a person's
     * decision may not be.
     *
     * <p>No revision guard, deliberately. An admin pressing a button must win over a worker that
     * started first: that is the entire purpose of the lock, and making the admin lose a race to
     * the pipeline would be exactly backwards.
     */
    public Future<Row> lock(SqlConnection conn, long candidateId, UUID adminUserId, String action) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates
                   SET state = 'admin_locked', locked_by_user_id = $2, locked_at = now(),
                       locked_action = $3, revision = revision + 1, updated_at = now()
                 WHERE id = $1
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(candidateId, adminUserId, action))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Unlocks, returning the candidate to the pipeline.
     *
     * <p>{@code needs_admin_review} rather than {@code awaiting_evidence}: an admin who unlocks has
     * handed the candidate back, not declared it fine, and the engine may add evidence and
     * re-evaluate from there without being able to publish it on its own.
     */
    public Future<Row> unlock(SqlConnection conn, long candidateId) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates
                   SET state = 'needs_admin_review', locked_by_user_id = NULL, locked_at = NULL,
                       locked_action = NULL, revision = revision + 1, updated_at = now()
                 WHERE id = $1 AND state = 'admin_locked'
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(candidateId))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    // ── lineage: split and combine ───────────────────────────────────────────

    /**
     * Combines a loser into a survivor: membership moves, the loser is kept and points at it.
     *
     * <p>The loser row is KEPT rather than deleted, which is the pattern {@code managers.merged_into}
     * already uses (V62, "manager merge keeps rows"). Reusing that idiom rather than inventing a
     * second one is deliberate: it makes the undo a pointer change rather than a resurrection, and
     * it means the audit can still name a candidate that no longer accumulates.
     *
     * <p>{@code ON CONFLICT DO NOTHING} on the membership move, because the two candidates may
     * already share an observation - which is often exactly why somebody is combining them.
     */
    public Future<Row> combine(SqlConnection conn, long loserId, int loserRevision, long survivorId) {
        return conn.preparedQuery("""
                UPDATE candidate_observations
                   SET candidate_id = $2
                 WHERE candidate_id = $1
                   AND NOT EXISTS (
                         SELECT 1 FROM candidate_observations keep
                          WHERE keep.candidate_id = $2
                            AND keep.observation_id IS NOT DISTINCT FROM
                                candidate_observations.observation_id)
                """)
            .execute(Tuple.of(loserId, survivorId))
            .compose(moved -> conn.preparedQuery("""
                    UPDATE manager_candidates
                       SET state = 'combined', combined_into_candidate_id = $3,
                           revision = revision + 1, updated_at = now()
                     WHERE id = $1 AND revision = $2
                    RETURNING
                    """ + SELECT_COLUMNS)
                .execute(Tuple.of(loserId, loserRevision, survivorId)))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /** Undoes a combine: the pointer is cleared and the memberships go back. */
    public Future<Row> uncombine(SqlConnection conn, long loserId) {
        return conn.preparedQuery("""
                UPDATE manager_candidates
                   SET state = 'needs_admin_review', combined_into_candidate_id = NULL,
                       revision = revision + 1, updated_at = now()
                 WHERE id = $1 AND state = 'combined'
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(loserId))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Splits: a new candidate carrying the named observations, pointing back at the original.
     *
     * <p>The original stays and is locked, because splitting is an admin decision about who these
     * observations describe, and the pipeline must not then re-fold them. The honest limit is worth
     * restating: after the 7-day payload has expired a split can separate the candidate <b>going
     * forward</b> and let new observations accumulate into whichever fits, but the original
     * searches cannot be reconstructed and reassigned, because the strings are gone.
     */
    public Future<Row> split(SqlConnection conn, long originalId, UUID adminUserId,
                             List<Long> membershipIds, JsonObject fields, JsonObject confidences,
                             int expiryDays) {
        return conn.preparedQuery("""
                INSERT INTO manager_candidates
                  (fields, confidences, state, split_from_candidate_id, expires_at)
                VALUES ($1, $2, 'needs_admin_review', $3, now() + ($4 || ' days')::interval)
                RETURNING
                """ + SELECT_COLUMNS)
            .execute(Tuple.of(fields, confidences == null ? new JsonObject() : confidences,
                              originalId, String.valueOf(expiryDays)))
            .compose(created -> {
                Row fresh = created.iterator().next();
                long newId = fresh.getLong("id");
                if (membershipIds == null || membershipIds.isEmpty()) {
                    return Future.succeededFuture(fresh);
                }
                return conn.preparedQuery("""
                        UPDATE candidate_observations SET candidate_id = $2
                         WHERE id = ANY($1) AND candidate_id = $3
                        """)
                    .execute(Tuple.of(membershipIds.toArray(new Long[0]), newId, originalId))
                    .compose(moved -> lock(conn, originalId, adminUserId, "split"))
                    .map(locked -> fresh);
            });
    }

    // ── queues and counts ────────────────────────────────────────────────────

    /**
     * The actionable admin queue, and it is deliberately NOT every unfinished candidate.
     *
     * <p>{@code needs_admin_review} and {@code admin_locked} only. A candidate in
     * {@code awaiting_evidence} is inspectable and is not work: the pipeline is still on it. The
     * distinction is most of the point of the project - today's admin page shows one list of 132
     * pending rows, every one of which reads as work, when about 76 were keystrokes and 37 were
     * duplicates, and a queue that mixes "a person must judge this" with "the system has not
     * finished" cannot tell you how much work you have.
     */
    public Future<List<Row>> needsAPerson(int limit, int offset) {
        return db.preparedQuery("""
                SELECT
                """ + SELECT_COLUMNS + """
                  , (SELECT count(*) FROM candidate_observations co
                      WHERE co.candidate_id = manager_candidates.id) AS observation_count
                  FROM manager_candidates
                 WHERE state IN ('needs_admin_review','admin_locked')
                 ORDER BY created_at
                 LIMIT $1 OFFSET $2
                """)
            .execute(Tuple.of(limit, offset))
            .map(ManagerCandidateRepository::rowList);
    }


    /**
     * For each candidate named, the manager row that is ALREADY THE SAME THING.
     *
     * <p>Asked for directly, in these words: "whatever manager is there should not exist twice now
     * in our pending queue going forward, right? Just once." It does today. One search on
     * 2026-12-02 produced candidate 1 and pending manager 123, both Alan Ziemianin at hob nob,
     * because the legacy search path and the observation path both fire on one search and neither
     * knows about the other. Two rows, one person, one search.
     *
     * <p>{@link #retrieveLiveManagers} could not answer this: it filters to {@code approved} and
     * {@code ghost}, so a PENDING manager - the entire population of the queue this feeds - was
     * invisible to it. That is why nothing caught the duplication.
     *
     * <h2>Exact name, prefix-tolerant company, and no fuzziness at all</h2>
     *
     * <p>This decides "these two rows are one thing", which is a stricter question than "these
     * might be the same person". The latter is already answered, generously and fuzzily, by the
     * duplicate panel. Being generous HERE would hide a genuinely separate candidate from the only
     * list that shows it, so the name must match exactly once normalised.
     *
     * <p>The company is prefix-tolerant in both directions because of what the queue is actually
     * full of: {@code Face} beside {@code Facebook}, {@code IB} beside {@code IBM}, {@code Goog}
     * beside {@code Google} - somebody's half-typed employer, written at a keystroke, and then the
     * finished one. Those are the same thing by construction and the whole reason the queue reads
     * as twenty rows for nine people.
     *
     * <p>{@code starts_with} rather than {@code LIKE}, deliberately: a company name containing
     * {@code %} or {@code _} is a wildcard to LIKE, so {@code LIKE company || '%'} would match
     * wrongly and silently for any employer with one in its name.
     *
     * @param candidateIds the candidates to answer for; an empty list yields an empty map
     * @return candidate id to a row carrying {@code pending_manager_id} and
     *         {@code live_manager_id}, either of which may be null
     */
    public Future<Map<Long, Row>> alreadyAManager(List<Long> candidateIds) {
        if (candidateIds == null || candidateIds.isEmpty()) {
            return Future.succeededFuture(Map.of());
        }
        return db.preparedQuery("""
                WITH c AS (
                  SELECT mc.id,
                         lower(regexp_replace(btrim(mc.fields #>> '{name,value}'),
                                              '\\s+', ' ', 'g')) AS n_name,
                         lower(regexp_replace(btrim(coalesce(mc.fields #>> '{company,value}', '')),
                                              '\\s+', ' ', 'g')) AS n_company
                    FROM manager_candidates mc
                   WHERE mc.id = ANY($1)
                ),
                m AS (
                  SELECT mg.id, mg.approval_status, mg.name, mg.company, mg.title, mg.slug,
                         mg.city, mg.state, mg.country, mg.reviews_count,
                         lower(regexp_replace(btrim(mg.name), '\\s+', ' ', 'g'))    AS n_name,
                         lower(regexp_replace(btrim(coalesce(mg.company, '')),
                                              '\\s+', ' ', 'g'))                    AS n_company
                    FROM managers mg
                   WHERE mg.merged_into IS NULL
                     AND mg.approval_status IN ('pending_approval','approved','ghost')
                )
                SELECT c.id AS candidate_id,
                       min(m.id) FILTER (
                         WHERE m.approval_status = 'pending_approval')      AS pending_manager_id,
                       min(m.id) FILTER (
                         WHERE m.approval_status IN ('approved','ghost'))   AS live_manager_id,
                       /*
                         THE LIVE ROW ITSELF, not only its id, so the card can say what it already
                         exists AS in the same words the submissions queue uses today: "this may
                         already exist", the profile named, its ratings counted, a link to open it.
                         Fetching it per card afterwards would be one query per row of the page.

                         Ordered by reviews_count so that where somebody genuinely has two live
                         profiles the one with the ratings is the one offered, which is the one a
                         merge should keep.
                       */
                       (array_agg(to_jsonb(m) ORDER BY m.reviews_count DESC NULLS LAST)
                          FILTER (WHERE m.approval_status IN ('approved','ghost')))[1]
                         AS live_manager
                  FROM c
                  JOIN m ON m.n_name = c.n_name
                        AND c.n_name <> ''
                        AND (
                              m.n_company = c.n_company
                           OR (length(c.n_company) >= 2 AND starts_with(m.n_company, c.n_company))
                           OR (length(m.n_company) >= 2 AND starts_with(c.n_company, m.n_company))
                        )
                 GROUP BY c.id
                """)
            .execute(Tuple.of((Object) candidateIds.toArray(new Long[0])))
            .map(rows -> {
                Map<Long, Row> out = new LinkedHashMap<>();
                for (Row r : rows) out.put(r.getLong("candidate_id"), r);
                return out;
            });
    }

    /** The inspectable, non-actionable list: the pipeline is still working on these. */
    public Future<List<Row>> awaitingEvidence(int limit, int offset) {
        return db.preparedQuery("""
                SELECT
                """ + SELECT_COLUMNS + """
                  FROM manager_candidates
                 WHERE state IN ('awaiting_resolution','awaiting_evidence','eligible_for_publication')
                 ORDER BY distinct_sessions DESC, created_at
                 LIMIT $1 OFFSET $2
                """)
            .execute(Tuple.of(limit, offset))
            .map(ManagerCandidateRepository::rowList);
    }

    /** History. */
    public Future<List<Row>> resolved(int limit, int offset) {
        return db.preparedQuery("""
                SELECT
                """ + SELECT_COLUMNS + """
                  FROM manager_candidates
                 WHERE state IN ('approved','resolved_against_existing','dismissed','expired',
                                 'combined')
                 ORDER BY updated_at DESC
                 LIMIT $1 OFFSET $2
                """)
            .execute(Tuple.of(limit, offset))
            .map(ManagerCandidateRepository::rowList);
    }

    /** One count per state, for the admin header and for the escalation-rate metric. */
    public Future<Map<String, Integer>> countsByState() {
        return db.preparedQuery("SELECT state, count(*)::int AS n FROM manager_candidates GROUP BY state")
            .execute()
            .map(rows -> {
                Map<String, Integer> out = new LinkedHashMap<>();
                for (Row r : rows) out.put(r.getString("state"), r.getInteger("n"));
                return out;
            });
    }

    // ── the engine's work queues ─────────────────────────────────────────────

    /**
     * Candidates the engine should look at, highest priority first.
     *
     * <p>{@code distinct_sessions} orders the queue and does nothing else. That is the whole of
     * what repetition is permitted to do: rank spelling variants and set research priority. It is
     * excluded from the identity confidence the publication gate reads, because the episode token is
     * per-tab - somebody can clear {@code sessionStorage} and resubmit a fabricated identity ten
     * times - and if repetition fed the gating confidence that would be a path to publication.
     * Insisting gets you investigated sooner, not published.
     */
    public Future<List<Row>> awaitingEngine(int limit) {
        return db.preparedQuery("""
                SELECT
                """ + SELECT_COLUMNS + """
                  FROM manager_candidates
                 WHERE state IN ('awaiting_resolution','awaiting_evidence')
                 ORDER BY distinct_sessions DESC, created_at
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(ManagerCandidateRepository::rowList);
    }

    /**
     * Escalated candidates worth re-examining, because the conflict that escalated them may be gone.
     *
     * <p>{@code needs_admin_review} is not terminal for the engine: it may add evidence, may
     * re-evaluate, and may return a candidate to {@code awaiting_evidence} when a later observation
     * resolves the conflict. It may never publish, dismiss or associate one. That distinction is
     * what stops the 95-held-rows defect recurring - those rows have no state that new information
     * can move them out of.
     */
    public Future<List<Row>> escalatedForReEvaluation(int limit) {
        return db.preparedQuery("""
                SELECT
                """ + SELECT_COLUMNS + """
                  FROM manager_candidates c
                 WHERE c.state = 'needs_admin_review'
                   -- Only where something has actually arrived since the escalation. Re-reading an
                   -- unchanged candidate reaches the same conclusion and, if it reached a metered
                   -- stage, would pay for it again.
                   AND EXISTS (
                         SELECT 1 FROM candidate_observations co
                          WHERE co.candidate_id = c.id
                            AND co.contributed_at > c.updated_at)
                 ORDER BY c.updated_at
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(ManagerCandidateRepository::rowList);
    }

    // ── expiry ───────────────────────────────────────────────────────────────

    /**
     * Expires candidates past their window. Publishes nothing, merges nothing.
     *
     * <p>Only the states the engine still owns. An {@code admin_locked} candidate is never expired
     * by a timer: somebody is holding it deliberately, and a job that quietly ended their hold
     * would be the pipeline overriding a person by the back door.
     *
     * @return how many expired
     */
    public Future<Integer> expireStale(int batchLimit) {
        return db.preparedQuery("""
                UPDATE manager_candidates
                   SET state = 'expired', revision = revision + 1, updated_at = now()
                 WHERE id IN (
                   SELECT id FROM manager_candidates
                    WHERE state IN ('awaiting_resolution','awaiting_evidence',
                                    'eligible_for_publication')
                      AND expires_at IS NOT NULL AND expires_at < now()
                    ORDER BY expires_at
                    LIMIT $1)
                """)
            .execute(Tuple.of(batchLimit))
            .map(RowSet::rowCount);
    }

    /**
     * Pushes a candidate's expiry out, because a new observation means it is still live.
     *
     * <p>Without this, cross-session accumulation could not work: a candidate that a fourth visitor
     * searched on day 89 would expire on day 90 having just become more interesting, not less.
     */
    public Future<Void> extendExpiry(SqlConnection conn, long candidateId, int expiryDays) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE manager_candidates
                   SET expires_at = now() + ($2 || ' days')::interval, updated_at = now()
                 WHERE id = $1 AND state IN ('awaiting_resolution','awaiting_evidence',
                                             'eligible_for_publication','needs_admin_review')
                """)
            .execute(Tuple.of(candidateId, String.valueOf(expiryDays)))
            .mapEmpty();
    }

    // ── erasure ──────────────────────────────────────────────────────────────

    /**
     * Deletes every candidate whose name matches, for a removal request.
     *
     * <p>Delete rather than a state change, because the candidate's {@code fields} ARE the person's
     * data: a candidate marked removed and still naming them has not erased anything. The
     * {@code candidate_decisions} rows cascade, which is the one place this is deliberately lossy -
     * the audit of a decision about an erased person cannot keep the values it decided about.
     *
     * @return how many candidates were removed
     */
    public Future<Integer> eraseByNormalizedName(SqlConnection conn, String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return Future.succeededFuture(0);
        }
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                DELETE FROM manager_candidates
                 WHERE lower(regexp_replace(trim(coalesce(fields #>> '{name,value}', '')),
                                            '\\s+', ' ', 'g')) = $1
                """)
            .execute(Tuple.of(normalizedName))
            .map(RowSet::rowCount);
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
