package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

/**
 * Turning a manager record's own employment into a {@code career_history} row.
 *
 * <h2>Why this is a class and not two methods in two services</h2>
 *
 * <p>A manager's CURRENT job is asserted by {@code managers.company}, {@code managers.title} and
 * {@code managers.company_id}. That is where it lives, and nothing writes it into
 * {@code career_history} until some operation materialises it. Two operations now need to:
 *
 * <ul>
 *   <li>the career editor, when somebody edits the job the profile is already showing;</li>
 *   <li>the admin merge, which otherwise DROPS the absorbed profile's job - there was no row to
 *       move, so the merge moved nothing and marking the absorbed row {@code merged_into} lost
 *       the employment with no record that it had been asserted. That is the reported bug.</li>
 * </ul>
 *
 * <p>One INSERT, used by both. A second implementation of this would be a second answer to
 * "what does the manager record assert", and the two would drift: the employment-status
 * grounding below is the sort of thing that gets copied once and then fixed in one place only.
 *
 * <h2>The two questions this does NOT conflate</h2>
 *
 * <p><b>Is this manager record's assertion already written down?</b> Company and title, because
 * that is the whole of what a headline carries - it says where somebody works, never since when.
 * That is the {@code existing} test below.
 *
 * <p><b>Are two employment records the same employment?</b> Company AND title AND start day AND
 * both periods known. That is {@code ManagerMergeService.planEquivalentRoles}, it is not here, and
 * it is deliberately stricter. Company and title alone are not proof: somebody can hold one title
 * at one employer twice, having left and been hired back, and folding those together would destroy
 * a real employment and reattribute the ratings filed against it.
 */
final class EmploymentMaterialisation {

    private EmploymentMaterialisation() {}

    /**
     * Whether the row may also assert that the person CURRENTLY holds the job.
     *
     * <h2>Why this is a choice and not a property of the manager record</h2>
     *
     * <p>{@code managers.status} is a coarse active/inactive flag, and translating {@code active}
     * into {@code employment_status = 'ongoing'} needs a basis, an as-of and a resolved-at -
     * {@code employment_status_is_grounded} is a CHECK and refuses the row without them. The only
     * basis available is {@code 'moderator'} stamped {@code now()}.
     *
     * <p>For the career editor that is honest: somebody is sitting in front of the form, editing
     * this employment, today.
     *
     * <p><b>For a merge it is not.</b> An admin merging two profiles has said those two rows are
     * one person. They have not said anything about where that person works now, and writing
     * {@code ongoing / moderator / today} would have the merge manufacture a fresh employment
     * determination on their behalf - a STRONGER claim than any evidence the profiles actually
     * carried, stamped with today's date. {@code aSupersededRolesStatusNoLongerCounts} caught
     * exactly this: it asserts a merged employment's label stays {@code unknown} when the
     * surviving row has no evidence, and it is right to.
     *
     * <p>So a merge preserves the EMPLOYMENT - the employer and the title, which is what the
     * manager record genuinely asserts and what was being lost - and says nothing about its
     * status. That is the same rule the merge already follows for dates: a headline carries no
     * period, so none is invented.
     */
    enum StatusFromRecord {
        /** Translate {@code managers.status}, grounded as a moderator decision made now. */
        ASSERT,
        /** Write the employment with no status claim at all. */
        LEAVE_UNKNOWN
    }

    /** What a manager record asserts about its employer, once the link has been worked out. */
    record Employer(Long companyId, String nameFromCompaniesRow) {

        /** The record names no employer at all, so there is no employment to preserve. */
        static final Employer NONE = new Employer(null, null);

        /** The record names an employer the platform does not hold. Carries the text, to report. */
        record Unknown(String namedText) {}

        boolean resolved() { return companyId != null; }
    }

