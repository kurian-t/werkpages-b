package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;

/**
 * Every figure the Analytics Readiness dashboard rests on.
 *
 * <p>The design is {@code /home/noragrats/b2-verification/DESIGN_ANALYTICS_READINESS.md}. Read its
 * section 4 before changing anything here that counts contributors.
 *
 * <h2>One definition of eligible feedback, and it is not this class's</h2>
 *
 * <p>{@link ReviewSql#genuine} is the definition. Every query below filters on it and on nothing
 * else, so a change to what counts as genuine employee feedback changes this dashboard with
 * everything else rather than leaving it behind. There is no second predicate here, no local
 * variation, and no "almost genuine".
 *
 * <p><b>This class deliberately does NOT read the location read models.</b> They decide membership
 * with {@code weight = FALSE} rather than {@code origin = 'contributor'}, which is a second rule for
 * one question (see the design's section 5). Reading them would make every figure on this dashboard
 * depend on that divergence being harmless. Geography is therefore computed from the rating's own
 * {@code declared_country}, which is the employment-correct value anyway: a contribution snapshots
 * its own location.
 *
 * <h2>Attribution is the database's answer, not this class's</h2>
 *
 * <p>{@code rating_employment_company} (V101) resolves which employer a rating was about. Ratings
 * whose {@code attribution_basis} is {@code unresolved} or {@code none} resolve to NULL and belong
 * to no company's figure, by design. They are counted and surfaced as unattributable rather than
 * quietly dropped by a join, because for a commercial readiness assessment the volume of
 * unattributable feedback is one of the most important numbers on the page.
 *
 * <h2>Read-only</h2>
 *
 * <p>Everything except {@link #writeSnapshotRows}, {@link #publishSnapshot} and the two
 * configuration writers is a read. Nothing here maintains a projection of current state: current
 * figures are live queries, which is the first rung of the section 21 escalation path and the right
 * one for a surface a handful of admins read.
 */
public class AnalyticsReadinessRepository {

    private final SqlClient db;

    public AnalyticsReadinessRepository(SqlClient db) {
        this.db = db;
    }

    // ── the cohort kinds ──────────────────────────────────────────────────────

    /**
     * The cohort kinds a figure can be grouped by, with the expression that produces the key.
     *
     * <p>A closed enum, and the grouping expression is a compile-time constant on each member.
     * Nothing a caller sends ever reaches the SQL text: a request names a member or it is refused.
     */
    public enum Dimension {
        PLATFORM    ("platform",    "'platform'",         "'Platform'::text",        "Platform"),
        INDUSTRY    ("industry",    "k.industry",         "min(k.industry)",         "Industry"),
        COMPANY     ("company",     "k.company_id::text", "min(k.company_name)",     "Company"),
        COUNTRY     ("country",     "k.declared_country", "min(k.declared_country)", "Country"),
        ROLE_FAMILY ("role_family", "k.role_family",      "min(k.role_family)",      "Job family"),
        SENIORITY   ("seniority",   "k.seniority",        "min(k.seniority)",        "Seniority");

        public final String key;
        /**
         * The SQL expression yielding this cohort's key. A constant, never built from input.
         *
         * <p>It names {@code k}, the CLASSIFIED cte, not {@code e}. Every query that groups by a
         * dimension groups over {@code k}, which carries the eligible columns plus the industry,
         * family and seniority the classification join adds. Naming {@code e} or {@code c} here
         * compiles fine and fails at runtime with "missing FROM-clause entry".
         */
        public final String expr;
        /**
         * The SQL expression yielding the cohort's HUMAN name, evaluated beside the key.
         *
         * <p><b>Why a company cohort needs one and an industry cohort does not.</b> Every other
         * dimension groups by the thing it is named after, so the key reads as itself: the
         * industry cohort's key is {@code retail}. A company has to group by {@code company_id},
         * because two employers may share a name across a merge and because the benchmark and the
         * privacy verdict are recorded against the id. The key was therefore a bare row id, and
         * the dashboard showed a column of numbers nobody can read.
         *
         * <p><b>Aggregated, because the query groups.</b> {@code GROUP BY 1} groups by the key
         * alone, so naming a column again is an error unless it is wrapped; {@code min} is that
         * wrapper and picks nothing, since every row in a company cohort carries the same name.
         * The platform's label is a constant, which needs no aggregate.
         *
         * <p>A constant per member, never built from input, for the same reason as {@link #expr}.
         */
        public final String labelExpr;
        public final String label;

        Dimension(String key, String expr, String labelExpr, String label) {
            this.key = key; this.expr = expr; this.labelExpr = labelExpr; this.label = label;
        }

        public static Dimension of(String key) {
            if (key == null) return null;
            for (Dimension d : values()) if (d.key.equals(key)) return d;
            return null;
        }
    }

