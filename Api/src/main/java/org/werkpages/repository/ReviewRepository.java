package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import org.werkpages.service.DeclaredLocation;
import org.werkpages.service.LocationStatsProjector;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;

/**
 * Data-access layer for the {@code reviews} table.
 */
public class ReviewRepository {

    private final SqlClient db;

    public ReviewRepository(SqlClient db) {
        this.db = db;
    }

    // ── Read ──────────────────────────────────────────────────────────────────

    /** Public view: live ratings only. */
    public Future<RowSet<Row>> findByManager(long managerId, int limit, int offset,
                                              String sortBy, UUID userIdFilter) {
        return findByManager(managerId, limit, offset, sortBy, userIdFilter, null, false);
    }

    /**
     * When the reviewer stopped working with this manager, bounded by the manager's own role.
     *
     * <p>A review card said "Jan 2024 - Present" for a manager who had left the company, because
     * {@code worked_until} is the REVIEWER's date: they are still there, so it is null. But the
     * manager is not, and nobody can still be working with someone who left.
     *
     * <p>{@code LEAST} ignores nulls in Postgres, which gives exactly the rule wanted:
     *
     * <ul>
     *   <li>both null - still current, and rightly so;
     *   <li>reviewer still there, manager's role ended - capped at the role's end;
     *   <li>reviewer left, role still open - the reviewer's own date, unchanged;
     *   <li>both set - whichever came first.
     * </ul>
     *
     * <p>Matched on the company and title the review itself records, so a manager holding two
     * roles at two companies at once caps each review against the right one - and neither, while
     * both remain open.
     */
    private static final String EFFECTIVE_WORKED_UNTIL = """
            LEAST(
                r.worked_until,
                (SELECT MAX(ch.end_date)::date
                   FROM career_history ch
                  WHERE ch.manager_id = r.manager_id
                    AND LOWER(TRIM(ch.company)) = LOWER(TRIM(r.manager_company))
                    AND LOWER(TRIM(ch.title))   = LOWER(TRIM(r.manager_title))
                    AND NOT EXISTS (
                          SELECT 1 FROM career_history o
                           WHERE o.manager_id = ch.manager_id
                             AND LOWER(TRIM(o.company)) = LOWER(TRIM(ch.company))
                             AND LOWER(TRIM(o.title))   = LOWER(TRIM(ch.title))
                             AND o.end_date IS NULL
                        ))
            ) AS effective_worked_until
            """;

    /**
     * The manager's ratings, as this particular caller is entitled to see them.
     *
     * <p>A held rating is withheld from the public, and from nobody else. Its author has to see it
     * or the page they just contributed to looks empty, and an admin has to see it or moderating
     * means reading a queue and a profile side by side and matching them up by eye.
     *
     * <p>{@code viewerId} is resolved from the caller's token, never from the {@code userId} query
     * parameter, which is client-supplied: keying visibility off that would let anyone read
     * anyone's withheld ratings by guessing an id.
     *
     * @param userIdFilter narrow to one author's ratings; a display filter, not a permission
     * @param viewerId     who is asking, from their token
     * @param isAdmin      whether they moderate
     */
    public Future<RowSet<Row>> findByManager(long managerId, int limit, int offset,
                                              String sortBy, UUID userIdFilter,
                                              UUID viewerId, boolean isAdmin) {
        String orderBy = switch (sortBy) {
            case "helpful" -> "helpful_count DESC";
            case "highest" -> "overall_rating DESC";
            case "lowest"  -> "overall_rating ASC";
            default        -> "created_at DESC";
        };

        // Exclude expired placeholder reviews; active placeholders (weight_expires_on IS NULL or future) are shown.
        // User-filtered queries naturally exclude placeholders (user_id IS NULL) via the user_id condition.
        // Soft-deleted reviews (deleted_at IS NOT NULL) are always excluded.
        if (userIdFilter != null) {
            String sql = String.format("SELECT r.*, " + EFFECTIVE_WORKED_UNTIL
                + " FROM reviews r WHERE r.manager_id = $1 AND r.user_id = $4 AND r.deleted_at IS NULL"
                + " ORDER BY %s LIMIT $2 OFFSET $3", orderBy.replace("created_at", "r.created_at")
                    .replace("helpful_count", "r.helpful_count").replace("overall_rating", "r.overall_rating"));
            return db.preparedQuery(sql).execute(Tuple.of(managerId, limit, offset, userIdFilter));
        } else {
            // Not the view here, because the view answers only "is it published" and this query
            // also has to answer "is it yours" and "do you moderate".
            String sql = String.format(
                "SELECT r.*, " + EFFECTIVE_WORKED_UNTIL
                + " FROM reviews r WHERE r.manager_id = $1 AND r.deleted_at IS NULL "
                + visibleToCaller("$4", "$5")
                + "ORDER BY %s LIMIT $2 OFFSET $3", orderBy.replace("created_at", "r.created_at")
                    .replace("helpful_count", "r.helpful_count").replace("overall_rating", "r.overall_rating"));
            return db.preparedQuery(sql).execute(Tuple.of(managerId, limit, offset, isAdmin, viewerId));
        }
    }

    /**
     * Which ratings this caller may see, as ONE predicate both readers share.
     *
     * <p>Written once because it is a visibility rule: two copies of it are two chances to let a
     * withheld rating out, and the copy that drifts is the one nobody is looking at. The parameter
     * positions differ between callers, so they are passed in rather than hard-coded.
     *
     * <p>A platform example is PERMANENT and always shown (blurred when gated, labelled when
     * unlocked). The weight-window clause only ever gated seeds; now that examples are retained as
     * demonstrations, origin keeps them visible after the 14-day window the old seed lifecycle
     * used. Stats are unaffected: recalculate excludes examples by origin, not by presence in this
     * list.
     *
     * @param isAdminParam  placeholder holding a boolean: true sees withheld ratings
     * @param viewerIdParam placeholder holding the AUTHENTICATED caller's id, or null
     */
    private static String visibleToCaller(String isAdminParam, String viewerIdParam) {
        return "AND (r.origin = 'platform_example' "
             + "     OR r.weight = FALSE OR r.weight_expires_on IS NULL OR r.weight_expires_on > CURRENT_DATE) "
             + "AND (r.disposition = 'live' OR " + isAdminParam + " = TRUE "
             + "     OR (" + viewerIdParam + "::uuid IS NOT NULL AND r.user_id = " + viewerIdParam + ")) ";
    }

    /**
     * The newest ratings for MANY managers at once, capped per manager.
     *
     * <p>Exists because the admin queue needs the ratings of every row it lists, and fetching them
     * a row at a time meant one HTTP request per row. The queue's own limit defaults to 50, so a
     * single admin page load cost up to 59 requests against a 200-per-minute budget, and a third
     * refresh exhausted it: RateMyManagers production returned
     * {@code {"error":"Too many requests. Please try again later."}} on 2026-12-06, and this
     * product's admin panel carried the identical fan-out.
     *
     * <p>One round trip for the whole page, matching {@code ManagerRepository.findLiveLookalikes},
     * which the same queue already uses for the same reason.
     *
     * <p>Ordered newest first per manager and numbered with a window function rather than with a
     * LIMIT per manager, because a LIMIT cannot be applied per partition. {@code id} breaks ties on
     * identical timestamps so the cap is deterministic - two rows created in the same millisecond
     * would otherwise make which one is dropped arbitrary.
     *
     * <p>Visibility is the same rule the single-manager reader applies, through
     * {@link #visibleToCaller}: withheld ratings travel only to an admin or to their own author.
     */
    public Future<RowSet<Row>> findByManagers(java.util.List<Long> managerIds, int perManagerLimit,
                                               UUID viewerId, boolean isAdmin) {
        if (managerIds == null || managerIds.isEmpty()) {
            return db.preparedQuery("SELECT 1 WHERE false").execute();
        }
        String sql =
              "SELECT * FROM ("
            + "  SELECT r.*, " + EFFECTIVE_WORKED_UNTIL + ", "
            + "         ROW_NUMBER() OVER (PARTITION BY r.manager_id"
            + "                            ORDER BY r.created_at DESC, r.id DESC) AS rn"
            + "    FROM reviews r"
            + "   WHERE r.manager_id = ANY($1) AND r.deleted_at IS NULL "
            +        visibleToCaller("$3", "$4")
            + ") t WHERE t.rn <= $2 ORDER BY t.manager_id, t.rn";
        return db.preparedQuery(sql).execute(Tuple.of(
            managerIds.toArray(new Long[0]), perManagerLimit, isAdmin, viewerId));
    }

    public Future<RowSet<Row>> findCareerSegmentsByManager(long managerId, int limit, int offset) {
        return findCareerSegmentsByManager(managerId, limit, offset, null, false);
    }

    /**
     * The career trajectory: when each role ran, and how it was rated.
     *
     * <p><b>Dates come from career_history; ratings come from reviews.</b> They used to both come
     * from reviews, which meant a role's start, end and "Present" were really the dates of
     * whoever happened to review it. A manager who had left showed "Present" because their
     * reviewer was still at the company, and a role nobody had reviewed could never show as
     * current no matter how it was recorded. Editing the manager's own career history changed
     * none of it, because the panel was not reading that table at all.
     *
     * <p>A FULL OUTER JOIN rather than a plain one, so neither side loses rows: a role recorded
     * with no reviews yet still appears (rated "NO REVIEWS YET"), and reviews naming a
     * company/title that was never recorded as a role still appear rather than vanishing from the
     * page. Career history wins on dates wherever it has an entry.
     *
     * <p>Same visibility rule as the review list: public sees live, an author and an admin see
     * theirs.
     */
    public Future<RowSet<Row>> findCareerSegmentsByManager(long managerId, int limit, int offset,
                                                           UUID viewerId, boolean isAdmin) {
        return db.preparedQuery(SEGMENTS_SQL + """
                /*
                  NULLS FIRST, not NULLS LAST.

                  The list is ascending, oldest first, so NULLS LAST put an employment nobody has
                  dated in the NEWEST position. A merge is where that shows: it brings the
                  absorbed profile's employments across, and an employment is undated precisely
                  because nobody rated it, so every merged-in job arrived at the end of the
                  trajectory as though it were the person's current post. One real case had
                  Thornbury Logistics drawn twice, once at each end, with AccuWeather between
                  them, because the grouping runs over this order and groups only ADJACENT
                  segments of one employer.

                  No date now means older, which matches the trajectory's own comparator in
                  client/lib/careerRoles.ts and the headline rule in ManagerMergeService.
                */
                ORDER BY start_date ASC NULLS FIRST
                LIMIT $2 OFFSET $3
                """)
            .execute(Tuple.of(managerId, limit, offset, isAdmin, viewerId));
    }