    /**
     * Which company a manager record's employer text means, without guessing.
     *
     * <h2>The three outcomes, and why none of them is "make a company"</h2>
     *
     * <ol>
     *   <li><b>linked already</b> - {@code company_id} is set. Nothing to work out;</li>
     *   <li><b>named, and the platform holds it</b> - {@code company_id} is null but the text
     *       matches a {@code companies} row. This is not a guess: {@code companies_name_ci} is
     *       UNIQUE on {@code LOWER(TRIM(name))}, so an exact case-insensitive match finds at most
     *       one row and there is no ambiguity to resolve. Matched on that key and nothing looser -
     *       no fuzzy matching and no domain inference, both of which can and do pick the wrong
     *       employer;</li>
     *   <li><b>named, and the platform does not hold it</b> - returned as unknown, for the caller
     *       to refuse on. It must NOT invent the company. The platform has one company-creation
     *       path, {@code companyRepo.findOrCreate}, reached from the manager-creation flows;
     *       a merge creating its own would be a second source of truth for companies, and the row
     *       it created would appear in the public companies list having been verified by nobody.</li>
     * </ol>
     *
     * <p>Empty employer text is outcome 1 with a null id: {@link Employer#NONE}. <b>A missing
     * {@code company_id} is not the same as nothing to preserve</b>, and treating the two alike is
     * what would either lose an employment or refuse a large and ordinary population of merges -
     * plenty of older manager rows carry employer text with no link at all.
     *
     * @return an {@link Employer} when there is a link or nothing to preserve, or an
     *         {@link Employer.Unknown} naming the text that could not be resolved
     */
    static Future<Object> resolveEmployer(SqlConnection tx, long managerId) {
        return tx.preparedQuery("""
                SELECT m.company_id              AS linked_id,
                       btrim(coalesce(m.company, '')) AS named,
                       c.id                      AS matched_id,
                       c.name                    AS matched_name
                  FROM managers m
                  LEFT JOIN companies c
                         ON m.company_id IS NULL
                        AND btrim(coalesce(m.company, '')) <> ''
                        AND lower(btrim(c.name)) = lower(btrim(m.company))
                 WHERE m.id = $1
                """)
            .execute(Tuple.of(managerId))
            .map(rs -> {
                if (!rs.iterator().hasNext()) return Employer.NONE;
                Row r = rs.iterator().next();
                Long linked = r.getLong("linked_id");
                if (linked != null) return new Employer(linked, null);

                String named = r.getString("named");
                if (named == null || named.isEmpty()) return Employer.NONE;

                Long matched = r.getLong("matched_id");
                if (matched != null) return new Employer(matched, r.getString("matched_name"));
                return new Employer.Unknown(named);
            });
    }