    /**
     * A narrowing of the population to one cohort of ANOTHER kind, so two dimensions can be read
     * together.
     *
     * <p>This is what answers "how many genuine retail ratings are there in Canada". Grouping by
     * country with a filter of {@code industry = retail} gives one row per country within retail;
     * grouping by industry with a filter of {@code country = Canada} gives the transpose. The
     * platform dimension with a filter gives the single figure for the intersection.
     *
     * <h2>It adds no second calculation</h2>
     *
     * <p>The filter is ONE extra conjunct in the predicate the cohort query already applies, so
     * every count, every maximum, every coverage figure and every criterion verdict is produced by
     * the same expressions over a smaller population. Nothing here recomputes a metric a second
     * way, which is the only way two numbers on one page can disagree.
     *
     * <h2>The key is a bind parameter</h2>
     *
     * <p>The DIMENSION is a closed enum whose grouping expression is a compile-time constant, as
     * above. The KEY is whatever an admin picked out of a list and is therefore never formatted
     * into the SQL text: it binds as {@code $1}. A cohort key can be an arbitrary company name or
     * country string, and one of them containing a quote must be a cohort that matches nothing,
     * not a syntax error and certainly not an injection.
     */
    public record Filter(Dimension dimension, String key) {
        public Filter {
            if (dimension == null) {
                throw new IllegalArgumentException("a filter needs a dimension");
            }
            if (dimension == Dimension.PLATFORM) {
                // Every rating is on the platform, so this narrows nothing and would only read as
                // though it did.
                throw new IllegalArgumentException("platform cannot be a filter: it excludes nothing");
            }
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("a filter needs a key");
            }
        }
    }

    /** The ten manager-rating categories, in the order the profile shows them. */
    public static final List<String> CATEGORIES = List.of(
        "communication_style",
        "perceived_approachability",
        "perceived_clarity_of_expectations",
        "feedback_style",
        "perceived_supportiveness",
        "decision_making_style",
        "organization_and_planning_style",
        "delegation_style",
        "perceived_professional_demeanor",
        "overall_working_experience");

    // ── the shared base ───────────────────────────────────────────────────────

    /**
     * Every eligible manager rating, with the employer and the job title it was ABOUT.
     *
     * <p><b>The title is the historical one.</b> For a claimed or withdrawn employment it comes
     * from the {@code career_history} row the rating is attributed to. For everything else it is
     * {@code reviews.manager_title}, which is what the contributor wrote at the time, and is
     * therefore still a statement about the employment rather than about whatever the manager does
     * now. Reading {@code managers.title} here would be the retroactive attribution the whole
     * redesign exists to prevent.
     *
     * <p>{@code author_erased} and {@code unlinked_at} are selected so the unattributed population
     * can be broken down. They identify nobody: both are booleans-in-effect on rows whose identity
     * is already gone, and V97 constrains {@code author_erased} so it can only ever be set while
     * severing the account that owned the rating.
     */
    private static final String ELIGIBLE_CTE = """
        WITH e AS (
            SELECT r.id,
                   r.user_id,
                   r.manager_id,
                   r.created_at,
                   r.overall_rating,
                   r.author_erased,
                   r.unlinked_at,
                   r.declared_country,
                   rating_employment_company(r.attribution_basis, r.claim_id,
                                             r.withdrawn_role_id, r.attributed_company_id)
                       AS company_id,
                   COALESCE(chr.title, chw.title, r.manager_title) AS employment_title,
                   %s
              FROM reviews r
              LEFT JOIN role_claims    rc  ON rc.id  = r.claim_id
              LEFT JOIN career_history chr ON chr.id = rc.resolved_role_id
              LEFT JOIN career_history chw ON chw.id = r.withdrawn_role_id
             WHERE %s
        )
        """;

    /** The base, with the ten category columns and the eligibility predicate substituted in. */
    private static String eligible() {
        StringBuilder cats = new StringBuilder();
        for (int i = 0; i < CATEGORIES.size(); i++) {
            if (i > 0) cats.append(",\n                   ");
            cats.append("r.").append(CATEGORIES.get(i));
        }
        return ELIGIBLE_CTE.formatted(cats.toString(), ReviewSql.genuine("r"));
    }

    /**
     * The classification join, which is where a rating acquires an industry, a family and a
     * seniority.
     *
     * <p>All three are LEFT joins, so an unclassified rating stays in the population and shows up
     * as a coverage gap. An inner join would make the coverage figure unmeasurable by hiding
     * exactly the rows it is about.
     */
    private static final String CLASSIFIED = """
        , k AS (
            SELECT e.*, c.industry, c.name AS company_name, ra.role_family, ra.seniority
              FROM e
              LEFT JOIN companies   c  ON c.id = e.company_id
              LEFT JOIN role_aliases ra
                     ON ra.title_normalized = normalize_role_title(e.employment_title)
        )
        """;

    // ── cohort metrics ────────────────────────────────────────────────────────

    /**
     * One row per cohort of the given kind, carrying every metric the criteria evaluate.
     *
     * <h2>What is a count and what is a share</h2>
     *
     * <p>Counts, never shares. A share needs a denominator the caller may want to choose, and a
     * stored share cannot be recombined. {@code largest_contributor_ratings} is the number of
     * ratings held by the most prolific IDENTIFIABLE contributor, and the share is computed against
     * {@code attributed_ratings} rather than against the whole cohort, because a contributor cannot
     * hold a rating that carries no contributor.
     *
     * <h2>The unattributed breakdown is mutually exclusive</h2>
     *
     * <p>erased, then unlinked, then anonymous, in that precedence, so the three sum to the total
     * and no rating is counted twice. The populations cannot in fact overlap (erasure matches on
     * {@code user_id}, which an unlink has already cleared) but a breakdown that relies on that
     * staying true would be a breakdown that silently stops adding up.
     */
    public Future<List<Row>> cohorts(Dimension dim) {
        return cohorts(dim, 0, null);
    }

    /**
     * The same cohorts restricted to a trailing window, in months; 0 is all time.
     *
     * <p>The window is an {@code int} this class controls and is formatted into the predicate,
     * because {@code make_interval} cannot take a bind parameter inside a CTE that is reused by
     * four aggregations without the planner materialising it four times.
     */
    public Future<List<Row>> cohorts(Dimension dim, int windowMonths) {
        return cohorts(dim, windowMonths, null);
    }

    /**
     * The same cohorts narrowed to one cohort of another kind; {@code null} is unnarrowed.
     *
     * <p>See {@link Filter} for why this is one conjunct rather than a second query.
     */
    public Future<List<Row>> cohorts(Dimension dim, int windowMonths, Filter filter) {
        if (windowMonths < 0) throw new IllegalArgumentException("windowMonths must not be negative");
        final String window = windowMonths == 0 ? "TRUE"
            : "k.created_at >= now() - make_interval(months => " + windowMonths + ")";
        /*
          The filter's key binds; only its dimension's constant expression is formatted. The
          predicate is assembled once and used by all three aggregations, so a cohort, its top
          contributor and its top company are always measured over exactly the same rows.
        */
        final String narrowed = filter == null ? "TRUE" : filter.dimension().expr + " = $1";
        final String scope = notNullFilter(dim) + " AND " + window + " AND " + narrowed;
        StringBuilder sql = new StringBuilder(eligible()).append(CLASSIFIED);

        sql.append("""
            , agg AS (
                SELECT %s AS dimension_key,
                       %s AS dimension_label,
                       count(*)                                                  AS eligible_ratings,
                       count(*) FILTER (WHERE k.user_id IS NOT NULL)             AS attributed_ratings,
                       count(DISTINCT k.user_id) FILTER (WHERE k.user_id IS NOT NULL)
                                                                                 AS known_contributors,
                       count(*) FILTER (WHERE k.user_id IS NULL)                 AS unattributed_ratings,
                       count(*) FILTER (WHERE k.user_id IS NULL AND k.author_erased)
                                                                                 AS unattributed_erased,
                       count(*) FILTER (WHERE k.user_id IS NULL AND NOT k.author_erased
                                              AND k.unlinked_at IS NOT NULL)     AS unattributed_unlinked,
                       count(*) FILTER (WHERE k.user_id IS NULL AND NOT k.author_erased
                                              AND k.unlinked_at IS NULL)         AS unattributed_anonymous,
                       count(DISTINCT k.manager_id)                              AS rated_managers,
                       count(DISTINCT k.company_id) FILTER (WHERE k.company_id IS NOT NULL)
                                                                                 AS distinct_companies,
                       count(*) FILTER (WHERE k.company_id IS NULL)              AS unattributable_ratings,
                       min(k.created_at)                                         AS earliest_rating_at,
                       max(k.created_at)                                         AS latest_rating_at,
                       count(*) FILTER (WHERE k.created_at >= now() - interval '90 days')
                                                                                 AS recent_ratings_90d,
                       count(DISTINCT date_trunc('month', k.created_at))         AS months_with_contributions,
                       count(DISTINCT date_trunc('month', k.created_at))
                           FILTER (WHERE k.created_at >= now() - interval '12 months')
                                                                                 AS months_with_contributions_12m,
                       count(*) FILTER (WHERE k.industry    IS NOT NULL)         AS classified_industry,
                       count(*) FILTER (WHERE k.role_family IS NOT NULL)         AS classified_role_family,
                       count(*) FILTER (WHERE k.seniority   IS NOT NULL)         AS classified_seniority,
                       count(*) FILTER (WHERE k.declared_country IS NOT NULL)    AS classified_country,
                       sum(k.communication_style)   AS sum_communication_style,
                       count(k.communication_style) AS cnt_communication_style,
                       sum(k.perceived_approachability)   AS sum_perceived_approachability,
                       count(k.perceived_approachability) AS cnt_perceived_approachability,
                       sum(k.perceived_clarity_of_expectations)   AS sum_perceived_clarity_of_expectations,
                       count(k.perceived_clarity_of_expectations) AS cnt_perceived_clarity_of_expectations,
                       sum(k.feedback_style)   AS sum_feedback_style,
                       count(k.feedback_style) AS cnt_feedback_style,
                       sum(k.perceived_supportiveness)   AS sum_perceived_supportiveness,
                       count(k.perceived_supportiveness) AS cnt_perceived_supportiveness,
                       sum(k.decision_making_style)   AS sum_decision_making_style,
                       count(k.decision_making_style) AS cnt_decision_making_style,
                       sum(k.organization_and_planning_style)   AS sum_organization_and_planning_style,
                       count(k.organization_and_planning_style) AS cnt_organization_and_planning_style,
                       sum(k.delegation_style)   AS sum_delegation_style,
                       count(k.delegation_style) AS cnt_delegation_style,
                       sum(k.perceived_professional_demeanor)   AS sum_perceived_professional_demeanor,
                       count(k.perceived_professional_demeanor) AS cnt_perceived_professional_demeanor,
                       sum(k.overall_working_experience)   AS sum_overall_working_experience,
                       count(k.overall_working_experience) AS cnt_overall_working_experience,
                       count(*) FILTER (WHERE round(k.overall_rating) = 1) AS dist_1,
                       count(*) FILTER (WHERE round(k.overall_rating) = 2) AS dist_2,
                       count(*) FILTER (WHERE round(k.overall_rating) = 3) AS dist_3,
                       count(*) FILTER (WHERE round(k.overall_rating) = 4) AS dist_4,
                       count(*) FILTER (WHERE round(k.overall_rating) = 5) AS dist_5
                  FROM k
                 WHERE %s
                 GROUP BY 1
            )
            """.formatted(dim.expr, dim.labelExpr, scope));

        // The two non-additive maxima. Separate aggregations because a maximum over a per-entity
        // count cannot be expressed in the same GROUP BY as the counts themselves.
        sql.append("""
            , per_contributor AS (
                SELECT %s AS dimension_key, k.user_id, count(*) AS n
                  FROM k WHERE k.user_id IS NOT NULL AND %s GROUP BY 1, 2
            )
            , top_contributor AS (
                SELECT dimension_key, max(n) AS largest_contributor_ratings
                  FROM per_contributor GROUP BY 1
            )
            , per_company AS (
                SELECT %s AS dimension_key, k.company_id, count(*) AS n
                  FROM k WHERE k.company_id IS NOT NULL AND %s GROUP BY 1, 2
            )
            , top_company AS (
                SELECT dimension_key, max(n) AS largest_company_ratings
                  FROM per_company GROUP BY 1
            )
            """.formatted(dim.expr, scope, dim.expr, scope));

        sql.append("""
            SELECT agg.*, tc.largest_contributor_ratings, tk.largest_company_ratings
              FROM agg
              LEFT JOIN top_contributor tc ON tc.dimension_key = agg.dimension_key
              LEFT JOIN top_company     tk ON tk.dimension_key = agg.dimension_key
             ORDER BY agg.eligible_ratings DESC, agg.dimension_key
            """);

        var query = db.preparedQuery(sql.toString());
        var rows = filter == null ? query.execute() : query.execute(Tuple.of(filter.key()));
        return rows.map(AnalyticsReadinessRepository::toList);
    }

    /**
     * Cohorts with no key are not a cohort.
     *
     * <p>A rating whose industry is unknown does not belong to an "unknown industry" that could be
     * sold; it belongs to the coverage gap, which the aggregate above measures separately. The
     * platform row has a constant key and therefore needs no filter.
     */
    private static String notNullFilter(Dimension dim) {
        return dim == Dimension.PLATFORM ? "TRUE" : dim.expr + " IS NOT NULL";
    }

    // ── maturity ──────────────────────────────────────────────────────────────

    /**
     * Per-window volume and consistency for one cohort, plus the window before it.
     *
     * <h2>Why the previous period is returned too</h2>
     *
     * <p>A comparison spans two periods and each must be independently sufficient. A
     * year-over-year comparison is not available because a cohort has twelve months of data; it is
     * available when the last twelve months AND the twelve before them each hold enough ratings
     * across enough months. Returning only the current window would make that impossible to decide
     * and would let the dashboard offer a comparison against a period that is nearly empty.
     */
    public Future<List<Row>> maturity(Dimension dim, String dimensionKey) {
        String sql = eligible() + CLASSIFIED + """
            SELECT w.months,
                   w.display_name,
                   w.capability,
                   w.min_ratings,
                   w.min_months_with_contributions,
                   w.position,
                   (SELECT count(*) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.created_at >= now() - make_interval(months => w.months))
                       AS ratings_in_window,
                   (SELECT count(DISTINCT k.user_id) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.user_id IS NOT NULL
                       AND k.created_at >= now() - make_interval(months => w.months))
                       AS known_contributors_in_window,
                   (SELECT count(*) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.user_id IS NULL
                       AND k.created_at >= now() - make_interval(months => w.months))
                       AS unattributed_in_window,
                   (SELECT count(DISTINCT k.manager_id) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.created_at >= now() - make_interval(months => w.months))
                       AS rated_managers_in_window,
                   (SELECT count(DISTINCT date_trunc('month', k.created_at)) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.created_at >= now() - make_interval(months => w.months))
                       AS months_with_contributions,
                   -- The equally long period BEFORE this one, for clarification C3.
                   (SELECT count(*) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.created_at >= now() - make_interval(months => w.months * 2)
                       AND k.created_at <  now() - make_interval(months => w.months))
                       AS ratings_in_previous_window,
                   (SELECT count(DISTINCT date_trunc('month', k.created_at)) FROM k
                     WHERE %1$s IS NOT DISTINCT FROM $1
                       AND k.created_at >= now() - make_interval(months => w.months * 2)
                       AND k.created_at <  now() - make_interval(months => w.months))
                       AS months_with_contributions_previous
              FROM analytics_maturity_windows w
             ORDER BY w.position
            """.formatted(dim.expr);

        return db.preparedQuery(sql).execute(Tuple.of(dimensionKey))
                 .map(AnalyticsReadinessRepository::toList);
    }

    /**
     * The all-time span for one cohort: the two dates every maturity judgment starts from, and the
     * month-by-month presence the gap figures are derived from.
     */
    public Future<Row> span(Dimension dim, String dimensionKey) {
        String sql = eligible() + CLASSIFIED + """
            SELECT min(k.created_at) AS earliest_rating_at,
                   max(k.created_at) AS latest_rating_at,
                   count(*)          AS eligible_ratings,
                   count(DISTINCT date_trunc('month', k.created_at)) AS months_with_contributions,
                   -- Whole months between the first rating and now, which is the denominator the
                   -- "months with contributions" figure is a fraction of.
                   GREATEST(0, (EXTRACT(YEAR  FROM age(now(), min(k.created_at))) * 12
                              + EXTRACT(MONTH FROM age(now(), min(k.created_at))))::int + 1)
                       AS months_spanned
              FROM k
             WHERE %s IS NOT DISTINCT FROM $1
            """.formatted(dim.expr);

        return db.preparedQuery(sql).execute(Tuple.of(dimensionKey))
                 .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /**
     * Which calendar months inside one cohort's span carry no eligible rating.
     *
     * <p>Returned as the months that DO carry one; the caller turns that into gaps. Doing it the
     * other way round would need a generated series per cohort and would answer the same question
     * with more SQL.
     */
    public Future<List<Row>> contributionMonths(Dimension dim, String dimensionKey, int months) {
        String sql = eligible() + CLASSIFIED + """
            SELECT date_trunc('month', k.created_at)::date AS month,
                   count(*) AS ratings,
                   count(DISTINCT k.user_id) FILTER (WHERE k.user_id IS NOT NULL)
                       AS known_contributors
              FROM k
             WHERE %s IS NOT DISTINCT FROM $1
               AND k.created_at >= date_trunc('month', now() - make_interval(months => $2::int))
             GROUP BY 1
             ORDER BY 1
            """.formatted(dim.expr);

        return db.preparedQuery(sql).execute(Tuple.of(dimensionKey, months))
                 .map(AnalyticsReadinessRepository::toList);
    }

    // ── reconstructed history ─────────────────────────────────────────────────

    /**
     * When the ratings that are eligible TODAY were contributed.
     *
     * <p><b>This is reconstruction, not observation, and the two are different facts.</b> It
     * cannot see ratings that have since been deleted, it cannot see what the eligibility rules or
     * the classifications were at the time, and it therefore understates past volume and applies
     * today's labels to yesterday. Everything that renders it says so. It exists because waiting
     * for snapshots to accumulate would mean waiting months to see a trend the timestamps can
     * already describe.
     *
     * <p>The series is never concatenated with the observed one: a reconstruction is revised every
     * time it is recomputed and a snapshot is not.
     */
    public Future<List<Row>> reconstructedHistory(Dimension dim, String dimensionKey, int months) {
        String sql = eligible() + CLASSIFIED + """
            , b AS (
                SELECT generate_series(
                           date_trunc('month', now() - make_interval(months => $2::int)),
                           date_trunc('month', now()),
                           interval '1 month') AS bucket
            )
            SELECT b.bucket::date AS bucket,
                   (b.bucket = date_trunc('month', now())) AS partial,
                   COALESCE(m.ratings, 0)            AS ratings,
                   COALESCE(m.known_contributors, 0) AS known_contributors,
                   COALESCE(m.unattributed, 0)       AS unattributed,
                   COALESCE(m.rated_managers, 0)     AS rated_managers
              FROM b
              LEFT JOIN (
                  SELECT date_trunc('month', k.created_at) AS bucket,
                         count(*) AS ratings,
                         count(DISTINCT k.user_id) FILTER (WHERE k.user_id IS NOT NULL)
                             AS known_contributors,
                         count(*) FILTER (WHERE k.user_id IS NULL) AS unattributed,
                         count(DISTINCT k.manager_id) AS rated_managers
                    FROM k
                   WHERE %s IS NOT DISTINCT FROM $1
                   GROUP BY 1
              ) m ON m.bucket = b.bucket
             ORDER BY b.bucket
            """.formatted(dim.expr);

        return db.preparedQuery(sql).execute(Tuple.of(dimensionKey, months))
                 .map(AnalyticsReadinessRepository::toList);
    }

    // ── leave-one-out benchmarking ────────────────────────────────────────────

    /**
     * One company against its industry, with the company itself excluded from the benchmark.
     *
     * <h2>Additive and non-additive, and why they are two queries' worth of thinking</h2>
     *
     * <p><b>Additive</b> measures (rating counts, each category sum and count) are recoverable by
     * subtraction, because a sum over a cohort minus a sum over part of it is the sum over the
     * rest.
     *
     * <p><b>Non-additive</b> measures are NOT. Distinct contributors, distinct managers and
     * concentration cannot be obtained by subtracting the company's figure from the industry's: the
     * same contributor or manager can appear in both terms, and a maximum is not a sum. Subtracting
     * them would produce a number that is wrong rather than approximate.
     *
     * <p>So this computes the excluded cohort DIRECTLY, for the one company being compared, rather
     * than precomputing every company-against-industry pair, which would be quadratic in companies.
     * The additive figures come out of the same query, because once the rows are being scanned
     * anyway the subtraction saves nothing.
     */
    public Future<Row> benchmarkExcluding(long companyId) {
        StringBuilder sql = new StringBuilder(eligible()).append(CLASSIFIED);
        sql.append("""
            , subject AS (SELECT industry FROM companies WHERE id = $1)
            SELECT (SELECT industry FROM subject) AS industry,
                   count(*)                                       AS eligible_ratings,
                   count(DISTINCT k.user_id) FILTER (WHERE k.user_id IS NOT NULL)
                                                                  AS known_contributors,
                   count(*) FILTER (WHERE k.user_id IS NULL)      AS unattributed_ratings,
                   count(*) FILTER (WHERE k.user_id IS NOT NULL)  AS attributed_ratings,
                   count(DISTINCT k.manager_id)                   AS rated_managers,
                   count(DISTINCT k.company_id)                   AS distinct_companies
            """);
        for (String c : CATEGORIES) {
            sql.append(", sum(k.").append(c).append(") AS sum_").append(c);
            sql.append(", count(k.").append(c).append(") AS cnt_").append(c);
        }
        sql.append("""
              FROM k
             WHERE k.industry IS NOT NULL
               AND k.industry = (SELECT industry FROM subject)
               AND k.company_id IS DISTINCT FROM $1
            """);

        return db.preparedQuery(sql.toString()).execute(Tuple.of(companyId))
                 .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    /** The most prolific identifiable contributor in the benchmark with the subject excluded. */
    public Future<Row> benchmarkConcentrationExcluding(long companyId) {
        String sql = eligible() + CLASSIFIED + """
            , subject AS (SELECT industry FROM companies WHERE id = $1)
            , per_contributor AS (
                SELECT k.user_id, count(*) AS n
                  FROM k
                 WHERE k.user_id IS NOT NULL
                   AND k.industry = (SELECT industry FROM subject)
                   AND k.company_id IS DISTINCT FROM $1
                 GROUP BY 1
            )
            , per_company AS (
                SELECT k.company_id, count(*) AS n
                  FROM k
                 WHERE k.company_id IS NOT NULL
                   AND k.industry = (SELECT industry FROM subject)
                   AND k.company_id IS DISTINCT FROM $1
                 GROUP BY 1
            )
            SELECT (SELECT max(n) FROM per_contributor) AS largest_contributor_ratings,
                   (SELECT max(n) FROM per_company)     AS largest_company_ratings
            """;

        return db.preparedQuery(sql).execute(Tuple.of(companyId))
                 .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    // ── populations and coverage ──────────────────────────────────────────────

    /**
     * The two manager populations, side by side and never merged.
     *
     * <p>{@code ManagerSql.contributed} excludes the imported government records, which is right
     * for a count of what people have submitted and wrong for a count of what has been RATED: a
     * real person rating an imported profile is real feedback. Both figures are returned so the
     * dashboard can show both rather than silently pick one.
     */
    public Future<Row> managerPopulations() {
        String sql = """
            SELECT count(*) FILTER (WHERE %1$s)                      AS live_managers,
                   count(*) FILTER (WHERE %2$s)                      AS contributed_managers,
                   count(*) FILTER (WHERE %1$s AND NOT (%2$s))       AS imported_managers,
                   count(*) FILTER (WHERE %1$s AND EXISTS (
                       SELECT 1 FROM reviews r
                        WHERE r.manager_id = m.id AND %3$s))         AS rated_managers,
                   count(*) FILTER (WHERE %2$s AND EXISTS (
                       SELECT 1 FROM reviews r
                        WHERE r.manager_id = m.id AND %3$s))         AS rated_contributed_managers
              FROM managers m
            """.formatted(ManagerSql.live("m"), ManagerSql.contributed("m"), ReviewSql.genuine("r"));

        return db.preparedQuery(sql).execute()
                 .map(rows -> rows.iterator().next());
    }

    /** Workplace and interview ratings, counted separately because they are different products. */
    public Future<Row> otherContributionCounts() {
        return db.preparedQuery("""
                SELECT (SELECT count(*) FROM company_reviews cr
                         WHERE cr.deleted_at IS NULL) AS workplace_ratings,
                       (SELECT count(DISTINCT cr.user_id) FROM company_reviews cr
                         WHERE cr.deleted_at IS NULL AND cr.user_id IS NOT NULL)
                           AS workplace_known_contributors,
                       (SELECT count(*) FROM company_reviews cr
                         WHERE cr.deleted_at IS NULL AND cr.user_id IS NULL)
                           AS workplace_unattributed,
                       (SELECT count(*) FROM interview_reviews ir
                         WHERE ir.deleted_at IS NULL) AS interview_ratings,
                       (SELECT count(DISTINCT ir.user_id) FROM interview_reviews ir
                         WHERE ir.deleted_at IS NULL AND ir.user_id IS NOT NULL)
                           AS interview_known_contributors,
                       (SELECT count(*) FROM interview_reviews ir
                         WHERE ir.deleted_at IS NULL AND ir.user_id IS NULL)
                           AS interview_unattributed
                """)
            .execute()
            .map(rows -> rows.iterator().next());
    }

    /**
     * Classification coverage as numerator and denominator, never as a percentage.
     *
     * <p>A stored percentage cannot say whether it moved because the numerator rose or the
     * denominator did, and those are opposite pieces of news.
     */
    public Future<Row> coverage() {
        String sql = eligible() + CLASSIFIED + """
            SELECT count(*)                                            AS total_ratings,
                   count(*) FILTER (WHERE k.company_id IS NOT NULL)    AS attributed_to_company,
                   count(*) FILTER (WHERE k.industry    IS NOT NULL)   AS classified_industry,
                   count(*) FILTER (WHERE k.role_family IS NOT NULL)   AS classified_role_family,
                   count(*) FILTER (WHERE k.seniority   IS NOT NULL)   AS classified_seniority,
                   count(*) FILTER (WHERE k.declared_country IS NOT NULL) AS has_country,
                   count(*) FILTER (WHERE k.user_id IS NOT NULL)       AS attributed_to_contributor,
                   (SELECT count(*) FROM companies c2
                     WHERE c2.industry IS NOT NULL)                    AS companies_with_industry,
                   (SELECT count(*) FROM companies)                    AS companies_total
              FROM k
            """;
        return db.preparedQuery(sql).execute().map(rows -> rows.iterator().next());
    }

    /** How stale the figures behind the dashboard are. */
    public Future<Row> freshness() {
        return db.preparedQuery("""
                SELECT (SELECT max(snapshot_date) FROM analytics_readiness_snapshots
                         WHERE published_at IS NOT NULL)            AS latest_snapshot_date,
                       (SELECT count(DISTINCT snapshot_date) FROM analytics_readiness_snapshots
                         WHERE published_at IS NOT NULL)            AS published_snapshot_days,
                       (SELECT min(snapshot_date) FROM analytics_readiness_snapshots
                         WHERE published_at IS NOT NULL)            AS earliest_snapshot_date,
                       (SELECT outcome FROM analytics_readiness_snapshot_runs
                         ORDER BY snapshot_date DESC LIMIT 1)       AS last_run_outcome,
                       (SELECT finished_at FROM analytics_readiness_snapshot_runs
                         ORDER BY snapshot_date DESC LIMIT 1)       AS last_run_finished_at,
                       (SELECT count(*) FROM analytics_readiness_snapshot_runs
                         WHERE outcome = 'failed')                  AS failed_runs,
                       (SELECT max(updated_at) FROM company_stats_live)
                                                                    AS company_stats_updated_at,
                       (SELECT finished_at FROM company_stats_maintenance_runs
                         ORDER BY started_at DESC LIMIT 1)          AS last_maintenance_finished_at,
                       (SELECT outcome FROM company_stats_maintenance_runs
                         ORDER BY started_at DESC LIMIT 1)          AS last_maintenance_outcome
                """)
            .execute()
            .map(rows -> rows.iterator().next());
    }

    // ── configuration ─────────────────────────────────────────────────────────

    public Future<List<Row>> productLines() {
        return db.preparedQuery("""
                SELECT key, display_name, dimension_types, buyer_categories, rationale,
                       position, enabled
                  FROM analytics_product_lines
                 ORDER BY position
                """).execute().map(AnalyticsReadinessRepository::toList);
    }

    public Future<List<Row>> criteria() {
        return db.preparedQuery("""
                SELECT id, product_line, metric, display_name, comparison, threshold,
                       absolute_allowance, rationale, position, enabled, updated_at
                  FROM readiness_criteria
                 ORDER BY product_line, position
                """).execute().map(AnalyticsReadinessRepository::toList);
    }

    /**
     * Changes one criterion's threshold, allowance or enabled flag.
     *
     * <p>The metric, the comparison and the product line are NOT editable here. Those decide which
     * code path evaluates the criterion, and letting an admin repoint a criterion at a different
     * metric would turn a configuration screen into a way to make a criterion evaluate something
     * other than what its name says.
     */
    public Future<Row> updateCriterion(long id, java.math.BigDecimal threshold,
                                       java.math.BigDecimal allowance, Boolean enabled) {
        return db.preparedQuery("""
                UPDATE readiness_criteria
                   SET threshold          = COALESCE($2, threshold),
                       absolute_allowance = CASE WHEN $3::numeric IS NULL THEN absolute_allowance
                                                 ELSE $3::numeric END,
                       enabled            = COALESCE($4, enabled),
                       updated_at         = now()
                 WHERE id = $1
             RETURNING id, product_line, metric, display_name, comparison, threshold,
                       absolute_allowance, rationale, position, enabled, updated_at
                """)
            .execute(Tuple.of(id, threshold, allowance, enabled))
            .map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    public Future<List<Row>> maturityWindows() {
        return db.preparedQuery("""
                SELECT months, display_name, capability, min_ratings,
                       min_months_with_contributions, position
                  FROM analytics_maturity_windows
                 ORDER BY position
                """).execute().map(AnalyticsReadinessRepository::toList);
    }

    public Future<Row> settings() {
        return db.preparedQuery("""
                SELECT analytics_min_cohort_ratings,
                       analytics_min_cohort_contributors,
                       analytics_attribution_coverage_floor,
                       analytics_reporting_timezone
                  FROM platform_settings
                """).execute().map(rows -> rows.iterator().next());
    }

    public Future<List<Row>> privacyStatuses() {
        return db.preparedQuery("""
                SELECT dimension_type, dimension_key, status, note, assessed_at, updated_at
                  FROM analytics_readiness_privacy_status
                """).execute().map(AnalyticsReadinessRepository::toList);
    }

    /** Records a human privacy decision. Nothing computes this value. */
    public Future<Row> setPrivacyStatus(String dimensionType, String dimensionKey,
                                        String status, String note, java.util.UUID adminId) {
        return db.preparedQuery("""
                INSERT INTO analytics_readiness_privacy_status
                    (dimension_type, dimension_key, status, note, assessed_by, assessed_at, updated_at)
                VALUES ($1, $2, $3, $4, $5,
                        CASE WHEN $3 = 'not_assessed' THEN NULL ELSE now() END, now())
                ON CONFLICT (dimension_type, dimension_key) DO UPDATE
                   SET status      = excluded.status,
                       note        = excluded.note,
                       assessed_by = excluded.assessed_by,
                       assessed_at = excluded.assessed_at,
                       updated_at  = now()
             RETURNING dimension_type, dimension_key, status, note, assessed_at, updated_at
                """)
            .execute(Tuple.of(dimensionType, dimensionKey, status, note, adminId))
            .map(rows -> rows.iterator().next());
    }

    // ── observed history ──────────────────────────────────────────────────────

    /**
     * What the dataset actually held on each snapshot date.
     *
     * <p>Only published rows. A capture that failed halfway through leaves rows with a NULL
     * {@code published_at}, and they must be invisible rather than appear as a day on which most
     * cohorts vanished.
     */
    public Future<List<Row>> observedHistory(Dimension dim, String dimensionKey, int windowMonths) {
        return db.preparedQuery("""
                SELECT snapshot_date, eligible_ratings, known_contributors, unattributed_ratings,
                       rated_managers, distinct_companies, months_with_contributions,
                       below_minimum_cohort, captured_at, reporting_timezone,
                       classification_as_of
                  FROM analytics_readiness_snapshots
                 WHERE dimension_type = $1
                   AND dimension_key  = $2
                   AND window_months  = $3
                   AND published_at IS NOT NULL
                 ORDER BY snapshot_date
                """)
            .execute(Tuple.of(dim.key, dimensionKey, windowMonths))
            .map(AnalyticsReadinessRepository::toList);
    }

    /** Every attempted capture, so a missing date can be told from a quiet one. */
    public Future<List<Row>> snapshotRuns(int limit) {
        return db.preparedQuery("""
                SELECT snapshot_date, started_at, finished_at, outcome, rows_written,
                       dimensions_covered, detail, reporting_timezone
                  FROM analytics_readiness_snapshot_runs
                 ORDER BY snapshot_date DESC
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(AnalyticsReadinessRepository::toList);
    }

    // ── snapshot writing ──────────────────────────────────────────────────────

    /**
     * Opens the run record for a date, or reports that one already finished.
     *
     * <p>Idempotent per date: a second capture on a date that already succeeded is a no-op rather
     * than a second set of rows, because the primary key would refuse them anyway and failing
     * loudly on a scheduled job that merely ran twice is noise.
     */
    public Future<Boolean> beginRun(java.time.LocalDate date, String timezone) {
        return db.preparedQuery("""
                INSERT INTO analytics_readiness_snapshot_runs
                    (snapshot_date, started_at, reporting_timezone)
                VALUES ($1, now(), $2)
                ON CONFLICT (snapshot_date) DO UPDATE
                   SET started_at = CASE WHEN analytics_readiness_snapshot_runs.outcome = 'ok'
                                         THEN analytics_readiness_snapshot_runs.started_at
                                         ELSE now() END
             RETURNING (outcome IS DISTINCT FROM 'ok') AS proceed
                """)
            .execute(Tuple.of(date, timezone))
            .map(rows -> rows.iterator().next().getBoolean("proceed"));
    }

    public Future<Void> finishRun(java.time.LocalDate date, String outcome, long rowsWritten,
                                  int dimensionsCovered, String detail) {
        return db.preparedQuery("""
                UPDATE analytics_readiness_snapshot_runs
                   SET finished_at = now(), outcome = $2, rows_written = $3,
                       dimensions_covered = $4, detail = $5
                 WHERE snapshot_date = $1
                """)
            .execute(Tuple.of(date, outcome, rowsWritten, dimensionsCovered, detail))
            .mapEmpty();
    }

    /**
     * Writes one unpublished snapshot row.
     *
     * <p>Unpublished: {@code published_at} stays NULL until {@link #publishSnapshot} sets it for
     * the whole date, which is what makes publication atomic and a half-written capture invisible.
     */
    public Future<Void> writeSnapshotRows(io.vertx.sqlclient.SqlConnection tx,
                                          List<Tuple> rows) {
        if (rows.isEmpty()) return Future.succeededFuture();
        return tx.preparedQuery("""
                INSERT INTO analytics_readiness_snapshots (
                    snapshot_date, dimension_type, dimension_key, window_months,
                    eligible_ratings, category_sums, score_distribution,
                    known_contributors, unattributed_ratings, unattributed_anonymous,
                    unattributed_erased, unattributed_unlinked,
                    rated_managers, distinct_companies,
                    largest_contributor_ratings, largest_company_ratings,
                    months_with_contributions, earliest_rating_at, latest_rating_at,
                    coverage, below_minimum_cohort, classification_as_of,
                    reporting_timezone, captured_at)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14,
                        $15, $16, $17, $18, $19, $20, $21, $22, $23, now())
                ON CONFLICT (snapshot_date, dimension_type, dimension_key, window_months)
                DO NOTHING
                """)
            .executeBatch(rows)
            .mapEmpty();
    }

    /** The one permitted update: publication, for the whole date, in one statement. */
    public Future<Long> publishSnapshot(io.vertx.sqlclient.SqlConnection tx,
                                        java.time.LocalDate date) {
        return tx.preparedQuery("""
                UPDATE analytics_readiness_snapshots
                   SET published_at = now()
                 WHERE snapshot_date = $1 AND published_at IS NULL
                """)
            .execute(Tuple.of(date))
            .map(rows -> (long) rows.rowCount());
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static List<Row> toList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }

    /** A category block as the snapshot stores it: every category with its own denominator. */
    public static JsonObject categorySums(Row row, String sumPrefix, String countPrefix) {
        JsonObject out = new JsonObject();
        for (String c : CATEGORIES) {
            java.math.BigDecimal sum = row.getBigDecimal(sumPrefix + c);
            Long count = row.getLong(countPrefix + c);
            out.put(c, new JsonObject()
                .put("sum",   sum == null ? null : sum.doubleValue())
                .put("count", count == null ? 0L : count));
        }
        return out;
    }
}
