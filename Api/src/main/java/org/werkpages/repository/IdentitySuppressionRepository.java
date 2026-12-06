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
 * The identities the discovery pipeline must never reconstruct.
 *
 * <h2>The recreation risk, which is novel to this design</h2>
 *
 * <p>A pipeline that rebuilds people out of searches can rebuild a profile somebody asked to have
 * removed, from searches made <em>after</em> the removal. No amount of filtering at publication
 * fixes that, because the candidate is itself a record of the person: it would sit in the admin
 * queue, with their name on it, having been assembled after they asked to be forgotten.
 *
 * <p>So this list is consulted at <b>retrieval</b>. A suppressed identity never becomes a candidate
 * at all.
 *
 * <h2>Keyed on normalised name plus employer, not on a manager id</h2>
 *
 * <p>The removed row may no longer exist to point at, and that is precisely the case this has to
 * catch. A null employer suppresses the name everywhere, which is what a removal request from a
 * person usually means; a named employer suppresses one employment and leaves the person free to
 * appear elsewhere.
 *
 * <h2>And it must not suppress unrelated people</h2>
 *
 * <p>The matching is exact on the normalised name, never fuzzy. A removal request from one
 * "J. Smith" cannot be allowed to erase every Smith, so a spelling variant of a suppressed name is
 * treated as suppressed only when it would have been treated as the <em>same person</em> by the
 * retrieval rules - which is a decision made in the service, with the candidate's whole shape in
 * view, rather than a LIKE pattern in SQL.
 */
public class IdentitySuppressionRepository {

    public static final String REASON_REMOVAL  = "removal_request";
    public static final String REASON_DISPUTED = "disputed";
    public static final String REASON_BLOCKED  = "blocked";

    private final SqlClient db;

    public IdentitySuppressionRepository(SqlClient db) {
        this.db = db;
    }

    /**
     * Suppresses an identity. Idempotent: suppressing the same subject twice is not an error.
     *
     * <p>{@code ON CONFLICT DO UPDATE} rather than {@code DO NOTHING}, because a second request
     * with a different reason is new information - an identity first blocked for abuse and later
     * removed on request should read as removed.
     *
     * @param normalizedCompany null to suppress the name at every employer
     */
    public Future<Long> suppress(SqlConnection conn, String normalizedName, String normalizedCompany,
                                 String reason, String note, UUID createdBy) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return Future.failedFuture(new IllegalArgumentException(
                "a suppression needs a name: a blank one would suppress everybody"));
        }
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                INSERT INTO identity_suppressions
                  (normalized_name, normalized_company, reason, note, created_by)
                VALUES ($1, $2, $3, $4, $5)
                ON CONFLICT (normalized_name, COALESCE(normalized_company, ''))
                DO UPDATE SET reason = EXCLUDED.reason,
                              note   = COALESCE(EXCLUDED.note, identity_suppressions.note)
                RETURNING id
                """)
            .execute(Tuple.of(normalizedName, normalizedCompany, reason, note, createdBy))
            .map(rows -> rows.iterator().next().getLong("id"));
    }

    /** Lifts a suppression. Only an admin reaches this, and the decision is audited by the caller. */
    public Future<Boolean> lift(String normalizedName, String normalizedCompany) {
        return db.preparedQuery("""
                DELETE FROM identity_suppressions
                 WHERE normalized_name = $1
                   AND COALESCE(normalized_company, '') = COALESCE($2, '')
                """)
            .execute(Tuple.of(normalizedName, normalizedCompany))
            .map(rows -> rows.rowCount() > 0);
    }

    /**
     * Whether this exact subject is suppressed, with the any-employer row taking precedence.
     *
     * <p>One query rather than two, so a name suppressed everywhere cannot be missed by a caller
     * that only asked about one employer. The {@code ORDER BY} puts the broader rule first, so the
     * reason returned is the broader one when both exist.
     */
    public Future<Row> findSuppression(String normalizedName, String normalizedCompany) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return Future.succeededFuture(null);
        }
        return db.preparedQuery("""
                SELECT id, normalized_name, normalized_company, reason, note, created_at
                  FROM identity_suppressions
                 WHERE normalized_name = $1
                   AND (normalized_company IS NULL
                        OR normalized_company = COALESCE($2, normalized_company))
                 ORDER BY normalized_company NULLS FIRST
                 LIMIT 1
                """)
            .execute(Tuple.of(normalizedName, normalizedCompany))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /** The common case, as a boolean. */
    public Future<Boolean> isSuppressed(String normalizedName, String normalizedCompany) {
        return findSuppression(normalizedName, normalizedCompany).map(row -> row != null);
    }

    /**
     * Every suppressed name whose surname matches, so the service can decide whether a spelling
     * variant of a suppressed identity is the same person.
     *
     * <p>This is the part that must not over-reach. Returning candidates for a decision is safe;
     * deciding here with a LIKE would suppress unrelated people who happen to share a surname, and
     * a removal request from one person is not a licence to erase a family.
     *
     * <p>THREE FETCH BRANCHES, because one is not enough. The surname catches a corrected FIRST
     * name, which is the token that survives it. The FIRST NAME catches a corrected surname, which
     * the surname branch cannot: a removal for "Alan Ziemianin" has to survive a later search for
     * "Alan Zaimiani", and those two surnames share no equality and too few trigrams to reach any
     * threshold worth setting. Trigram similarity on the whole name is the third, for the case
     * where both tokens moved.
     *
     * <p>The first-name branch is narrow rather than loose: {@code nameVariantCandidate} already
     * REQUIRES the first names to be compatible, so fetching on it adds no reach that the decision
     * does not already use. The test suppressionSurvivesAMisspelling reads 1 instead of 0 without
     * it, and a removal a typo gets around is not a removal.
     *
     * <p>Both branches only FETCH. The decision is {@code nameVariantCandidate} in the service,
     * which refuses two different first names outright - so the broader fetch cannot broaden what
     * is actually suppressed, and suppressionDoesNotReachAStranger is what holds that line.
     */
    public Future<List<Row>> findBySurname(String normalizedName, String normalizedSurname) {
        if (normalizedSurname == null || normalizedSurname.isBlank()) {
            return Future.succeededFuture(List.of());
        }
        return db.preparedQuery("""
                SELECT id, normalized_name, normalized_company, reason, note, created_at
                  FROM identity_suppressions
                 WHERE regexp_replace(normalized_name, '^.*\\s', '') = $2
                    OR ($3 <> '' AND split_part(normalized_name, ' ', 1) = $3)
                    OR ($1 <> '' AND similarity(normalized_name, $1) >= 0.5)
                 LIMIT 200
                """)
            .execute(Tuple.of(normalizedName == null ? "" : normalizedName, normalizedSurname,
                              firstTokenOf(normalizedName)))
            .map(IdentitySuppressionRepository::rowList);
    }

    /** The admin list. Small by nature: these are individual requests, not a dataset. */
    public Future<List<Row>> listAll(int limit) {
        return db.preparedQuery("""
                SELECT s.id, s.normalized_name, s.normalized_company, s.reason, s.note,
                       s.created_at, s.created_by, u.username AS created_by_username
                  FROM identity_suppressions s
                  LEFT JOIN users u ON u.id = s.created_by
                 ORDER BY s.created_at DESC
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(IdentitySuppressionRepository::rowList);
    }

    /** The first token of a normalised name, or "" - the fetch branch that catches a misspelt surname. */
    private static String firstTokenOf(String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) return "";
        int space = normalizedName.indexOf(' ');
        return space < 0 ? normalizedName : normalizedName.substring(0, space);
    }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
