package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.UUID;

/**
 * The approved-alias store (V138): what a spelling means, who decided, and what it changed.
 *
 * <h2>Where the rule actually lives</h2>
 *
 * <p>Not here. {@code house_job_title} applies an approved alias on every write, by trigger, so
 * both backends house titles identically without either of them shipping this class. What this
 * repository owns is the LIFECYCLE around that: finding what is unresolved, caching a
 * recommendation, recording a decision, applying it to the rows already stored, and undoing it.
 *
 * <h2>The two rules that shape nearly every method below</h2>
 *
 * <ul>
 *   <li><b>A decision is never overwritten by an automated pass.</b> {@code source = 'manual'}
 *       and any {@code state} other than {@code proposed} are out of reach of the resolver.</li>
 *   <li><b>Nothing is reverted that cannot be attributed.</b> Provenance is either an application
 *       row or {@code title_alias_key}; a row matching neither is listed for a person and left
 *       exactly as it is.</li>
 * </ul>
 */
public class JobTitleAliasRepository {

    /** Rows that may be rewritten in one application. A preview over more than this is refused. */
    public static final int MAX_APPLY_ROWS = 5_000;

    private final Pool db;

    public JobTitleAliasRepository(Pool db) {
        this.db = db;
    }

    // ── what still needs an answer ───────────────────────────────────────────

    /**
     * Distinct normalised titles the product cannot resolve, commonest first.
     *
     * <p>DISTINCT TITLES, not manager rows. Four hundred managers sharing one misspelling are one
     * question, and resolving them row by row would pay for the same answer four hundred times.
     *
     * <p>Excluded: anything the catalogue holds, anything with an alias row in any state, and
     * anything containing an acronym with more than one reading in the catalogue. That last
     * exclusion is read from {@code job_titles.acronym} rather than hard-coded, exactly as
     * {@code expand_title_acronyms} reads it, so giving an acronym a second reading retires it
     * from AI resolution automatically. PM, AVP, GM and CPO are already in that state.
     */
    public Future<RowSet<Row>> findUnresolvedTitles(int limit) {
        return db.preparedQuery("""
                WITH ambiguous AS (
                    SELECT upper(btrim(jt.acronym)) AS acronym
                      FROM job_titles jt
                     WHERE jt.acronym IS NOT NULL AND btrim(jt.acronym) <> ''
                     GROUP BY upper(btrim(jt.acronym))
                    HAVING count(DISTINCT jt.title) > 1
                ),
                used AS (
                    SELECT m.title_normalized                  AS title_normalized,
                           MODE() WITHIN GROUP (ORDER BY m.title) AS display_title,
                           count(*)::BIGINT                    AS usage_count
                      FROM managers m
                     WHERE m.title_normalized IS NOT NULL
                       AND m.approval_status IN ('approved','ghost')
                       AND (m.external_id IS NULL OR m.external_id NOT LIKE 'seed_%')
                     GROUP BY m.title_normalized
                )
                SELECT u.title_normalized, u.display_title, u.usage_count
                  FROM used u
                 WHERE NOT EXISTS (SELECT 1 FROM job_titles jt
                                    WHERE jt.match_key = u.title_normalized)
                   AND NOT EXISTS (SELECT 1 FROM job_title_aliases a
                                    WHERE a.title_normalized = u.title_normalized)
                   AND NOT EXISTS (SELECT 1 FROM ambiguous x
                                    WHERE u.display_title ~* ('\\m' || x.acronym || '\\M'))
                 ORDER BY u.usage_count DESC, u.title_normalized
                 LIMIT $1
                """)
            .execute(Tuple.of(limit));
    }

    /**
     * Proposals due another look, for an explicit refresh.
     *
     * <p>Caching must not mean a title can never be reconsidered. A better prompt bumps
     * {@code prompt_version}; a catalogue that has since gained a relevant title, or an acronym
     * that has since become unambiguous, is reached by the time bound. DECISIONS ARE NEVER
     * RETURNED: approved, rejected and retired are a person's and stay that way.
     */
    public Future<RowSet<Row>> findProposalsToRefresh(int belowPromptVersion, int limit) {
        return db.preparedQuery("""
                SELECT a.title_normalized, a.prompt_version, a.resolved_at
                  FROM job_title_aliases a
                 WHERE a.state = 'proposed'
                   AND a.source = 'ai'
                   AND a.prompt_version < $1
                 ORDER BY a.created_at
                 LIMIT $2
                """)
            .execute(Tuple.of(belowPromptVersion, limit));
    }

