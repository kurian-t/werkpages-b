package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The employments a candidate appears to have held, one row per employer and title.
 *
 * <p>Asked for in these words: "can a consolidated view contain a career trajectory in it? What if
 * part of consolidating the manager meant recognizing two separate roles, both of which could
 * belong to the manager? On the admin panel I would need a way to remove a role or edit which
 * role came before the last. Basically I don't want surprises once I approve."
 *
 * <h2>A role is a GROUP of searches, not a search</h2>
 *
 * <p>"There may be many searches for each different role." So the key is the normalised employer
 * and title, computed by the database rather than by whoever is writing, and the fifth search for
 * one job joins the role the first four made. {@link #linkObservations} records which searches
 * bear on which role so the card can hang them underneath it.
 *
 * <h2>Nothing here is deleted</h2>
 *
 * <p>Removing a role sets {@code state = 'removed'}. A deleted row would be recreated by the next
 * search for the same employer, so an admin's "no, that is not them" would silently come undone;
 * a kept row is a decision the assembly can see and respect.
 */
public class CandidateRoleRepository {

    private static final String COLUMNS = """
            id, candidate_id, company, title, normalised_company, normalised_title,
            start_date, end_date, date_source, ordinal, state, created_at, updated_at
            """;

    public static final String STATE_PROPOSED = "proposed";
    public static final String STATE_ACCEPTED = "accepted";
    public static final String STATE_REMOVED  = "removed";

    public static final String DATES_UNKNOWN  = "unknown";
    public static final String DATES_EVIDENCE = "evidence";
    public static final String DATES_ADMIN    = "admin";

    private final SqlClient db;

    public CandidateRoleRepository(SqlClient db) {
        this.db = db;
    }

    /**
     * Records that a sighting described this person doing this job, and returns the role.
     *
     * <p>Idempotent by construction: the unique index is on the normalised pair, so a second
     * sighting of the same job at a differently-spelled employer lands on the row the first one
     * made. The conflict branch touches {@code updated_at} rather than doing nothing, because the
     * caller needs the id either way and {@code DO NOTHING} returns no row.
     *
     * <p>A role is NOT resurrected by this. {@code state} is left exactly as it is, so an employer
     * an admin has already removed stays removed however many more people search for it.
     *
     * @param title may be null or blank; most people's titles are not written down anywhere this
     *              product may read, and refusing the role for want of one would lose the employer
     * @return the role, or null when the company is blank, which is not a role at all
     */
    public Future<Row> upsertFromSighting(SqlConnection conn, long candidateId,
                                          String company, String title) {
        if (company == null || company.isBlank()) return Future.succeededFuture(null);
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                INSERT INTO candidate_roles (candidate_id, company, title, ordinal)
                VALUES ($1, $2, $3,
                        /*
                          NEWEST LAST, as a starting guess and nothing more. Nothing in a search
                          says which job came first, so this is arrival order until somebody says
                          otherwise - which is precisely why reordering had to be asked for.
                        */
                        (SELECT coalesce(max(ordinal), -1) + 1
                           FROM candidate_roles WHERE candidate_id = $1))
                ON CONFLICT (candidate_id, normalised_company, normalised_title)
                DO UPDATE SET updated_at = now()
                RETURNING
                """ + COLUMNS)
            .execute(Tuple.of(candidateId, company.trim(),
                              title == null || title.isBlank() ? null : title.trim()))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /** Records which searches bear on a role, so the card can hang them underneath it. */
    public Future<Void> linkObservations(SqlConnection conn, long roleId,
                                         List<Long> membershipIds) {
        if (membershipIds == null || membershipIds.isEmpty()) return Future.succeededFuture();
        SqlClient client = conn == null ? db : conn;
        List<Tuple> batch = new ArrayList<>();
        for (Long membershipId : membershipIds) {
            if (membershipId != null) batch.add(Tuple.of(roleId, membershipId));
        }
        if (batch.isEmpty()) return Future.succeededFuture();
        return client.preparedQuery("""
                INSERT INTO candidate_role_observations (role_id, membership_id)
                VALUES ($1, $2)
                ON CONFLICT DO NOTHING
                """)
            .executeBatch(batch)
            .mapEmpty();
    }

    /** Every role of one candidate, in the order an admin put them in. */
    public Future<List<Row>> ofCandidate(long candidateId) {
        return ofCandidates(List.of(candidateId));
    }

    /**
     * The roles of a whole page of candidates, in one query.
     *
     * <p>The queue draws a trajectory on every card, so a query per card would be a round trip per
     * row of the page to show something nobody has clicked.
     */
    public Future<List<Row>> ofCandidates(List<Long> candidateIds) {
        if (candidateIds == null || candidateIds.isEmpty()) return Future.succeededFuture(List.of());
        /*
          CAST TO Object, AND IT MATTERS. Tuple.of's last parameter is varargs, so a bare Long[]
          is taken as the ARGUMENT LIST rather than as one array-valued parameter, and the
          statement receives one parameter per id. With a single id that is accidentally correct,
          which is why it survived: every earlier test passed one. With two it fails outright.
        */
        return db.preparedQuery("""
                SELECT
                """ + COLUMNS + """
                  , (SELECT count(*) FROM candidate_role_observations o
                      WHERE o.role_id = candidate_roles.id) AS search_count
                  FROM candidate_roles
                 WHERE candidate_id = ANY($1)
                 ORDER BY candidate_id, ordinal, id
                """)
            .execute(Tuple.of((Object) candidateIds.toArray(new Long[0])))
            .map(CandidateRoleRepository::rowList);
    }

    /** Which searches bear on each of these roles, for the drop-downs under them. */
    public Future<Map<Long, List<Long>>> membershipsOfRoles(List<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) return Future.succeededFuture(Map.of());
        return db.preparedQuery("""
                SELECT role_id, membership_id
                  FROM candidate_role_observations
                 WHERE role_id = ANY($1)
                """)
            .execute(Tuple.of((Object) roleIds.toArray(new Long[0])))
            .map(rows -> {
                Map<Long, List<Long>> out = new LinkedHashMap<>();
                for (Row r : rows) {
                    out.computeIfAbsent(r.getLong("role_id"), k -> new ArrayList<>())
                       .add(r.getLong("membership_id"));
                }
                return out;
            });
    }

    /**
     * Sets a role's period.
     *
     * <p>Both nulls with {@code 'unknown'} is the ordinary state and the honest one: searches
     * carry no dates at all, so a role has none until research finds some or a person decides.
     * The database refuses the incoherent combinations - a date with no source, a source with no
     * date, an end before a start - so this does not re-check them in Java.
     */
    public Future<Row> setPeriod(SqlConnection conn, long roleId,
                                 LocalDate start, LocalDate end, String dateSource) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE candidate_roles
                   SET start_date = $2, end_date = $3, date_source = $4
                 WHERE id = $1
                RETURNING
                """ + COLUMNS)
            .execute(Tuple.of(roleId, start, end, dateSource))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /** Accepts or removes a role. Removal is a state, never a delete; see the class comment. */
    public Future<Row> setState(SqlConnection conn, long roleId, String state) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE candidate_roles SET state = $2 WHERE id = $1 RETURNING
                """ + COLUMNS)
            .execute(Tuple.of(roleId, state))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Puts a candidate's roles in the order given, earliest first.
     *
     * <p>Written as one statement over the whole list rather than a row at a time, because a list
     * reordered row by row passes through states where two roles share a position. That is also
     * why {@code ordinal} carries no unique constraint: one would forbid the intermediate state
     * and therefore forbid the move.
     *
     * @param roleIds every role of this candidate, in the wanted order
     */
    public Future<Integer> reorder(SqlConnection conn, long candidateId, List<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) return Future.succeededFuture(0);
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                UPDATE candidate_roles AS r
                   SET ordinal = w.position
                  FROM (SELECT id, (ordinality - 1)::int AS position
                          FROM unnest($2::bigint[]) WITH ORDINALITY AS t(id, ordinality)) AS w
                 WHERE r.id = w.id AND r.candidate_id = $1
                """)
            .execute(Tuple.of(candidateId, (Object) roleIds.toArray(new Long[0])))
            .map(SqlResult -> SqlResult.rowCount());
    }

    /**
     * The roles publication writes, earliest first.
     *
     * <p>{@code accepted} only. A proposed role is one nobody has looked at, and publishing those
     * is exactly the surprise this whole table exists to remove.
     */
    public Future<List<Row>> acceptedOf(long candidateId) {
        return db.preparedQuery("""
                SELECT
                """ + COLUMNS + """
                  FROM candidate_roles
                 WHERE candidate_id = $1 AND state = 'accepted'
                 ORDER BY ordinal, id
                """)
            .execute(Tuple.of(candidateId))
            .map(CandidateRoleRepository::rowList);
    }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