    /**
     * Roles from career history and rated groups from reviews, reconciled.
     *
     * <p>Shared by the listing and its count so the number above the panel can never disagree with
     * what the panel shows - they were separate queries with separate grouping, which is its own
     * way to be wrong.
     */
    /*
      Segments group on a WHITESPACE-INSENSITIVE company key.

      TRIM only strips the ends, so "100 kellogg" and "100kellogg" grouped as two different
      employers and the trajectory drew two tiles for one job - same company, same title, side by
      side, splitting the ratings between them. Merging duplicate managers is what surfaces it:
      the survivor inherits reviews written against both spellings.

      Internal spaces are removed for the company, because that is the difference that actually
      occurs, and collapsed to one for the title, where they separate words that should stay
      separate. Neither touches what is DISPLAYED - MIN(company) still shows a real spelling.
    */
    private static final String SEGMENTS_SQL = """
            WITH ch AS (
                SELECT REGEXP_REPLACE(LOWER(TRIM(company)), '\\s+', '', 'g') AS ck,
                       REGEXP_REPLACE(LOWER(TRIM(title)),   '\\s+', ' ', 'g') AS tk,
                       MIN(company)         AS company,
                       MIN(title)           AS title,
                       MIN(start_date)::date AS start_date,
                       MAX(end_date)::date   AS end_date,
                       /*
                         CURRENT MEANS WHAT THE RECORD SAYS, not "has no end date".

                         This was BOOL_OR(end_date IS NULL), which is the same question only while
                         dates are the sole evidence. Rev 268 separated employment_status from the
                         dates precisely so somebody can say "they have left" without knowing when -
                         and under the old test such a role came back as current and the timeline
                         rendered it "- Present". A contributor who explicitly chose "No longer in
                         this role" had that answer overridden by the absence of a date.

                         'unknown' still falls back to the date, which is all there is to go on, so
                         every row written before this behaves exactly as it did.

                         The same predicate appears in ManagerService.getEmploymentsForEditing;
                         keep the two identical.
                       */
                       BOOL_OR(employment_status = 'ongoing'
                               OR (end_date IS NULL AND employment_status <> 'ended')) AS is_current,
                       MIN(company_id)      AS company_id,
                       /*
                         THE ORDER AN ADMIN STATED (V141), carried onto the tile so a trajectory
                         built from RATED segments honours it too. MIN because a tile can be
                         several rows and the earliest stated position is the tile's position; a
                         tile nobody arranged is NULL and falls back to dates.
                       */
                       MIN(display_order)   AS display_order,
                       /*
                         WHICH ROWS THIS TILE IS, so nobody has to work it out from the name.

                         The client used to find the career_history row behind a tile by matching
                         its company name and then breaking ties on the start month. For a manager
                         with two roles at one employer that resolves to the wrong row or to none
                         at all, so the Edit control either rewrote the other stretch of their
                         history or silently disappeared. The grouping already knows the answer
                         exactly - these are the rows in this group - so it is returned.

                         An array because several rows can legitimately collapse into one tile:
                         two spellings of an employer, or one title recorded twice across a gap.
                       */
                       ARRAY_AGG(id ORDER BY id) AS entry_ids,
                       /*
                         AND WHAT EACH OF THOSE ROWS IS, with dates.

                         One tile can be two JOBS: somebody can leave an employer and come back to
                         the same title years later, and career_unique_known_employment permits
                         exactly that - it is UNIQUE on (manager_id, company_id, title_key,
                         start_day), so two live periods under one title are legal when their start
                         days differ.

                         A destructive admin action on such a tile is refused until the request
                         names which period it means. That refusal is only actionable if the admin
                         can SEE the choice, so the periods travel with the tile rather than being
                         discoverable one error message at a time.

                         ::text, not json, because Row.getString is unambiguous across driver
                         versions where the typed json accessors are not.
                       */
                       JSON_AGG(JSON_BUILD_OBJECT(
                           'id',        id,
                           'startDate', start_date,
                           'endDate',   end_date
                       ) ORDER BY start_date NULLS FIRST, id)::text AS entry_periods
                  FROM career_history
                 WHERE manager_id = $1
                   /*
                     A SUPERSEDED EMPLOYMENT IS NOT A JOB TO DRAW.

                     A role merge keeps the absorbed row and points it at its replacement, because
                     the record of the correction has to outlive the row it describes. Its ratings
                     move to the keeper, so leaving it in here drew a second tile at the same
                     employer with the same company and nothing under it - the merge would look
                     like it had half worked.

                     Only 'superseded' is excluded. 'rejected' is left in deliberately: that is a
                     separate question about moderated employment and not this grouping's to answer.
                   */
                   AND state <> 'superseded'
                 GROUP BY 1, 2
            ),
            rv AS (
                SELECT REGEXP_REPLACE(LOWER(TRIM(manager_company)), '\\s+', '', 'g') AS ck,
                       REGEXP_REPLACE(LOWER(TRIM(manager_title)),   '\\s+', ' ', 'g') AS tk,
                       MIN(manager_company)         AS company,
                       MIN(manager_title)           AS title,
                       MIN(worked_from)             AS start_date,
                       MAX(worked_until)            AS end_date,
                       BOOL_OR(worked_until IS NULL) AS is_current,
                       /*
                         THE FIGURES COUNT PUBLISHED RATINGS ONLY, and the WHERE below does not.

                         That difference is the whole point. The row set is deliberately wider
                         than the public one - an author and an admin are served a held rating,
                         because the segment it names has to be visible to them - and this one CTE
                         both decides which segments exist AND computes what is printed beside
                         them. So a held rating moved the average of the very role it named, for
                         the one person guaranteed to look at the page straight after submitting
                         and for every moderator. A held one-star rating pulled a 4.0 role to 2.5
                         on their screen while a stranger reloading the same page saw 4.0.

                         FILTER rather than a narrower WHERE: narrowing the WHERE would delete the
                         segment for those two readers, which is a different bug with the same
                         assertion passing. The author has to be able to see that their rating was
                         received.

                         The DATES are not filtered. MIN/MAX of worked_from, worked_until and
                         manager_role_* describe which period the segment covers rather than how
                         it was rated, and a segment that exists only because of a held rating
                         still has to say when the job ran. Nothing derived from them is a score.
                       */
                       AVG(overall_rating) FILTER (WHERE disposition = 'live')                    AS avg_rating,
                       COUNT(*)            FILTER (WHERE disposition = 'live')                    AS review_count,
                       AVG(communication_style) FILTER (WHERE disposition = 'live')               AS communication_style,
                       AVG(perceived_approachability) FILTER (WHERE disposition = 'live')         AS perceived_approachability,
                       AVG(perceived_clarity_of_expectations) FILTER (WHERE disposition = 'live') AS perceived_clarity_of_expectations,
                       AVG(feedback_style) FILTER (WHERE disposition = 'live')                    AS feedback_style,
                       AVG(perceived_supportiveness) FILTER (WHERE disposition = 'live')          AS perceived_supportiveness,
                       AVG(decision_making_style) FILTER (WHERE disposition = 'live')             AS decision_making_style,
                       AVG(organization_and_planning_style) FILTER (WHERE disposition = 'live')   AS organization_and_planning_style,
                       AVG(delegation_style) FILTER (WHERE disposition = 'live')                  AS delegation_style,
                       AVG(perceived_professional_demeanor) FILTER (WHERE disposition = 'live')   AS perceived_professional_demeanor,
                       AVG(overall_working_experience) FILTER (WHERE disposition = 'live')        AS overall_working_experience,
                       MIN(manager_role_start)                AS manager_role_start,
                       MAX(manager_role_end)                  AS manager_role_end
                  FROM reviews
                 WHERE manager_id = $1 AND deleted_at IS NULL
                   AND (disposition = 'live' OR $4 = TRUE OR ($5::uuid IS NOT NULL AND user_id = $5))
                 GROUP BY 1, 2
            )
            SELECT
                COALESCE(ch.company, rv.company) AS company,
                COALESCE(ch.title,   rv.title)   AS role,
                COALESCE(ch.start_date, rv.start_date) AS start_date,
                CASE WHEN ch.ck IS NOT NULL THEN ch.end_date   ELSE rv.end_date   END AS end_date,
                CASE WHEN ch.ck IS NOT NULL THEN ch.is_current ELSE COALESCE(rv.is_current, FALSE) END AS is_current,
                rv.avg_rating,
                COALESCE(rv.review_count, 0) AS review_count,
                rv.communication_style,
                rv.perceived_approachability,
                rv.perceived_clarity_of_expectations,
                rv.feedback_style,
                rv.perceived_supportiveness,
                rv.decision_making_style,
                rv.organization_and_planning_style,
                rv.delegation_style,
                rv.perceived_professional_demeanor,
                rv.overall_working_experience,
                rv.manager_role_start,
                rv.manager_role_end,
                /*
                  The logo of the company this role was actually AT.

                  The panel returned no logo at all, so every past company fell through to the
                  frontend's guess-the-domain fallback and rendered a stranger's mark. Picking
                  the right company in the admin editor stored its id and changed nothing on
                  screen, because nothing read it back.

                  Preference is the company the admin PICKED (career_history.company_id), then
                  the one the name resolves to - unique per companies_name_ci, so neither join
                  can multiply rows and the count above the panel stays honest.
                */
                COALESCE(picked_co.logo_url, named_co.logo_url) AS logo_url,
                ch.entry_ids AS entry_ids,
                ch.entry_periods AS entry_periods,
                /*
                  Only a career_history row can carry a stated order, so a tile that exists purely
                  because somebody rated a job - with no employment recorded for it - has none and
                  falls back to dates. That is the right answer: nobody has placed it.
                */
                ch.display_order AS display_order
              FROM ch FULL OUTER JOIN rv ON ch.ck = rv.ck AND ch.tk = rv.tk
              LEFT JOIN companies picked_co ON picked_co.id = ch.company_id
              LEFT JOIN companies named_co  ON LOWER(TRIM(named_co.name)) = COALESCE(ch.ck, rv.ck)
            """;