    /**
     * How a title reads and how many profiles carry it, for a key already known to need an answer.
     *
     * <p>{@link #findProposalsToRefresh} returns keys, because a decision is keyed on the normal
     * form. The question put to the model needs the TEXT, since a misspelling is only visible in
     * the spelling: "enginneer" and "engineer" normalise apart but the key alone does not say
     * which of them a person actually typed.
     */
    public Future<Row> titleUsage(String titleNormalized) {
        return db.preparedQuery("""
                SELECT MODE() WITHIN GROUP (ORDER BY m.title) AS display_title,
                       count(*)::BIGINT                       AS usage_count
                  FROM managers m
                 WHERE m.title_normalized = $1
                   AND m.approval_status IN ('approved','ghost')
                   AND (m.external_id IS NULL OR m.external_id NOT LIKE 'seed_%')
                """)
            .execute(Tuple.of(titleNormalized))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null);
    }

    /**
     * The catalogue titles nearest one unresolved title, as the candidates for an answer.
     *
     * <p><b>The catalogue only.</b> {@code job_title_aliases.canonical_id} is a foreign key into
     * {@code job_titles}, so an {@code existing} recommendation can only ever name a curated
     * title; offering a popular-but-uncurated spelling would invite an answer the store cannot
     * hold. A spelling many profiles use and the catalogue does not is itself an unresolved title
     * with its own row in this table, and it gets its own question.
     *
     * <p>Retrieval, not judgement. The score decides what is worth asking about and nothing else:
     * the production sweep of 2026-12-16 scored "Chief Executive" against "Executive Chef" at
     * 0.72, so a threshold is a filter on the shortlist and never an answer.
     */
    public Future<RowSet<Row>> findResolutionCandidates(String titleNormalized,
                                                        double minScore, int limit) {
        return db.preparedQuery("""
                SELECT jt.id,
                       jt.title,
                       similarity(jt.match_key, $1) AS score,
                       COALESCE((SELECT count(*) FROM managers m
                                  WHERE m.title_normalized = jt.match_key
                                    AND m.approval_status IN ('approved','ghost')
                                    AND (m.external_id IS NULL
                                         OR m.external_id NOT LIKE 'seed_%')), 0)::BIGINT
                           AS usage_count
                  FROM job_titles jt
                 WHERE jt.match_key IS NOT NULL
                   AND jt.match_key <> $1
                   AND similarity(jt.match_key, $1) >= $2
                 ORDER BY similarity(jt.match_key, $1) DESC, jt.title
                 LIMIT $3
                """)
            .execute(Tuple.of(titleNormalized, minScore, limit));
    }

    // ── the cached recommendation ───────────────────────────────────────────

    /**
     * Writes or replaces a proposal.
     *
     * <p>{@code ON CONFLICT ... WHERE state = 'proposed'} is the manual-precedence rule as a write
     * condition rather than a convention somebody has to remember: a refresh can replace a
     * proposal and can never touch a decision, and the database is what enforces it.
     */
    public Future<Boolean> saveProposal(String titleNormalized, Long canonicalId,
                                        String proposedTitle, String recommendation,
                                        String model, int promptVersion,
                                        String rationale, JsonObject candidates) {
        return db.preparedQuery("""
                INSERT INTO job_title_aliases
                    (title_normalized, canonical_id, proposed_title, recommendation, state,
                     source, model, prompt_version, rationale, candidates, resolved_at)
                VALUES ($1, $2, $3, $4, 'proposed', 'ai', $5, $6, $7, $8, now())
                ON CONFLICT (title_normalized) DO UPDATE
                   SET canonical_id   = EXCLUDED.canonical_id,
                       proposed_title = EXCLUDED.proposed_title,
                       recommendation = EXCLUDED.recommendation,
                       model          = EXCLUDED.model,
                       prompt_version = EXCLUDED.prompt_version,
                       rationale      = EXCLUDED.rationale,
                       candidates     = EXCLUDED.candidates,
                       resolved_at    = now()
                 WHERE job_title_aliases.state = 'proposed'
                RETURNING title_normalized
                """)
            /*
              THE JsonObject ITSELF, not its text.

              This bound `candidates.encode()` against `$8::jsonb` and the column came back as a
              JSON *string* rather than an object: the driver sent the Java String as a JSON scalar,
              the cast had nothing left to do, and every reader then got "{\"offered\":[...]}"
              where it expected a document. The admin panel reads candidates.offered, so the list of
              titles that were considered would simply have been missing - and no mocked-response
              test could have seen it, because only a real round trip stores and reads the value.
            */
            .execute(Tuple.of(titleNormalized, canonicalId, proposedTitle, recommendation)
                .addValue(model).addValue(promptVersion).addValue(rationale)
                .addValue(candidates))
            .map(rs -> rs.iterator().hasNext());
    }

    /** One alias with its catalogue target, or null. */
    public Future<Row> byKey(String titleNormalized) {
        return db.preparedQuery("""
                SELECT a.*, jt.title AS canonical_title
                  FROM job_title_aliases a
                  LEFT JOIN job_titles jt ON jt.id = a.canonical_id
                 WHERE a.title_normalized = $1
                """)
            .execute(Tuple.of(titleNormalized))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null);
    }

    public Future<RowSet<Row>> list(String state, int limit, int offset) {
        return db.preparedQuery("""
                SELECT a.*, jt.title AS canonical_title
                  FROM job_title_aliases a
                  LEFT JOIN job_titles jt ON jt.id = a.canonical_id
                 WHERE ($1::TEXT IS NULL OR a.state = $1)
                 ORDER BY a.created_at DESC
                 LIMIT $2 OFFSET $3
                """)
            .execute(Tuple.of(state, limit, offset));
    }

    // ── the decision ────────────────────────────────────────────────────────

    /**
     * Records an admin decision, turning a proposal into something the database will act on.
     *
     * <p>{@code source} becomes {@code manual} whatever it was, which is what puts the row out of
     * reach of every later automated pass.
     */
    public Future<Row> decide(SqlClient client, String titleNormalized, String state,
                              Long canonicalId, UUID adminId) {
        return client.preparedQuery("""
                UPDATE job_title_aliases
                   SET state        = $2,
                       canonical_id = COALESCE($3, canonical_id),
                       source       = 'manual',
                       decided_by   = $4,
                       decided_at   = now()
                 WHERE title_normalized = $1
                RETURNING *
                """)
            .execute(Tuple.of(titleNormalized, state, canonicalId, adminId))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null);
    }

    /**
     * Adds an approved NEW title to the catalogue in house spelling and returns its id.
     *
     * <p>Housed first. {@code house_job_title} is what every write goes through, so a catalogue
     * entry that is not already in house form would be rewritten the moment anybody typed it and
     * the catalogue would disagree with the rows pointing at it. Running the proposal through the
     * same function makes the entry its own fixed point.
     *
     * <p>Idempotent on both keys, for the same reason {@code promoteTitle} is: {@code title} is
     * unique and {@code match_key} is not, and two catalogue rows sharing a key make
     * {@code house_job_title} skip the catalogue block entirely - it only acts where exactly one
     * row matches. An existing row with that key is returned rather than duplicated.
     *
     * @return the catalogue id, existing or newly created
     */
    public Future<Long> promoteHoused(SqlClient client, String proposedTitle) {
        return client.preparedQuery("""
                WITH housed AS (SELECT house_job_title($1) AS title),
                keyed AS (SELECT title, normalize_role_title(title) AS match_key FROM housed),
                inserted AS (
                    INSERT INTO job_titles (title, match_key, source)
                    SELECT k.title, k.match_key, 'promoted'
                      FROM keyed k
                     WHERE k.match_key IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM job_titles jt
                                        WHERE jt.match_key = k.match_key)
                    ON CONFLICT (title) DO NOTHING
                    RETURNING id
                )
                SELECT id FROM inserted
                 UNION ALL
                SELECT jt.id FROM job_titles jt JOIN keyed k ON jt.match_key = k.match_key
                 LIMIT 1
                """)
            .execute(Tuple.of(proposedTitle))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next().getLong("id") : null);
    }

    /** Runs a decision and its catalogue work in one transaction. */
    public <T> Future<T> inTransaction(java.util.function.Function<SqlConnection,
                                                                   Future<T>> work) {
        return db.withTransaction(work::apply);
    }

    // ── preview ─────────────────────────────────────────────────────────────

    /**
     * What applying this alias would change, and a fingerprint of exactly which rows.
     *
     * <p><b>A COUNT IS NOT ENOUGH.</b> One row leaving the set while another joins it keeps the
     * total identical, so a count cannot detect that the set moved. The digest is over every
     * affected row's identity AND its current title, so an edit to one of them invalidates the
     * preview even when the membership has not changed at all.
     */
    public Future<Row> preview(String titleNormalized) {
        return db.preparedQuery("""
                WITH affected AS (
                    SELECT 'manager'          AS source, m.id::TEXT AS row_id, m.title AS title
                      FROM managers m
                     WHERE m.title_normalized = $1
                    UNION ALL
                    SELECT 'interview_review', ir.id::TEXT, ir.role_category
                      FROM interview_reviews ir
                     WHERE normalize_role_title(ir.role_category) = $1
                       AND ir.deleted_at IS NULL
                )
                SELECT count(*)::BIGINT AS affected_rows,
                       count(*) FILTER (WHERE source = 'manager')::BIGINT          AS managers,
                       count(*) FILTER (WHERE source = 'interview_review')::BIGINT AS interviews,
                       md5(COALESCE(string_agg(source || ':' || row_id || ':' || title,
                                               '|' ORDER BY source, row_id), '')) AS fingerprint
                  FROM affected
                """)
            .execute(Tuple.of(titleNormalized))
            .map(rs -> rs.iterator().next());
    }

    /** A sample of the affected rows, so a person sees what 400 means before approving it. */
    public Future<RowSet<Row>> previewSample(String titleNormalized, int limit) {
        return db.preparedQuery("""
                SELECT m.id::TEXT AS row_id, m.name, m.company, m.title, m.approval_status
                  FROM managers m
                 WHERE m.title_normalized = $1
                 ORDER BY m.reviews_count DESC NULLS LAST, m.id
                 LIMIT $2
                """)
            .execute(Tuple.of(titleNormalized, limit));
    }

    /**
     * Whether a MANUAL classification would move with the title, and what it says.
     *
     * <p>Surfaced in the preview rather than only done, because a disagreement between the two
     * keys is a judgement call. Where both are classified the carry does nothing and the admin is
     * the one who sees that they differ.
     */
    public Future<Row> classificationMove(String fromKey, String toKey) {
        return db.preparedQuery("""
                SELECT f.role_family AS from_family, f.seniority AS from_seniority,
                       f.source      AS from_source,
                       t.role_family AS to_family,   t.seniority AS to_seniority,
                       t.source      AS to_source
                  FROM (SELECT $1::TEXT AS k) q
                  LEFT JOIN role_aliases f ON f.title_normalized = $1
                  LEFT JOIN role_aliases t ON t.title_normalized = $2
                """)
            .execute(Tuple.of(fromKey, toKey))
            .map(rs -> rs.iterator().next());
    }

    // ── apply ───────────────────────────────────────────────────────────────

    /**
     * Applies an approved alias to every row already stored, in ONE transaction.
     *
     * <p>The fingerprint is re-computed inside the transaction and compared to the one the preview
     * handed out. A mismatch aborts before anything is written, because the admin approved a set
     * of rows and this is no longer that set.
     *
     * <p>The rewrite and its audit rows are the same transaction by construction: a partial
     * application with no record of half of it is the one outcome that could not be undone.
     *
     * @return rows written, or -1 when the fingerprint no longer matches
     */
    public Future<Integer> apply(String titleNormalized, String canonicalTitle,
                                 String expectedFingerprint, UUID adminId) {
        return db.withTransaction(tx -> tx.preparedQuery("""
                WITH affected AS (
                    SELECT 'manager' AS source, m.id::TEXT AS row_id, m.title AS title
                      FROM managers m WHERE m.title_normalized = $1
                    UNION ALL
                    SELECT 'interview_review', ir.id::TEXT, ir.role_category
                      FROM interview_reviews ir
                     WHERE normalize_role_title(ir.role_category) = $1 AND ir.deleted_at IS NULL
                )
                SELECT count(*)::BIGINT AS n,
                       md5(COALESCE(string_agg(source || ':' || row_id || ':' || title,
                                               '|' ORDER BY source, row_id), '')) AS fingerprint
                  FROM affected
                """)
            .execute(Tuple.of(titleNormalized))
            .compose(rs -> {
                Row now = rs.iterator().next();
                if (!now.getString("fingerprint").equals(expectedFingerprint)) {
                    /* Not an error the client can retry blindly: the set changed, so re-preview. */
                    return Future.succeededFuture(-1);
                }
                if (now.getLong("n") > MAX_APPLY_ROWS) {
                    return Future.failedFuture(
                        "refusing to rewrite " + now.getLong("n") + " rows in one application");
                }
                return recordThenRewrite(tx, titleNormalized, canonicalTitle, adminId);
            }));
    }

    private Future<Integer> recordThenRewrite(SqlConnection tx, String key,
                                              String canonicalTitle, UUID adminId) {
        return tx.preparedQuery("""
                INSERT INTO job_title_alias_applications
                    (title_normalized, source, row_id, old_title, new_title, applied_by)
                SELECT $1, 'manager', m.id::TEXT, m.title, $2, $3
                  FROM managers m WHERE m.title_normalized = $1
                """)
            .execute(Tuple.of(key, canonicalTitle, adminId))
            .compose(a -> tx.preparedQuery("""
                INSERT INTO job_title_alias_applications
                    (title_normalized, source, row_id, old_title, new_title, applied_by)
                SELECT $1, 'interview_review', ir.id::TEXT, ir.role_category, $2, $3
                  FROM interview_reviews ir
                 WHERE normalize_role_title(ir.role_category) = $1 AND ir.deleted_at IS NULL
                """).execute(Tuple.of(key, canonicalTitle, adminId)))
            /*
              The rewrite itself. managers.title_normalized follows by trigger and the housing
              trigger passes the canonical title through unchanged, because it IS the catalogue's
              text.
            */
            .compose(b -> tx.preparedQuery(
                    "UPDATE managers SET title = $2, updated_at = now() WHERE title_normalized = $1")
                .execute(Tuple.of(key, canonicalTitle)))
            .compose(c -> tx.preparedQuery("""
                    UPDATE interview_reviews SET role_category = $2
                     WHERE normalize_role_title(role_category) = $1 AND deleted_at IS NULL
                    """).execute(Tuple.of(key, canonicalTitle))
                .map(d -> c.rowCount() + d.rowCount()))
            /* A hand-made classification moves with the title, or the canonical key keeps its own. */
            .compose(n -> tx.preparedQuery(
                    "SELECT carry_manual_role_classification($1, normalize_role_title($2)) AS moved")
                .execute(Tuple.of(key, canonicalTitle))
                .compose(rs -> {
                    boolean moved = Boolean.TRUE.equals(rs.iterator().next().getBoolean("moved"));
                    return tx.preparedQuery(
                            "UPDATE job_title_aliases SET classification_carried = $2 "
                          + "WHERE title_normalized = $1")
                        .execute(Tuple.of(key, moved))
                        .map(ignored -> n);
                }));
    }

    // ── reversal ────────────────────────────────────────────────────────────

    /**
     * Retires the alias and puts back every title it can prove it changed, in one transaction.
     *
     * <p><b>THE ORDER IS LOAD-BEARING.</b> Retire first. With the alias still approved,
     * {@code house_job_title} re-applies it to the old title on the way back in and the reversal
     * silently does nothing. Both statements are in this transaction so the trigger sees the
     * retirement.
     *
     * <p>Two populations, each with real provenance:
     *
     * <ul>
     *   <li>rows a bulk application rewrote, matched on the application row AND on the title still
     *       being what that application wrote. A row whose title has moved on since is stamped
     *       {@code superseded_at} and left alone, so a later verified promotion survives;</li>
     *   <li>rows housed on write after the alias was approved, matched on
     *       {@code title_alias_key}, which the trigger sets only when the alias actually fired.</li>
     * </ul>
     *
     * <p>A row matching neither is NOT touched. It is counted and reported for manual review,
     * because an incorrect automatic reversal is worse than a row somebody has to look at.
     */
    public Future<JsonObject> retireAndRevert(String key, String canonicalTitle, UUID adminId) {
        JsonObject out = new JsonObject();
        return db.withTransaction(tx ->
            /* 1. RETIRE FIRST. See the note above: the trigger must see this before step 3. */
            tx.preparedQuery(RETIRE).execute(Tuple.of(key, adminId))
              .compose(retired -> retired.iterator().hasNext()
                  ? tx.preparedQuery(SUPERSEDE).execute(Tuple.of(key))
                  : Future.failedFuture("no approved alias for " + key))
              /* 2. Anything a later change moved on from: recorded, never rewritten. */
              .compose(superseded -> {
                  out.put("superseded", superseded.rowCount());
                  return tx.preparedQuery(REVERT_APPLIED).execute(Tuple.of(key));
              })
              /* 3. The rows a bulk application rewrote and that still hold what it wrote. */
              .compose(reverted -> {
                  out.put("reverted", reverted.rowCount());
                  return tx.preparedQuery(STAMP_REVERTED).execute(Tuple.of(key));
              })
              /* 4. The rows the alias housed on write. No application row exists for these. */
              .compose(stamped -> tx.preparedQuery(REVERT_HOUSED)
                  .execute(Tuple.of(key, canonicalTitle)))
              /* 5. And what cannot be attributed, counted for a person rather than guessed at. */
              .compose(housed -> {
                  out.put("housedReverted", housed.rowCount());
                  return tx.preparedQuery(COUNT_UNATTRIBUTED).execute(Tuple.of(key, canonicalTitle));
              })
              .map(rs -> out.put("needsReview", rs.iterator().next().getLong("n"))));
    }

    private static final String RETIRE = """
            UPDATE job_title_aliases
               SET state = 'retired', source = 'manual', decided_by = $2, decided_at = now()
             WHERE title_normalized = $1 AND state = 'approved'
            RETURNING title_normalized
            """;

    private static final String SUPERSEDE = """
            UPDATE job_title_alias_applications a
               SET superseded_at = now()
              FROM managers m
             WHERE a.title_normalized = $1
               AND a.source = 'manager'
               AND a.reverted_at IS NULL
               AND a.superseded_at IS NULL
               AND m.id = a.row_id::BIGINT
               AND m.title <> a.new_title
            """;

    private static final String REVERT_APPLIED = """
            UPDATE managers m
               SET title = a.old_title, updated_at = now()
              FROM job_title_alias_applications a
             WHERE a.title_normalized = $1
               AND a.source = 'manager'
               AND a.reverted_at IS NULL
               AND a.superseded_at IS NULL
               AND m.id = a.row_id::BIGINT
               AND m.title = a.new_title
            """;

    /* reverted_to is read back AFTER the trigger ran, so an imperfect restore says so. */
    private static final String STAMP_REVERTED = """
            UPDATE job_title_alias_applications a
               SET reverted_at = now(), reverted_to = m.title
              FROM managers m
             WHERE a.title_normalized = $1
               AND a.source = 'manager'
               AND a.reverted_at IS NULL
               AND a.superseded_at IS NULL
               AND m.id = a.row_id::BIGINT
               AND m.title = a.old_title
            """;

    private static final String REVERT_HOUSED = """
            UPDATE managers m
               SET title = m.title_submitted, updated_at = now()
             WHERE m.title_alias_key = $1
               AND m.title = $2
               AND m.title_submitted IS NOT NULL
            """;

    private static final String COUNT_UNATTRIBUTED = """
            SELECT count(*)::BIGINT AS n
              FROM managers m
             WHERE m.title = $2
               AND m.title_alias_key IS NULL
               AND m.title_submitted IS NOT NULL
               AND normalize_role_title(m.title_submitted) = $1
               AND NOT EXISTS (SELECT 1 FROM job_title_alias_applications a
                                WHERE a.title_normalized = $1
                                  AND a.source = 'manager'
                                  AND a.row_id = m.id::TEXT)
            """;

    /** Everything one alias has ever changed, for the audit screen. */
    public Future<RowSet<Row>> applications(String key, int limit, int offset) {
        return db.preparedQuery("""
                SELECT a.*, CASE WHEN a.reverted_at IS NOT NULL THEN 'reverted'
                                 WHEN a.superseded_at IS NOT NULL THEN 'superseded'
                                 ELSE 'applied' END AS outcome
                  FROM job_title_alias_applications a
                 WHERE a.title_normalized = $1
                 ORDER BY a.applied_at DESC, a.id DESC
                 LIMIT $2 OFFSET $3
                """)
            .execute(Tuple.of(key, limit, offset));
    }

    /** Candidate catalogue ids by title, so a decision can name one without a second round trip. */
    public Future<Long> catalogueIdOf(String title) {
        return db.preparedQuery("SELECT id FROM job_titles WHERE title = $1")
            .execute(Tuple.of(title))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next().getLong("id") : null);
    }
}