    /**
     * Write the employment the manager record asserts, or return the one that is already there.
     *
     * <p>{@code source = 'import'} because the statement came from the manager record rather than
     * from a person submitting now, and that is also what makes the row the right one for somebody
     * rating their CURRENT boss to pick. {@code period_known = FALSE} because a headline carries no
     * dates and inventing one would reorder somebody's career.
     *
     * @param managerId   whose record is being materialised, and who the row is written for
     * @param employer    the resolved employer, from {@link #resolveEmployer}
     * @param representedBy manager ids whose existing rows count as this employment already being
     *                      on the record. The manager itself for the career editor; BOTH sides for
     *                      a merge, because the admin has just declared them one person and
     *                      writing the row twice would show one job twice - and
     *                      {@code career_unique_known_employment} would not catch it, since that
     *                      index covers only rows with a known period
     * @param sourceRef   which operation is writing it, as {@code <operation>:<id>} (V131), or null
     *                    for an ordinary materialisation. This is how a retry recognises its own
     *                    earlier work instead of inferring it from a value match that would also
     *                    catch a legitimate return to the same title
     */
    static Future<Row> write(SqlConnection tx, long managerId, Employer employer,
                             long[] representedBy, String sourceRef, StatusFromRecord status) {
        boolean assertStatus = status == StatusFromRecord.ASSERT;
        return tx.preparedQuery("""
                WITH existing AS (
                    SELECT ch.* FROM career_history ch, managers m
                     WHERE m.id = $1
                       AND ch.manager_id = ANY($2)
                       AND ch.state IN ('accepted', 'proposed')
                       AND ch.company_id IS NOT DISTINCT FROM $3
                       AND ch.title_key = normalise_title(m.title)
                     LIMIT 1
                ), created AS (
                    INSERT INTO career_history
                        (manager_id, company, company_id, title, period_known, state, source,
                         source_ref, employment_status, status_basis, status_as_of,
                         status_resolved_at, declared_country, declared_state, declared_city,
                         declared_precision, company_location_id, declared_source, declared_text)
                    SELECT m.id,
                           /*
                             THE COMPANIES ROW IS THE AUTHORITY when the link was worked out from
                             the text, because the text is what failed to be a link - it may be
                             mis-spaced or mis-cased, and "  globex  " must not become the employer
                             name on somebody's career tile. When the record was already linked,
                             $4 is null and its own text is kept, so no existing behaviour moves.
                           */
                           COALESCE($4, m.company), $3, m.title, FALSE, 'accepted', 'import', $5,
                           /*
                             employment_status_is_grounded wants a basis, an as-of and a
                             resolved-at for any status that is not 'unknown', and it is a CHECK,
                             so it fires on THIS insert - setting them afterwards is too late.
                             'moderator' rather than 'contributor_claim', which
                             employment_status_claim_basis_pairs would require a claim row for.

                             $6 off means all four stay unknown/null together, which is the only
                             combination the CHECK accepts and the only honest one for a caller
                             that has been told nothing about present employment. See
                             StatusFromRecord.
                           */
                           CASE WHEN $6 AND m.status = 'active' THEN 'ongoing' ELSE 'unknown' END,
                           CASE WHEN $6 AND m.status = 'active' THEN 'moderator' ELSE NULL END,
                           CASE WHEN $6 AND m.status = 'active' THEN now()       ELSE NULL END,
                           CASE WHEN $6 AND m.status = 'active' THEN now()       ELSE NULL END,
                           m.declared_country, m.declared_state, m.declared_city,
                           m.declared_precision, m.company_location_id, m.declared_source,
                           m.declared_text
                      FROM managers m
                     WHERE m.id = $1
                       AND $3::bigint IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM existing)
                    RETURNING *
                )
                SELECT * FROM existing UNION ALL SELECT * FROM created
                """)
            .execute(Tuple.of(managerId, representedBy, employer.companyId())
                .addValue(employer.nameFromCompaniesRow())
                .addValue(sourceRef)
                .addValue(assertStatus))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null);
    }

    /**
     * The career editor's entry point: the manager's own record, onto itself.
     *
     * <p>Keeps the behaviour that path has always had, including the refusal. The editor is asking
     * somebody to change the job the profile is showing, so a profile with no employer on record
     * has nothing for them to change and saying so is the honest answer.
     */
    static Future<Row> forCareerEditor(SqlConnection tx, long managerId) {
        /*
          ON company_id ALONE, DELIBERATELY, which is the behaviour this path has always had.

          resolveEmployer would also accept employer TEXT that names a company the platform holds,
          and for a merge that is the right thing to do - the alternative there is losing the
          employment. Here it would silently widen a refusal the editor currently gives, on a path
          this work has no business changing. The editor asks somebody to change the job the
          profile is showing; whether an unlinked employer should become editable is a separate
          product question and not a side effect of fixing the merge.
        */
        return tx.preparedQuery("SELECT company_id FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId))
            .compose(rs -> {
                Long companyId = rs.iterator().hasNext()
                    ? rs.iterator().next().getLong("company_id") : null;
                if (companyId == null) return Future.failedFuture(noCompany());
                return write(tx, managerId, new Employer(companyId, null),
                             new long[] { managerId }, null, StatusFromRecord.ASSERT)
                    .compose(row -> row == null
                        ? Future.failedFuture(noCompany()) : Future.succeededFuture(row));
            });
    }

    private static ServiceException noCompany() {
        return ServiceException.badRequest(
            "This manager has no company on record, so its current position cannot be "
            + "written down yet. Add the position instead.");
    }
}