    /**
     * How many segments the panel will show - counted from the same reconciliation it renders.
     *
     * <p>This counted review groups only, so a manager with roles recorded but not yet reviewed
     * was told there were fewer segments than the page then displayed.
     */
    public Future<Long> countCareerSegmentsByManager(long managerId) {
        return countCareerSegmentsByManager(managerId, null, false);
    }

    public Future<Long> countCareerSegmentsByManager(long managerId, UUID viewerId, boolean isAdmin) {
        return db.preparedQuery("SELECT COUNT(*) FROM (" + SEGMENTS_SQL + ") seg")
            .execute(Tuple.of(managerId, 0, 0, isAdmin, viewerId))
            .map(rows -> rows.iterator().next().getLong(0));
    }

    public Future<Long> countByManager(long managerId, UUID userIdFilter) {
        return countByManager(managerId, userIdFilter, null, false);
    }

    /** Counts what this caller can see, so the number above the list matches the list. */
    public Future<Long> countByManager(long managerId, UUID userIdFilter,
                                       UUID viewerId, boolean isAdmin) {
        if (userIdFilter != null) {
            return db.preparedQuery("SELECT COUNT(*) FROM reviews WHERE manager_id = $1 AND user_id = $2 AND deleted_at IS NULL")
                .execute(Tuple.of(managerId, userIdFilter))
                .map(rows -> rows.iterator().next().getLong(0));
        }
        return db.preparedQuery(
                "SELECT COUNT(*) FROM reviews WHERE manager_id = $1 AND deleted_at IS NULL "
                // The example clause must match findByManager's, clause for clause. This
                // query is the number printed above that list, and the two disagreed: the
                // list shows a platform example permanently, by origin, while this counted
                // only rows inside the old weight window. An example whose legacy window had
                // lapsed was therefore listed and not counted, so a profile showed one
                // demonstration rating under a heading that said none. Reachable in
                // production the moment V108 reclassifies a legacy placeholder whose window
                // had already passed.
                + "AND (origin = 'platform_example' "
                + "     OR weight = FALSE OR weight_expires_on IS NULL OR weight_expires_on > CURRENT_DATE) "
                + "AND (disposition = 'live' OR $2 = TRUE OR ($3::uuid IS NOT NULL AND user_id = $3))")
            .execute(Tuple.of(managerId, isAdmin, viewerId))
            .map(rows -> rows.iterator().next().getLong(0));
    }

    public Future<RowSet<Row>> findByUser(UUID userId, int limit, int offset) {
        return db.preparedQuery("""
                SELECT r.id, r.manager_id, r.author, r.overall_rating,
                    r.communication_style, r.perceived_approachability,
                    r.perceived_clarity_of_expectations, r.feedback_style,
                    r.perceived_supportiveness, r.decision_making_style,
                    r.organization_and_planning_style, r.delegation_style,
                    r.perceived_professional_demeanor, r.overall_working_experience,
                    r.manager_company, r.manager_title, r.text, r.verified, r.helpful_count,
                    r.created_at, r.updated_at, r.worked_from, r.worked_until,
                    r.manager_role_start, r.manager_role_end,
                """
                // Same cap as the manager's own rating list, from the same fragment: "My Reviews"
                // went on saying "to present" for a role the career history had already closed.
                + EFFECTIVE_WORKED_UNTIL + """
                    , m.name AS manager_name, m.image AS manager_image, m.status AS manager_status
                FROM reviews r
                JOIN managers m ON m.id = r.manager_id
                WHERE r.user_id = $1 AND r.deleted_at IS NULL
                ORDER BY r.created_at DESC LIMIT $2 OFFSET $3
                """)
            .execute(Tuple.of(userId, limit, offset));
    }

    public Future<Long> countByUser(UUID userId) {
        return db.preparedQuery("SELECT COUNT(*) FROM reviews WHERE user_id = $1 AND deleted_at IS NULL")
            .execute(Tuple.of(userId))
            .map(rows -> rows.iterator().next().getLong(0));
    }

    /**
     * Lightweight query — returns just the fields needed for cap / overlap / role-duplicate checks.
     * No JOIN, no large text columns.
     */
    public Future<RowSet<Row>> findByUserForValidation(UUID userId, String author) {
        return findByUserForValidation(db, userId, author);
    }

    /**
     * As above, on a connection the caller already holds.
     *
     * <p><b>It has to be the caller's connection when there is one.</b> This reads a contributor's
     * existing ratings to reject a duplicate, and a replacement supersedes the original inside its
     * own transaction before the insert runs. Read on the pool, this query sees the committed
     * state - the original still live - and the replacement is refused as
     * {@code already_reviewed_this_role}, against the very rating it is replacing. That is what
     * happened the first time replaceReview became transactional, and it is the same mistake as a
     * detector keyed differently from the index it enforces: two readers of one fact, disagreeing
     * about which transaction they are in.
     */
    public Future<RowSet<Row>> findByUserForValidation(SqlClient conn, UUID userId, String author) {
        return conn.preparedQuery(
                "SELECT id, manager_id, manager_title, manager_company, worked_from, worked_until, " +
                "manager_role_start, manager_role_end " +
                "FROM reviews WHERE (user_id = $1 OR (author = $2 AND user_id IS NULL)) AND deleted_at IS NULL AND weight = FALSE")
            .execute(Tuple.of(userId, author));
    }

    /** Returns role-period rows for all reviews of a manager (any user). Used to detect concurrent-role conflicts. */
    public Future<RowSet<Row>> findRolePeriodsForManager(long managerId) {
        return db.preparedQuery(
                "SELECT id, manager_title, manager_company, manager_role_start, manager_role_end " +
                "FROM reviews WHERE manager_id = $1 AND manager_role_start IS NOT NULL AND deleted_at IS NULL")
            .execute(Tuple.of(managerId));
    }

    /**
     * How much of today's allowance this user has spent.
     *
     * Deletions count. Without them the daily limit refunds itself: a deleted review no longer
     * satisfies {@code deleted_at IS NULL}, so the count drops and another submission is allowed.
     * The 30-day cooldown does not close that, because it is keyed per manager - review one
     * manager, delete, review the next, and the limit never binds.
     *
     * The same reasoning, and the same fix, as InterviewRepository.countSubmittedTodayByUser.
     * That one was written correctly and this one was not, which is what two copies of a rule do.
     */
    public Future<Long> countSubmittedTodayByUser(UUID userId) {
        return db.preparedQuery("""
                SELECT (
                    SELECT COUNT(*) FROM reviews
                    WHERE user_id = $1 AND created_at >= current_date AND deleted_at IS NULL
                ) + (
                    SELECT COUNT(*) FROM review_deletions
                    WHERE user_id = $1 AND deleted_at >= current_date
                ) AS c
                """)
            .execute(Tuple.of(userId))
            .map(rows -> rows.iterator().next().getLong("c"));
    }

    // ── Mutations ─────────────────────────────────────────────────────────────

    public Future<Row> create(long managerId, UUID userId, String author,
                               double overallRating,
                               double communicationStyle, double perceivedApproachability,
                               double perceivedClarityOfExpectations, double feedbackStyle,
                               double perceivedSupportiveness, double decisionMakingStyle,
                               double organizationAndPlanningStyle, double delegationStyle,
                               double perceivedProfessionalDemeanor, double overallWorkingExperience,
                               String managerCompany, String managerTitle, String text,
                               LocalDate workedFrom, LocalDate workedUntil,
                               LocalDate managerRoleStart, LocalDate managerRoleEnd) {
        return db.preparedQuery("""
                INSERT INTO reviews (
                    manager_id, user_id, author, overall_rating,
                    communication_style, perceived_approachability, perceived_clarity_of_expectations,
                    feedback_style, perceived_supportiveness, decision_making_style,
                    organization_and_planning_style, delegation_style, perceived_professional_demeanor,
                    overall_working_experience, manager_company, manager_title, text,
                    worked_from, worked_until, manager_role_start, manager_role_end,
                    verified, helpful_count, created_at, updated_at
                )
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17,$18,$19,$20,$21,true,0,now(),now())
                RETURNING *
                """)
            .execute(Tuple.of(
                managerId, userId, author, overallRating,
                communicationStyle, perceivedApproachability, perceivedClarityOfExpectations,
                feedbackStyle, perceivedSupportiveness, decisionMakingStyle,
                organizationAndPlanningStyle, delegationStyle, perceivedProfessionalDemeanor,
                overallWorkingExperience, managerCompany, managerTitle, text,
                workedFrom, workedUntil, managerRoleStart, managerRoleEnd
            ))
            .map(rows -> rows.iterator().next());
    }

    /**
     * Edits a review, leaving its location exactly as it was.
     *
     * <p>The overload below is for the case where the person actually reopened the location field.
     * Keeping them separate is deliberate: "no location was sent" and "the location was cleared"
     * are different intents, and a single nullable parameter cannot tell them apart.
     */
    public Future<Optional<Row>> update(UUID reviewId, long managerId, UUID callerId, String author,
                                         double overallRating,
                                         double communicationStyle, double perceivedApproachability,
                                         double perceivedClarityOfExpectations, double feedbackStyle,
                                         double perceivedSupportiveness, double decisionMakingStyle,
                                         double organizationAndPlanningStyle, double delegationStyle,
                                         double perceivedProfessionalDemeanor, double overallWorkingExperience,
                                         String managerCompany, String managerTitle, String text,
                                         LocalDate workedFrom, LocalDate workedUntil,
                                         LocalDate managerRoleStart, LocalDate managerRoleEnd) {
        return update(db, reviewId, managerId, callerId, author, overallRating,
            communicationStyle, perceivedApproachability, perceivedClarityOfExpectations,
            feedbackStyle, perceivedSupportiveness, decisionMakingStyle,
            organizationAndPlanningStyle, delegationStyle, perceivedProfessionalDemeanor,
            overallWorkingExperience, managerCompany, managerTitle, text,
            workedFrom, workedUntil, managerRoleStart, managerRoleEnd, null, false);
    }

    /**
     * Edits a review and, when {@code declared} is non-null, restates where it happened.
     *
     * <p>A null {@code declared} means the request carried no {@code declaredPrecision} at all, and
     * the stored location is left untouched. That is the common case - somebody fixing their stars
     * - and re-copying the manager's current location there would silently migrate an old opinion
     * every time the manager changed branch.
     *
     * <p>A non-null one replaces all five columns together, so coarsening an exact pick clears the
     * building rather than leaving a city that contradicts an address.
     */
    public Future<Optional<Row>> update(SqlClient conn,
                                         UUID reviewId, long managerId, UUID callerId, String author,
                                         double overallRating,
                                         double communicationStyle, double perceivedApproachability,
                                         double perceivedClarityOfExpectations, double feedbackStyle,
                                         double perceivedSupportiveness, double decisionMakingStyle,
                                         double organizationAndPlanningStyle, double delegationStyle,
                                         double perceivedProfessionalDemeanor, double overallWorkingExperience,
                                         String managerCompany, String managerTitle, String text,
                                         LocalDate workedFrom, LocalDate workedUntil,
                                         LocalDate managerRoleStart, LocalDate managerRoleEnd,
                                         DeclaredLocation declared, boolean datesHidden) {
        // COALESCE is not an option here: it cannot express "clear this column", which is exactly
        // what coarsening an exact pick has to do. Two statements, one intent each.
        String locationSql = declared == null ? "" : """
                    , declared_country = $23, declared_state = $24, declared_city = $25,
                      declared_precision = $26, company_location_id = $27,
                      declared_source = $28, declared_text = $29
                """;
        /*
          Appended last, so its index depends on whether the optional location block claimed
          $23-$27 before it. Computed rather than hard-coded, because getting it wrong writes
          somebody's city into a boolean column and the compiler cannot see it.
        */
        int datesHiddenIndex = declared == null ? 23 : 30;
        Tuple params = Tuple.of(
            overallRating, communicationStyle, perceivedApproachability,
            perceivedClarityOfExpectations, feedbackStyle, perceivedSupportiveness,
            decisionMakingStyle, organizationAndPlanningStyle, delegationStyle,
            perceivedProfessionalDemeanor, overallWorkingExperience,
            managerCompany, managerTitle, text, workedFrom, workedUntil,
            author, reviewId, managerId, callerId,
            managerRoleStart, managerRoleEnd);
        if (declared != null) {
            params.addString(declared.country()).addString(declared.state())
                  .addString(declared.city()).addString(declared.precision())
                  .addValue(declared.companyLocationId())
                  // Where the answer came from, and the words themselves when nothing
                  // corroborated it. Written here so a manual location survives an edit rather
                  // than quietly reverting to "picked from the corpus".
                  .addString(declared.source()).addString(declared.text());
        }
        // Last, so it lines up with datesHiddenIndex whichever branch ran above.
        params.addBoolean(datesHidden);
        return conn.preparedQuery("""
                UPDATE reviews SET
                    overall_rating = $1,
                    communication_style = $2, perceived_approachability = $3,
                    perceived_clarity_of_expectations = $4, feedback_style = $5,
                    perceived_supportiveness = $6, decision_making_style = $7,
                    organization_and_planning_style = $8, delegation_style = $9,
                    perceived_professional_demeanor = $10, overall_working_experience = $11,
                    manager_company = $12, manager_title = $13, text = $14,
                    worked_from = $15, worked_until = $16, author = $17,
                    manager_role_start = $21, manager_role_end = $22,
                    updated_at = now()
                """ + locationSql + ", dates_hidden = $" + datesHiddenIndex + """

                WHERE id = $18 AND manager_id = $19 AND user_id = $20
                RETURNING *
                """)
            .execute(params)
            .map(rows -> rows.iterator().hasNext()
                ? Optional.of(rows.iterator().next())
                : Optional.empty());
    }

    /**
     * The columns the location read model counts, for one review, inside a caller's transaction.
     *
     * <p>Read before an edit so the projection can subtract what the review used to contribute
     * before adding what it now does. Named explicitly rather than {@code SELECT *} - a projection
     * that silently picks up a new column is a projection whose arithmetic changed without anyone
     * deciding it should.
     */
    public Future<Optional<Row>> findForProjection(SqlClient conn, UUID reviewId) {
        return conn.preparedQuery("""
                SELECT overall_rating,
                       communication_style, perceived_approachability,
                       perceived_clarity_of_expectations, feedback_style,
                       perceived_supportiveness, decision_making_style,
                       organization_and_planning_style, delegation_style,
                       perceived_professional_demeanor, overall_working_experience,
                       declared_country, declared_state, declared_city, company_location_id
                FROM reviews WHERE id = $1
                """)
            .execute(Tuple.of(reviewId))
            .map(rows -> rows.iterator().hasNext()
                ? Optional.of(rows.iterator().next())
                : Optional.empty());
    }

    /**
     * The account that owns this rating, if any.
     *
     * <p>Empty means two different things and callers treat them the same way, correctly: the
     * rating does not exist, or it exists and has no owner.
     *
     * <p><b>{@code ofNullable}, not {@code of}.</b> It was {@code Optional.of(...)}, which throws
     * NullPointerException the moment the row exists with a NULL {@code user_id} - which is the
     * normal state of every anonymised rating, every rating the restoration sweep has brought
     * back, and now every unlinked one. So acting on one of those returned HTTP 500 where it
     * should have returned 404, and the stack trace blamed the repository rather than the missing
     * owner. Found by {@code UnlinkRatingIntegrationTest#theContributorCanNoLongerEditIt}, which
     * asks for the owner of a rating it has just unlinked.
     */
    public Future<Optional<UUID>> findOwnerUserId(UUID reviewId, long managerId) {
        return db.preparedQuery("SELECT user_id FROM reviews WHERE id = $1 AND manager_id = $2")
            .execute(Tuple.of(reviewId, managerId))
            .map(rows -> rows.iterator().hasNext()
                ? Optional.ofNullable(rows.iterator().next().getUUID("user_id"))
                : Optional.empty());
    }

    /**
     * Soft-deletes a review: hides it from public queries immediately, and after 3 days the review
     * resurfaces as anonymous via {@link #restoreExpiredDeletions()}.
     *
     * <p><b>"strips user_id immediately" was true and is no longer.</b> A LEGACY rating is still
     * severed here; a CLAIMED one keeps its contributor until the window expires, because the
     * claim tombstone cannot be written without the claim the rating points at. The detail is on
     * the overload below, where the SQL is. Corrected rather than left, because a one-line summary
     * that contradicts the statement underneath it is worse than no summary.
     */
    public Future<Void> delete(UUID reviewId, long managerId) {
        return delete(db, reviewId, managerId);
    }

    /**
     * As above, inside a caller's transaction - so the projection moves with the hide.
     *
     * <p><b>Also hides the working period.</b> {@code user_id} is nulled here and the row returns
     * after three days via {@link #restoreExpiredDeletions()}, anonymous. It used to return with
     * "Mar 2019 - Aug 2024" still on it, which on a manager with a handful of direct reports
     * identifies its author as precisely as a name would - and withdrawing is the one moment
     * somebody has actively asked to be disassociated from what they wrote.
     *
     * <p>Set here rather than in the restore sweep, for the same reason {@code user_id} is: the
     * decision belongs to the act of withdrawing, and a flag set at delete time travels with the
     * row however it later comes back.
     *
     * <p><b>A CLAIMED rating keeps its contributor through the window</b>, and only a legacy one
     * is severed here. That is rev 268's lifecycle: the pending row retains {@code user_id},
     * {@code claim_id}, {@code draft_token}, {@code role_basis} and its attribution, and
     * {@link #restoreExpiredDeletions} performs the severance and the basis transition when the
     * window expires. The row is hidden either way, so nothing is published by holding it; what it
     * buys is that one place owns the whole transition, including the claim tombstone, which
     * cannot be written without the claim the rating points at.
     */
    public Future<Void> delete(SqlClient conn, UUID reviewId, long managerId) {
        return conn.preparedQuery("""
                UPDATE reviews SET
                    deleted_at   = now(),
                    dates_hidden = TRUE,
                    -- A LEGACY rating is severed here, exactly as before: there is no claim, so
                    -- this is the whole of anonymisation and the decision belongs to the act of
                    -- withdrawing.
                    --
                    -- A CLAIMED rating KEEPS its contributor through the window, which is rev
                    -- 268's lifecycle (delete_review, "identity KEPT"). The row is invisible
                    -- either way, so nothing is published by holding it; what it buys is that the
                    -- claim can still be reached from the rating when the window expires, so the
                    -- tombstone, the severance and the basis transition all happen in one place
                    -- instead of half at each end.
                    user_id      = CASE WHEN role_basis = 'claimed' THEN user_id ELSE NULL END
                 WHERE id = $1 AND manager_id = $2
                """)
            .execute(Tuple.of(reviewId, managerId))
            .mapEmpty();
    }


    /**
     * Soft-deletes a rating its own author has just superseded, so that it never comes back.
     *
     * <p><b>Issue 37.</b> {@link #delete} sets no {@code deleted_reason}, because an author's
     * withdrawal has none - a reason means an administrator decided - and
     * {@link #restoreExpiredDeletions} restores exactly the rows that carry no reason. A replaced
     * original satisfied that predicate, so three days after any edit it returned: live,
     * anonymous, and counting toward the manager's average beside its own replacement. By then
     * {@code user_id} was gone, so nothing could tell the two rows came from one person.
     *
     * <p>{@code replaced_by_author} is what keeps it dead. The restoration predicate is not
     * relaxed, because it is the only thing separating a withdrawal from a moderator's removal.
     *
     * <p><b>Issue 38, and why the reason has to be set in THIS statement.</b>
     * {@code idx_reviews_author_manager_role_legacy} is unique on the author, manager, title and
     * employer of an indexed legacy rating and has no {@code deleted_at} predicate, so a
     * soft-deleted row keeps occupying its slot - deliberately, because a withdrawn row is coming
     * back in three days and the restoration sweep is one bulk UPDATE that would abort for its
     * whole batch on a collision. V111 narrows the index with {@code deleted_reason IS NULL}, so a
     * row that can never return leaves it. Setting the reason as part of the delete therefore
     * frees the slot before the replacement is inserted; setting it afterwards would be too late.
     *
     * <p><b>The claimed case, in the same statement because the fields are interdependent.</b>
     * {@code reviews_basis_matches_claim} is {@code (role_basis = 'claimed') = (claim_id IS NOT
     * NULL)}, so clearing the claim demands the basis move with it. A replaced original is never
     * coming back, so it takes the same anonymising transition restoration performs and keeps the
     * employment it was attributed to in {@code withdrawn_role_id}, which is the route a withdrawn
     * rating reaches its role by. No disposition handling is needed: a claim with no resolved role
     * cannot have a live rating, because {@code reviews_live_is_resolved} refuses one, so
     * {@code reviews_withdrawn_keeps_its_role} is already satisfied either way.
     *
     * <p><b>{@code role_exemption} is deliberately not set</b>, although rev 268's transition sets
     * it to {@code 'author_withdrawn'}. The column does not exist: it belongs to the S4
     * post-cutover enforcement block, which is unimplemented on purpose and must not run before
     * Phase 6 is authorised. Writing it here would mean adding that block early. When S4 lands,
     * this statement and the restoration sweep both gain the column together.
     *
     * <p>A legacy original keeps its basis and attribution untouched, which is every rating in
     * production today.
     *
     * @return true when exactly one row was superseded. False means the caller does not own it, it
     *         is already deleted, or it is not on this manager - and the caller must then abort
     *         rather than insert a replacement, or the author would lose both.
     */
    public Future<Boolean> deleteAsReplacedByAuthor(SqlClient conn, UUID reviewId, long managerId,
                                                    UUID ownerId) {
        return conn.preparedQuery("""
                UPDATE reviews r SET
                    deleted_at     = now(),
                    deleted_reason = 'replaced_by_author',
                    dates_hidden   = TRUE,
                    user_id        = NULL,
                    draft_token    = NULL,
                    role_required  = FALSE,
                    role_basis     = CASE WHEN r.claim_id IS NOT NULL
                                          THEN 'withdrawn' ELSE r.role_basis END,
                    withdrawn_role_id = CASE WHEN r.claim_id IS NOT NULL
                                             THEN (SELECT c.resolved_role_id FROM role_claims c
                                                    WHERE c.id = r.claim_id)
                                             ELSE r.withdrawn_role_id END,
                    attribution_basis = CASE
                        WHEN r.claim_id IS NULL THEN r.attribution_basis
                        WHEN (SELECT c.resolved_role_id FROM role_claims c
                               WHERE c.id = r.claim_id) IS NULL THEN 'unresolved'
                        ELSE 'withdrawn_role' END,
                    attributed_company_id = CASE WHEN r.claim_id IS NOT NULL
                                                 THEN NULL ELSE r.attributed_company_id END,
                    claim_id       = NULL
                 WHERE r.id = $1 AND r.manager_id = $2 AND r.user_id = $3
                   AND r.deleted_at IS NULL
                """)
            .execute(Tuple.of(reviewId, managerId, ownerId))
            .map(rs -> rs.rowCount() == 1);
    }

    /**
     * Locks one rating for a replacement, and reports who owns it.
     *
     * <p>{@code FOR UPDATE} is what makes two simultaneous replacements of the same rating safe:
     * the second waits, then finds {@code deleted_at} already set and
     * {@link #deleteAsReplacedByAuthor} matches no row, so it aborts with the original already
     * superseded by the first rather than superseding it twice and inserting two replacements.
     *
     * <p>It also settles the race with the restoration sweep. The sweep is a single UPDATE keyed
     * on {@code deleted_reason IS NULL}; blocked on this row it re-evaluates its predicate when
     * the lock lifts, by which point the reason is set, and skips it.
     */
    public Future<Optional<UUID>> lockForReplacement(SqlClient conn, UUID reviewId, long managerId) {
        return conn.preparedQuery(
                "SELECT user_id FROM reviews WHERE id = $1 AND manager_id = $2 "
              + "AND deleted_at IS NULL FOR UPDATE")
            .execute(Tuple.of(reviewId, managerId))
            .map(rows -> rows.iterator().hasNext()
                ? Optional.ofNullable(rows.iterator().next().getUUID("user_id"))
                : Optional.empty());
    }

    /**
     * Restores reviews whose 3-day soft-delete window has expired, making them anonymous.
     *
     * <p><b>A moderator's deletion is never restored.</b> This sweep exists for somebody who
     * withdrew their own rating and may change their mind, and it used to un-delete every row it
     * found. A review an admin removed as junk would therefore come back three days later - live,
     * anonymous, and counting toward the manager's average again - with nothing on the page to
     * show it had ever been actioned. The confidence debit would stand while the rating it was
     * for quietly returned.
     *
     * <p>{@code deleted_reason} is what separates the two. A reason means a person decided; no
     * reason means an author withdrew.
     */
    public Future<Integer> restoreExpiredDeletions() {
        // The eligibility predicate, written once and restated in every statement below, so a row
        // that stops qualifying between them - a replacement naming it, a moderator reaching it -
        // is skipped rather than half-transitioned.
        final String eligible = """
                 r.deleted_at IS NOT NULL
                 AND r.deleted_at < now() - INTERVAL '3 days'
                 AND r.deleted_reason IS NULL
                """;
        return ((io.vertx.sqlclient.Pool) db).withTransaction(tx ->
            // 1. THE CLAIM TOMBSTONE, marked HERE and not at withdrawal (V111).
            //    The claim keeps user_id and finalized_at and ends up pointing at no rating:
            //    a finalized, owned, non-duplicate claim with no rating. That shape is not
            //    corruption, it is the tombstone, and it is what stops the same contributor
            //    rating that employment twice. Revival clears it.
            tx.preparedQuery("""
                    UPDATE role_claims c SET withdrawn_at = now()
                      FROM reviews r
                     WHERE r.claim_id = c.id
                       AND r.role_basis = 'claimed'
                       AND c.withdrawn_at IS NULL
                       AND""" + eligible + """
                    RETURNING c.resolved_role_id
                    """)
                .execute()
                /*
                  1a. THE EMPLOYMENT THAT CLAIM WAS GROUNDING, RECOMPUTED HERE.

                  A withdrawn claim is not evidence: the tombstone exists to stop the same
                  contributor rating that employment twice and to keep the audit trail, not to go
                  on asserting on their behalf after they withdrew. EmploymentStatusResolver
                  excludes it for that reason.

                  Excluding it from the derivation is only half of the rule. The other half is
                  that the derivation has to be RE-RUN when eligibility changes, or the role keeps
                  the answer the claim gave it: an 'ongoing' status whose status_claim_id points at
                  a claim that is no longer allowed to ground anything, sitting there until some
                  unrelated acceptance or correction happens to touch the same role. That is a
                  stale assertion about somebody's present employment, which is the one thing this
                  model exists to avoid.

                  In THIS transaction, with the tombstone, because the two are one change. If the
                  recompute fails the withdrawal does not happen either.

                  Resolving may legitimately find the role still 'ongoing': another contributor's
                  claim can assert the same thing, and then the status stands on that one instead
                  and records a new evidence pointer. It may also find 'ended' from the record, or
                  nothing at all, in which case the role reads unknown.
                */
                .compose(tombstoned -> {
                    java.util.LinkedHashSet<Long> grounded = new java.util.LinkedHashSet<>();
                    for (Row row : tombstoned) {
                        Long roleId = row.getLong("resolved_role_id");
                        if (roleId != null) grounded.add(roleId);
                    }
                    Future<Void> recompute = Future.succeededFuture();
                    for (Long roleId : grounded) {
                        recompute = recompute.compose(
                            v -> EmploymentStatusResolver.resolveRole(tx, roleId));
                    }
                    return recompute;
                })
                // 2. THE CAPTURED DRAFT THAT BECAME THIS RATING.
                //    captured_drafts carries user_id AND resolved_id, which is a contributor
                //    identity in the same row as a rating id - the exact shape the lifecycle
                //    forbids, and the one execution caught once already. The publication path
                //    closes it at publication time (forgetSubmitter); this closes it for a rating
                //    that reached a draft row by any other route before being anonymised.
                .compose(v -> tx.preparedQuery("""
                        UPDATE captured_drafts d SET user_id = NULL
                          FROM reviews r
                         WHERE d.resolved_id = r.id
                           AND d.user_id IS NOT NULL
                           AND""" + eligible)
                    .execute())
                // 3. THE ANONYMISATION AND BASIS TRANSITION that withdrawal no longer performs.
                //
                //    A LEGACY rating has no claim, so severing user_id is the whole of it and
                //    every other arm is a no-op: that is every rating in production today.
                //
                //    A CLAIMED rating loses its claim, and the basis has to move with it because
                //    reviews_basis_matches_claim is (role_basis = 'claimed') = (claim_id IS NOT
                //    NULL). It keeps the employment it was attributed to in withdrawn_role_id,
                //    which is the second route a rating reaches its role by - the one
                //    ModerationService and the merge both traverse precisely because a withdrawn
                //    rating has no claim_id.
                //
                //    After this the rating is anonymous and unlinkable: no user_id, no claim_id,
                //    no draft_token, and its period withheld. What it keeps is the manager, their
                //    title, their employer and the workplace - facts about the SUBJECT, which
                //    stay public, because hiding them would conceal the employment record the
                //    redesign exists to build.
                //
                //    role_exemption is not set, although rev 268's transition sets it: that
                //    column belongs to the S4 post-cutover block, which is unimplemented on
                //    purpose and must not run before Phase 6.
                .compose(v -> tx.preparedQuery("""
                        UPDATE reviews r SET
                            deleted_at   = NULL,
                            dates_hidden = TRUE,
                            user_id      = NULL,
                            draft_token  = NULL,
                            role_required = FALSE,
                            role_basis   = CASE WHEN r.claim_id IS NOT NULL
                                                THEN 'withdrawn' ELSE r.role_basis END,
                            withdrawn_role_id = CASE WHEN r.claim_id IS NOT NULL
                                                     THEN (SELECT c.resolved_role_id
                                                             FROM role_claims c
                                                            WHERE c.id = r.claim_id)
                                                     ELSE r.withdrawn_role_id END,
                            attribution_basis = CASE
                                WHEN r.claim_id IS NULL THEN r.attribution_basis
                                WHEN (SELECT c.resolved_role_id FROM role_claims c
                                       WHERE c.id = r.claim_id) IS NULL THEN 'unresolved'
                                ELSE 'withdrawn_role' END,
                            attributed_company_id = CASE WHEN r.claim_id IS NOT NULL
                                                         THEN NULL
                                                         ELSE r.attributed_company_id END,
                            claim_id     = NULL
                         WHERE""" + eligible + """
                        RETURNING r.id, r.role_basis
                        """)
                    .execute())
                .compose(restored -> {
                    java.util.List<UUID> all       = new java.util.ArrayList<>();
                    java.util.List<UUID> withdrawn = new java.util.ArrayList<>();
                    for (Row row : restored) {
                        all.add(row.getUUID("id"));
                        if ("withdrawn".equals(row.getString("role_basis"))) {
                            withdrawn.add(row.getUUID("id"));
                        }
                    }
                    int n = restored.rowCount();
                    if (withdrawn.isEmpty()) return resyncLocations(tx, all).map(n);
                    /*
                      A RESTORED RATING MUST NOT BECOME PUBLICLY ELIGIBLE BECAUSE IT WAS RESTORED.

                      Its employment may have been rejected, or may still only be proposed, while
                      the rating was hidden. rating_role_is_publishable is asked AFTER the
                      transition on purpose: before it, the row still has a claim and the function
                      answers the claimed question - claim resolved, role accepted, no blocking
                      conflict citing the claim. A withdrawn rating has no claim, so the question
                      is only whether the role it kept is accepted, and those two answers differ
                      exactly when a conflict cited the claim that no longer exists.

                      disposition, live_since and gate_eligible move together because
                      reviews_state_coherent requires it: 'live' demands a live_since, and
                      anything else demands none and no gate eligibility.

                      reviews_live_is_resolved is DEFERRABLE INITIALLY DEFERRED, which is what
                      makes the intermediate state legal and this statement's correctness
                      checkable: get it wrong and the COMMIT fails rather than publishing a rating
                      against an employment nobody accepted.
                    */
                    return tx.preparedQuery("""
                            UPDATE reviews SET
                                disposition   = 'held',
                                live_since    = NULL,
                                gate_eligible = FALSE
                             WHERE id = ANY($1)
                               AND disposition = 'live'
                               AND NOT rating_role_is_publishable(id)
                            """)
                        .execute(Tuple.of(withdrawn.toArray(new UUID[0])))
                        /*
                          THE LOCATION PROJECTION, AFTER the hold-back and not before it.

                          A rating held back above is not public, so it must not count, and
                          contributionOf only gives the right answer once the row has reached its
                          final state. Resyncing first would have added every restored rating and
                          then left the held ones in the figures.
                        */
                        .compose(held -> resyncLocations(tx, all))
                        .map(v -> n);
                }));
    }

    /**
     * Puts restored ratings back into the manager location read model.
     *
     * <p><b>This is the half the sweep was missing.</b> A withdrawal hides the rating and removes
     * its contribution from {@code manager_location_stats_live}; the restore brought the rating
     * back to publication three days later and never added the contribution back. Nothing else
     * recomputes that table on a schedule, so the figures stayed permanently short, silently, for
     * every rating anybody ever withdrew and left alone.
     *
     * <p>It was not noticed because a SECOND, dead implementation of this sweep did do the resync,
     * and the only test covering the behaviour called that one. Deleting the duplicate is what
     * exposed it.
     *
     * <p>{@code Optional.empty()} as the "before" state is correct rather than convenient: the
     * rating was out of the projection while it was hidden, so it contributes nothing to subtract
     * and is added back at whatever it now is. Same transaction as the restore, because a
     * projection updated outside the mutation's transaction is a projection that drifts.
     */
    private static Future<Void> resyncLocations(io.vertx.sqlclient.SqlClient tx,
                                                java.util.List<UUID> reviewIds) {
        if (reviewIds.isEmpty()) return Future.succeededFuture();
        LocationStatsProjector projector = new LocationStatsProjector();
        Future<Void> chain = Future.succeededFuture();
        for (UUID id : reviewIds) {
            chain = chain.compose(v -> projector.resyncManagerReview(tx, id, Optional.empty()));
        }
        return chain;
    }

    /**
     * The moderation queue: recent ratings, newest first, with the context needed to judge one.
     *
     * <p>Built for the drive-by-unlock shape - a brand-new account rating a manager it never
     * searched for, purely to get past the contribution gate. Spotting that needs more than the
     * rating itself, so this carries the author's standing and how many ratings they have ever
     * written; a first-ever contribution from a fresh account reads very differently from the
     * fiftieth.
     *
     * <p>Deleted rows are excluded but HELD ones are not: a held rating is precisely the thing an
     * admin has been asked to look at.
     */
    public Future<RowSet<Row>> listRecentForModeration(int limit, int offset) {
        return db.preparedQuery("""
                SELECT r.id, r.overall_rating, r.created_at, r.disposition,
                       r.author, r.author_confidence, r.gate_eligible,
                       r.manager_id, r.manager_company, r.manager_title,
                       m.name AS manager_name, m.slug AS manager_slug,
                       c.slug AS company_slug,
                       u.confidence AS author_confidence_now,
                       (SELECT COUNT(*) FROM reviews prior
                         WHERE prior.user_id = r.user_id AND prior.deleted_at IS NULL)
                           AS author_total_ratings
                  FROM reviews r
                  JOIN managers m  ON m.id = r.manager_id
                  LEFT JOIN companies c ON c.id = m.company_id
                  LEFT JOIN users u     ON u.id = r.user_id
                 WHERE r.deleted_at IS NULL
                 ORDER BY r.created_at DESC
                 LIMIT $1 OFFSET $2
                """)
            .execute(Tuple.of(limit, offset));
    }

    /** How many ratings the moderation queue can page through. */
    public Future<Long> countForModeration() {
        return db.preparedQuery("SELECT COUNT(*) FROM reviews WHERE deleted_at IS NULL")
            .execute()
            .map(rows -> rows.iterator().next().getLong(0));
    }

    /**
     * Who wrote a rating and which manager it is on, before it is deleted.
     *
     * <p>Read first because the deletion itself cannot tell us afterwards: an author's own
     * withdrawal clears {@code user_id}, and the manager's average has to be recomputed against
     * the right manager once the row is gone.
     */
    public Future<Optional<Row>> findAuthorAndManager(UUID reviewId) {
        return db.preparedQuery(
                "SELECT user_id, manager_id, author_confidence FROM reviews "
              + "WHERE id = $1 AND deleted_at IS NULL")
            .execute(Tuple.of(reviewId))
            .map(rs -> rs.iterator().hasNext() ? Optional.of(rs.iterator().next()) : Optional.empty());
    }

    /**
     * A moderator removes a rating, recording why and who.
     *
     * <p>Deliberately NOT {@link #delete(UUID, long)}: that one clears {@code user_id}, because a
     * person withdrawing their own rating is entitled to take their name off it. Doing that here
     * would destroy the only link to the account being penalised, and with it any way to answer
     * "whose was this?" when the debit is questioned later.
     *
     * <p>Returns whether a row was actually hit, so a double-submitted delete cannot be reported
     * as a second successful moderation - and cannot debit the author twice.
     */
    public Future<Boolean> adminDelete(UUID reviewId, String reason, UUID adminUserId) {
        return db.preparedQuery(
                "UPDATE reviews SET deleted_at = now(), deleted_reason = $2, deleted_by = $3 "
              + "WHERE id = $1 AND deleted_at IS NULL")
            .execute(Tuple.of(reviewId, reason, adminUserId))
            .map(rs -> rs.rowCount() > 0);
    }

    /** Records that a user deleted a review for a manager (for the 30-day re-review cooldown). */
    public Future<Void> recordDeletion(UUID userId, long managerId) {
        return db.preparedQuery("INSERT INTO review_deletions (user_id, manager_id) VALUES ($1, $2)")
            .execute(Tuple.of(userId, managerId))
            .mapEmpty();
    }

    /**
     * Returns the most recent deletion timestamp for this user+manager pair within the last 30 days,
     * or empty if none exists (i.e. no active cooldown).
     */
    public Future<Optional<java.time.OffsetDateTime>> findRecentDeletion(UUID userId, long managerId) {
        return db.preparedQuery("""
                SELECT deleted_at FROM review_deletions
                WHERE user_id = $1 AND manager_id = $2
                  -- Bound, not written out: the cooldown is one number, and it lives in
                  -- SubmissionLimits. It used to appear here and again in the caller's Java.
                  AND deleted_at > now() - make_interval(days => $3)
                ORDER BY deleted_at DESC
                LIMIT 1
                """)
            .execute(Tuple.of(userId, managerId, org.werkpages.service.SubmissionLimits.COOLDOWN_DAYS))
            .map(rows -> {
                if (!rows.iterator().hasNext()) return Optional.empty();
                return Optional.of(rows.iterator().next().getOffsetDateTime("deleted_at"));
            });
    }

    /** Moves reviews from one manager to another, skipping users who already reviewed keepId. */
    public Future<Integer> moveToManager(long fromManagerId, long toManagerId) {
        // Skip seed reviews (weight = TRUE) when the target already has one —
        // idx_one_seed_per_manager allows only one seed per manager. The leftover
        // seed on the source is cleaned up by the subsequent deleteByManager call.
        // Skip only true role duplicates (same user + same manager_company + same manager_title
        // already exists on the target). Blocking on user_id alone was wrong — a user who
        // reviewed the same manager at two different companies/roles should have both reviews
        // preserved after a merge.
        return db.preparedQuery("""
                UPDATE reviews SET manager_id = $1
                WHERE manager_id = $2
                  AND deleted_at IS NULL
                  AND (weight = FALSE OR NOT EXISTS (
                      SELECT 1 FROM reviews WHERE manager_id = $1 AND weight = TRUE
                  ))
                  AND NOT EXISTS (
                      SELECT 1 FROM reviews t
                      WHERE t.manager_id = $1
                        AND t.user_id IS NOT NULL
                        AND t.user_id = reviews.user_id
                        AND LOWER(TRIM(t.manager_company)) = LOWER(TRIM(reviews.manager_company))
                        AND LOWER(TRIM(t.manager_title))   = LOWER(TRIM(reviews.manager_title))
                  )
                """)
            .execute(Tuple.of(toManagerId, fromManagerId))
            .map(RowSet::rowCount);
    }

    public Future<Void> deleteByManager(long managerId) {
        return db.preparedQuery("DELETE FROM reviews WHERE manager_id = $1")
            .execute(Tuple.of(managerId))
            .mapEmpty();
    }

    private static final String[] SEED_ADJ    = {
        "Brave", "Swift", "Bold", "Calm", "Keen", "Wise", "Fair", "Kind",
        "Sharp", "Quiet", "Clear", "Warm", "Cool", "Bright", "Loyal"
    };
    private static final String[] SEED_ANIMAL = {
        "Falcon", "Tiger", "Eagle", "Wolf", "Bison", "Crane", "Lynx",
        "Otter", "Raven", "Gecko", "Heron", "Panda", "Finch", "Moose"
    };

    /** Inserts a system-generated placeholder review for a newly created ghost manager. */
    public Future<Row> createSeedReview(long managerId, String managerCompany, String managerTitle) {
        Random rng = new Random();
        // Target overall in 3.5–4.9 range; each category must be a whole number (1–5)
        // matching what the star-rating UI produces.
        double target = 3.5 + rng.nextDouble() * 1.4;
        int[] cats = new int[10];
        for (int i = 0; i < 10; i++) {
            double v = target + (rng.nextDouble() - 0.5) * 2;
            cats[i] = Math.min(5, Math.max(3, (int) Math.round(v)));
        }
        // overall_rating mirrors how real reviews work: average of the 10 categories
        double overall = Math.round(
            java.util.Arrays.stream(cats).average().orElse(4.0) * 10.0) / 10.0;
        // At least 1 day ago (never today), random time-of-day so it doesn't always land at midnight
        int daysAgo              = rng.nextInt(179) + 1;
        OffsetDateTime createdAt = LocalDate.now()
            .minusDays(daysAgo)
            .atTime(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60))
            .atOffset(java.time.ZoneOffset.UTC);
        LocalDate workedFrom = createdAt.toLocalDate().minusMonths(12 + rng.nextInt(24));
        String author = SEED_ADJ[rng.nextInt(SEED_ADJ.length)]
            + SEED_ANIMAL[rng.nextInt(SEED_ANIMAL.length)]
            + (10 + rng.nextInt(90));

        return db.preparedQuery("""
                INSERT INTO reviews (
                    manager_id, user_id, author, overall_rating,
                    communication_style, perceived_approachability, perceived_clarity_of_expectations,
                    feedback_style, perceived_supportiveness, decision_making_style,
                    organization_and_planning_style, delegation_style, perceived_professional_demeanor,
                    overall_working_experience, manager_company, manager_title,
                    worked_from, verified, helpful_count, weight,
                    created_at, updated_at, origin
                )
                VALUES ($1, NULL, $2, $3,
                        $4, $5, $6, $7, $8, $9, $10, $11, $12, $13,
                        $14, $15, $16,
                        true, 0, true,
                        $17, $17,
                        -- A NEW SEED IS A PLATFORM EXAMPLE, marked at insert.
                        -- Without this it would take the column default 'contributor' (V106) and
                        -- be counted as a genuine rating by recalculate()/ReviewSql.genuine(),
                        -- which excludes examples by origin. The V106 backfill only classified
                        -- EXISTING seeds; this keeps every future one classified too.
                        'platform_example')
                RETURNING *
                """)
            .execute(Tuple.of(
                managerId, author, overall,
                cats[0], cats[1], cats[2], cats[3], cats[4],
                cats[5], cats[6], cats[7], cats[8], cats[9],
                managerCompany, managerTitle, workedFrom, createdAt
            ))
            .map(rows -> rows.iterator().next());
    }

    /**
     * Starts the placeholder's 14-day countdown, once.
     *
     * <p>{@code AND weight_expires_on IS NULL} is the whole point of this clause. Without it every
     * subsequent real review re-ran this UPDATE and pushed the expiry out another fortnight, so a
     * manager receiving a review even occasionally kept its placeholder <em>forever</em> - the
     * countdown restarted before it could ever finish. The clock is meant to start when the first
     * real review arrives and then run down regardless of what else happens.
     *
     * <p><b>No submission path calls this any more, and that is the established lifecycle rather
     * than an oversight.</b> A generated example exists to show what a profile looks like while
     * nobody has rated the manager; the moment a genuine rating lands, {@code retireExampleRating}
     * deletes it outright. There is nothing left for a countdown to do, and an example is outside
     * every statistic by provenance from the instant it is written, so no clock gates anything.
     * The method and the column remain the only way to start the LEGACY countdown, which still
     * governs the one row shape that predates provenance: {@code weight = TRUE} with
     * {@code origin = 'contributor'}. V108 reclassifies every such row, so after it has run this
     * has no work in production either.
     *
     */
    public Future<Void> scheduleSeedExpiry(long managerId) {
        return db.preparedQuery(
                "UPDATE reviews SET weight_expires_on = now() + INTERVAL '14 days' "
              + "WHERE manager_id = $1 AND weight = TRUE AND weight_expires_on IS NULL")
            .execute(Tuple.of(managerId))
            .mapEmpty();
    }

    /**
     * Deletes placeholder reviews whose countdown has run out.
     *
     * <p>Expiry already removed them from the reviews list and from the cached rating, so this
     * changes no number anybody sees - it removes the row itself. Until now nothing ever did:
     * "expired" meant ignored-everywhere-but-still-present, and the placeholders accumulated in
     * the table indefinitely.
     *
     * <p><b>{@code user_id IS NULL} is a deliberate second lock on the door.</b> A placeholder is
     * defined by {@code weight = TRUE}, and that alone is sufficient: the column is
     * {@code NOT NULL DEFAULT FALSE}, the real review INSERT never names it, no UPDATE anywhere
     * sets it, and both the generator and the V33 backfill write {@code user_id = NULL}. So a
     * real review cannot carry it. But this statement deletes rows in bulk and unattended, and if
     * that invariant were ever broken by a migration or a manual fix, the cost would be somebody's
     * real review disappearing with nothing to recover it from. The guard makes such a row survive
     * instead. V36 states the same pair as the definition of a seed, and the other seed deletes in
     * this codebase already pair them.
     *
     * <p>Must run <em>after</em> the expired-weight recalculation in the same sweep. That query
     * finds managers by {@code EXISTS (expired placeholder)}, so deleting first would hide every
     * manager whose cached count had not yet caught up, and their figures would stay wrong with
     * nothing left to point at the problem.
     *
     * <p><b>What can still be here to delete, after V108.</b> V108 installs a BEFORE INSERT
     * trigger that classifies any weighted authorless row as {@code platform_example}, so an
     * INSERT can no longer create a row this statement would take. Two things still can: a row
     * written before V108 ran, and an UPDATE, which the trigger does not see. This is therefore a
     * backstop rather than routine housekeeping, and it is deliberately left as narrow as it was.
     * Broadening it to "any unclassified placeholder" would make it delete rows whose countdown
     * nothing ever started, which is every legacy placeholder in the table.
     *
     */
    public Future<Integer> deleteExpiredSeedReviews() {
        return db.preparedQuery(
                "DELETE FROM reviews WHERE weight = TRUE AND user_id IS NULL "
              // Examples are retained as demonstrations (Part 3); the expiry sweep must not reap
              // them. All current seeds are origin='platform_example', so this now deletes
              // nothing in practice, but the predicate states the rule rather than relying on it.
              + "AND origin <> 'platform_example' "
              + "AND weight_expires_on IS NOT NULL AND weight_expires_on <= CURRENT_DATE")
            .execute()
            .map(RowSet::rowCount);
    }

    /**
     * Removes a manager's placeholder, called the moment a genuine rating lands on them.
     *
     * <p><b>{@code user_id IS NULL} is a deliberate second lock on the door</b>, for the same
     * reason {@link #deleteExpiredSeedReviews} carries it and stated it. A placeholder is defined
     * by {@code weight = TRUE} and that alone is sufficient today: the column is
     * {@code NOT NULL DEFAULT FALSE}, the real review INSERT never names it, no UPDATE anywhere
     * sets it, and both the generator and the V33 backfill write {@code user_id = NULL}. The pair
     * is here because this statement now runs on <em>every</em> rating submission rather than
     * occasionally, so if that invariant were ever broken by a migration or a manual fix the cost
     * would be somebody's real rating deleted by the act of somebody else rating the same manager.
     * The guard makes such a row survive instead. That sibling method's javadoc claimed "the other
     * seed deletes in this codebase already pair them"; this one did not, and now does.
     *
     * <p>Deliberately NOT restricted to {@code origin = 'platform_example'}. Legacy placeholders
     * predate that column's values and are still placeholders, and both callers that preceded this
     * one spoke of deleting "any legacy seed".
     */
    /**
     * Deletes a manager's platform example, and reports whether there was one to delete.
     *
     * <p><b>The row count is the return value, and it is load-bearing.</b> This used to
     * {@code mapEmpty()}, which threw the count away, so the caller could not tell a real
     * retirement from a no-op and recalculated either way. The ordinary submission is to a manager
     * holding no placeholder at all, so that meant recomputing the manager's average twice, and
     * firing the company_stats_live trigger twice, on the hottest write path in the product, for a
     * row that was not there. Caught by {@code ManagerServiceValidationTest}, which asserts the
     * recalculation happens once and said TooManyActualInvocations.
     *
     * <p>Still a single statement, so the answer and the deletion cannot disagree: a second query
     * asking "was there a seed" would be a different transaction's answer to a different question.
     */
    public Future<Boolean> deleteSeedReview(long managerId) {
        return db.preparedQuery(
                "DELETE FROM reviews WHERE manager_id = $1 AND weight = TRUE AND user_id IS NULL")
            .execute(Tuple.of(managerId))
            .map(rows -> rows.rowCount() > 0);
    }

    public Future<Void> deleteByDraftToken(UUID draftToken) {
        return db.preparedQuery("DELETE FROM reviews WHERE draft_token = $1 AND user_id IS NULL")
            .execute(Tuple.of(draftToken))
            .mapEmpty();
    }

    /**
     * Returns the single most current review for a manager: a review with
     * {@code worked_until IS NULL} (still working there) takes precedence;
     * otherwise the review with the latest {@code worked_from} is returned.
     * Returns null via the future if no reviews exist.
     */
    public Future<Row> findMostCurrentReviewForManager(long managerId) {
        return db.preparedQuery("""
                SELECT id, manager_company, manager_title, worked_from, worked_until
                -- Live only, because this drives the manager's displayed company, title and logo.
                -- A rating being withheld pending proof must not rewrite what the public profile
                -- says somebody's current role is.
                FROM reviews r
                WHERE
                """ + ReviewSql.live("r") + """
                  AND manager_id = $1
                ORDER BY
                    CASE WHEN worked_until IS NULL THEN 0 ELSE 1 END,
                    worked_from DESC
                LIMIT 1
                """)
            .execute(Tuple.of(managerId))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * UNLINK: sever a contributor from their rating, permanently, without unpublishing it.
     *
     * <h2>Why this is not {@link #delete}</h2>
     *
     * <p>Withdrawal hides the rating and {@link #restoreExpiredDeletions} brings it back anonymous
     * three days later. Unlinking is the opposite shape: the rating <b>never leaves
     * publication</b> and the severance happens at once. The scores keep counting toward the
     * manager's average throughout - there is no three-day dip, no republication event, and
     * nothing for the restoration sweep to do.
     *
     * <h2>The end state is the sweep's end state</h2>
     *
     * <p>Deliberately the same column-for-column transition {@code restoreExpiredDeletions}
     * performs, because it is the same destination: no {@code user_id}, no {@code claim_id}, no
     * {@code draft_token}, period withheld, the claim tombstoned, and the attribution basis moved
     * to {@code withdrawn_role} or {@code unresolved} as the claim's resolution dictates. Writing
     * a second, subtly different severance is how the two drift apart, and the one that drifted
     * would be the one nobody tested.
     *
     * <p>What it keeps is what that transition keeps: the manager, the title, the employer and the
     * workplace. Those are facts about the SUBJECT and stay public, because hiding them would
     * conceal the employment record the redesign exists to build.
     *
     * <h2>Concurrency and repetition</h2>
     *
     * <p>{@code AND r.user_id = $3} is the whole guard. Two simultaneous unlinks race for one row:
     * the first severs it, the second matches nothing and reports {@code false}. A repeat request
     * from a contributor who pressed twice behaves identically. No lock, no read-then-write, and
     * no window in which both can succeed - because after the first commit there is no row with
     * that owner to find.
     *
     * <p>The participation record is written in the SAME transaction, before the severance, so the
     * duplicate-prevention fact can never be lost to a failure between the two. Written with
     * {@code ON CONFLICT} so it is idempotent and so a {@code gate_eligible} that was already true
     * is never downgraded.
     *
     * @return true when this call performed the severance; false when the row was not theirs, did
     *         not exist, or had already been unlinked
     */
    public Future<Boolean> unlinkByOwner(SqlClient conn, UUID reviewId, long managerId, UUID userId) {
        /*
          1. THE PARTICIPATION RECORD FIRST.

          It outlives the rating's ownership and is what stops this account rating this manager
          again. Taking gate_eligible from the rating itself means a held or rejected contribution
          does not buy profile access, matching what the live gate query already decided.
        */
        return conn.preparedQuery("""
                INSERT INTO rating_participation (user_id, subject_type, subject_id,
                                                  gate_eligible, unlinked_at)
                SELECT r.user_id, 'manager', r.manager_id,
                       r.gate_eligible AND r.disposition = 'live' AND r.deleted_at IS NULL,
                       now()
                  FROM reviews r
                 WHERE r.id = $1 AND r.manager_id = $2 AND r.user_id = $3
                ON CONFLICT (user_id, subject_type, subject_id) DO UPDATE
                   SET gate_eligible = rating_participation.gate_eligible OR excluded.gate_eligible,
                       -- First relinquishment wins; a second unlink on the same subject must not
                       -- move the date it already recorded.
                       unlinked_at   = COALESCE(rating_participation.unlinked_at, excluded.unlinked_at)
                """)
            .execute(Tuple.of(reviewId, managerId, userId))
            // 2. THE CLAIM TOMBSTONE, before the claim_id is cleared - it cannot be written once
            //    the rating no longer points at the claim. Same ordering the sweep uses, and for
            //    the same reason.
            .compose(v -> conn.preparedQuery("""
                    UPDATE role_claims c SET withdrawn_at = now()
                      FROM reviews r
                     WHERE r.claim_id = c.id
                       AND r.role_basis = 'claimed'
                       AND r.id = $1 AND r.manager_id = $2 AND r.user_id = $3
                       AND c.withdrawn_at IS NULL
                    """).execute(Tuple.of(reviewId, managerId, userId)))
            // 3. The captured draft, which carries user_id AND resolved_id and would otherwise
            //    recover the author of the rating it resolved to.
            .compose(v -> conn.preparedQuery("""
                    UPDATE captured_drafts d SET user_id = NULL
                      FROM reviews r
                     WHERE d.resolved_id = r.id
                       AND d.user_id IS NOT NULL
                       AND r.id = $1 AND r.manager_id = $2 AND r.user_id = $3
                    """).execute(Tuple.of(reviewId, managerId, userId)))
            // 4. The severance itself.
            //
            //    role_exemption is NOT set, although rev 268's transition sets it: that column
            //    belongs to the S4 post-cutover block, which is unimplemented on purpose and must
            //    not run before Phase 6.
            .compose(v -> conn.preparedQuery("""
                    UPDATE reviews r SET
                        unlinked_at  = now(),
                        dates_hidden = TRUE,
                        user_id      = NULL,
                        draft_token  = NULL,
                        role_required = FALSE,
                        role_basis   = CASE WHEN r.claim_id IS NOT NULL
                                            THEN 'withdrawn' ELSE r.role_basis END,
                        withdrawn_role_id = CASE WHEN r.claim_id IS NOT NULL
                                                 THEN (SELECT c.resolved_role_id
                                                         FROM role_claims c
                                                        WHERE c.id = r.claim_id)
                                                 ELSE r.withdrawn_role_id END,
                        attribution_basis = CASE
                            WHEN r.claim_id IS NULL THEN r.attribution_basis
                            WHEN (SELECT c.resolved_role_id FROM role_claims c
                                   WHERE c.id = r.claim_id) IS NULL THEN 'unresolved'
                            ELSE 'withdrawn_role' END,
                        attributed_company_id = CASE WHEN r.claim_id IS NOT NULL
                                                     THEN NULL
                                                     ELSE r.attributed_company_id END,
                        claim_id     = NULL
                     WHERE r.id = $1 AND r.manager_id = $2 AND r.user_id = $3
                       AND r.origin = 'contributor'
                    """).execute(Tuple.of(reviewId, managerId, userId)))
            .map(rows -> rows.rowCount() > 0);
    }

    /**
     * Has this account RELINQUISHED its claim on this manager, so it may never rate them again?
     *
     * <p>Deliberately not "has it ever rated them": Rev 268 allows two ratings of one subject, for
     * a contributor with two separate employments under one manager. Only an unlink forfeits that.
     */
    public Future<Boolean> hasRelinquishedManager(SqlClient conn, UUID userId, long managerId) {
        return conn.preparedQuery("""
                SELECT EXISTS(SELECT 1 FROM rating_participation p
                               WHERE p.user_id = $1 AND p.subject_type = 'manager'
                                 AND p.subject_id = $2 AND p.unlinked_at IS NOT NULL) AS rated
                """)
            .execute(Tuple.of(userId, managerId))
            .map(rows -> rows.iterator().next().getBoolean("rated"));
    }
}
