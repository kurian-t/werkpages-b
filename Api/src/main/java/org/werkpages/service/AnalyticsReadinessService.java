package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.werkpages.repository.AnalyticsReadinessRepository;
import org.werkpages.repository.AnalyticsReadinessRepository.Dimension;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Whether the platform holds enough genuine employee feedback to support a commercial analytics
 * product, assessed from the database and from nothing else.
 *
 * <p>The design is {@code /home/noragrats/b2-verification/DESIGN_ANALYTICS_READINESS.md}.
 *
 * <h2>Three things this class refuses to do</h2>
 *
 * <ol>
 *   <li><b>It never produces a score.</b> Every answer is a list of criteria, each with its actual
 *       value, its threshold and one of met, not met or indeterminate. A weighted composite would
 *       be a number nobody can explain and an argument nobody can audit, and the entire purpose of
 *       this surface is that a commercial decision can be traced back to the rows it rests on.</li>
 *   <li><b>It never reports a single contributor count.</b> A complete one does not exist and must
 *       not: account erasure severs a contributor from their ratings deliberately, minting a
 *       different handle per row so they cannot be relinked, and anything that recovered the
 *       grouping would defeat the erasure. Every contributor figure is a RANGE between what is
 *       known and what is knowable. See the design's section 4.</li>
 *   <li><b>It never merges data sufficiency with privacy clearance.</b> They are two independent
 *       verdicts on every surface. Meeting a numerical threshold does not mean data is safe or
 *       appropriate to sell, and a combined badge would say precisely that.</li>
 * </ol>
 *
 * <h2>Authorization</h2>
 *
 * <p>Enforced by the handler through {@code AdminService.requireAdminPublic} before any method here
 * is called, which is the pattern the job-title-alias surface already uses. Nothing here is
 * reachable without it, and nothing here is mounted on a public route.
 */
public final class AnalyticsReadinessService {

    private final AnalyticsReadinessRepository repo;
    /** Needed only by the snapshot capture, which has to be one transaction. Null disables it. */
    private final Pool pool;

    public AnalyticsReadinessService(AnalyticsReadinessRepository repo, Pool pool) {
        this.repo = repo;
        this.pool = pool;
    }

    public AnalyticsReadinessService(AnalyticsReadinessRepository repo) {
        this(repo, null);
    }

    /** The trailing windows a daily capture records, beside all time. */
    private static final int[] SNAPSHOT_WINDOWS = { 0, 12 };

    /** How far back the reconstructed series runs by default. */
    private static final int RECONSTRUCTED_MONTHS = 36;

    // ─────────────────────────────────────────────────────────────────────────
    // Overview
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * The headline figures, the product lines and how fresh all of it is.
     *
     * <p>Both manager populations appear, never merged. {@code ManagerSql.contributed} excludes the
     * imported government records, which is right for a count of what people have submitted and
     * wrong for a count of what has been rated, because a real person rating an imported profile is
     * real feedback. Showing one and calling it "managers" would be picking a side silently.
     */
    public Future<JsonObject> overview() {
        // The list form, not the varargs one: Future.all stops at six arguments and this needs nine.
        return Future.all(List.<Future<?>>of(
                repo.settings(),
                repo.managerPopulations(),
                repo.otherContributionCounts(),
                repo.coverage(),
                repo.freshness(),
                repo.cohorts(Dimension.PLATFORM),
                repo.productLines(),
                repo.criteria(),
                repo.privacyStatuses()))
            .map(cf -> {
                Row settings    = cf.resultAt(0);
                Row managers    = cf.resultAt(1);
                Row others      = cf.resultAt(2);
                Row coverage    = cf.resultAt(3);
                Row freshness   = cf.resultAt(4);
                List<Row> platform = cf.resultAt(5);
                List<Row> lines    = cf.resultAt(6);
                List<Row> criteria = cf.resultAt(7);
                List<Row> privacy  = cf.resultAt(8);

                Settings cfg = Settings.from(settings);
                Row p = platform.isEmpty() ? null : platform.get(0);

                JsonObject totals = new JsonObject()
                    .put("eligibleManagerRatings", p == null ? 0L : p.getLong("eligible_ratings"))
                    .put("contributors",           contributorRange(p))
                    .put("ratedManagers",          managers.getLong("rated_managers"))
                    .put("ratedContributedManagers", managers.getLong("rated_contributed_managers"))
                    .put("liveManagers",           managers.getLong("live_managers"))
                    .put("contributedManagers",    managers.getLong("contributed_managers"))
                    .put("importedManagers",       managers.getLong("imported_managers"))
                    .put("workplaceRatings",       others.getLong("workplace_ratings"))
                    .put("workplaceContributors",  new JsonObject()
                        .put("known",        others.getLong("workplace_known_contributors"))
                        .put("unattributed", others.getLong("workplace_unattributed")))
                    .put("interviewRatings",       others.getLong("interview_ratings"))
                    .put("interviewContributors",  new JsonObject()
                        .put("known",        others.getLong("interview_known_contributors"))
                        .put("unattributed", others.getLong("interview_unattributed")))
                    .put("recentRatings90d",       p == null ? 0L : p.getLong("recent_ratings_90d"))
                    .put("unattributableRatings",  p == null ? 0L : p.getLong("unattributable_ratings"));

                return new JsonObject()
                    .put("totals",       totals)
                    .put("coverage",     coverageJson(coverage))
                    .put("freshness",    freshnessJson(freshness, cfg))
                    .put("settings",     cfg.toJson())
                    .put("productLines", productLinesJson(lines, criteria, privacy, cfg))
                    /*
                      Said once, on the surface rather than only in a document, because every
                      number above is a screening figure and none of them is a clearance.
                    */
                    .put("disclaimer", new JsonObject()
                        .put("thresholds",
                             "Initial commercial screening thresholds. Not validated standards, "
                           + "not guarantees of anonymity and not a legal clearance.")
                        .put("contributors",
                             "Contributor counts are a range. A complete count does not exist: "
                           + "account erasure severs a contributor from their ratings by design.")
                        .put("demand",
                             "Data sufficiency is not demand. Willingness to pay is established "
                           + "through customer conversations and by nothing on this page."));
            });
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Cohorts
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * One row per cohort of the given kind, with every criterion evaluated against it.
     *
     * <p>Ordered by eligible ratings so the table opens on the largest cohorts, but the product
     * panels rank by criteria MET rather than by volume: a cohort with many ratings from three
     * contributors is not a better commercial prospect than a smaller one with forty.
     */
    public Future<JsonObject> dimension(Dimension dim, int limit, int offset) {
        return dimension(dim, limit, offset, null);
    }

    /**
     * The same cohorts narrowed to one cohort of another kind, so two dimensions read together.
     *
     * <p>"Retail, in Canada" is this: group by country, narrow to industry retail. The narrowing
     * is a predicate on the population the cohort query already measures, so the ratings, the
     * contributor range, the coverage figures and every criterion verdict come out of the same
     * expressions as the unnarrowed view. See {@code AnalyticsReadinessRepository.Filter}.
     *
     * <p><b>The privacy verdict is NOT narrowed, deliberately.</b> A human recorded it against the
     * cohort itself, and an intersection is not that cohort: "Canada is safe to sell" is not a
     * statement about retail in Canada. The row still shows the verdict standing on the cohort,
     * because an admin reading an intersection needs to know the whole cohort was judged, but
     * nothing here invents a verdict for a population nobody assessed.
     */
    public Future<JsonObject> dimension(Dimension dim, int limit, int offset,
                                        AnalyticsReadinessRepository.Filter filter) {
        return Future.all(repo.cohorts(dim, 0, filter), repo.criteria(), repo.productLines(),
                          repo.privacyStatuses(), repo.settings())
            .map(cf -> {
                List<Row> cohorts  = cf.resultAt(0);
                List<Row> criteria = cf.resultAt(1);
                List<Row> lines    = cf.resultAt(2);
                List<Row> privacy  = cf.resultAt(3);
                Settings  cfg      = Settings.from(cf.resultAt(4));

                Map<String, String> privacyByKey = privacyIndex(privacy, dim);
                List<String> applicable = linesFor(lines, dim);

                JsonArray out = new JsonArray();
                int seen = 0, emitted = 0;
                for (Row row : cohorts) {
                    if (seen++ < offset) continue;
                    if (emitted++ >= limit) break;
                    out.add(cohortJson(dim, row, criteria, applicable, privacyByKey, cfg));
                }

                return new JsonObject()
                    .put("dimension",   dim.key)
                    .put("label",       dim.label)
                    .put("total",       cohorts.size())
                    .put("limit",       limit)
                    .put("offset",      offset)
                    .put("productLines", new JsonArray(applicable))
                    // Echoed so the dashboard can say what it is showing rather than infer it from
                    // what it asked for, which is how a stale filter goes unnoticed.
                    .put("filter", filter == null ? null : new JsonObject()
                        .put("dimension", filter.dimension().key)
                        .put("label",     filter.dimension().label)
                        .put("key",       filter.key()))
                    .put("cohorts",     out);
            });
    }

    /**
     * One cohort as the dashboard renders it.
     *
     * <h2>The minimum cell size, and what it does and does not mean</h2>
     *
     * <p>Below it, the counts are shown and the averages are not. It is an INTERNAL EXPLORATION
     * threshold: it governs when an admin is shown an average, and it is not a disclosure
     * threshold, not a publication threshold and not an anonymity guarantee. Nothing built on it
     * may imply otherwise.
     */
    private JsonObject cohortJson(Dimension dim, Row row, List<Row> criteria,
                                  List<String> applicable, Map<String, String> privacyByKey,
                                  Settings cfg) {
        String key = row.getString("dimension_key");
        long ratings      = nz(row.getLong("eligible_ratings"));
        long known        = nz(row.getLong("known_contributors"));
        boolean belowMin  = ratings < cfg.minCohortRatings || known < cfg.minCohortContributors;

        JsonObject json = new JsonObject()
            .put("key",   key)
            /*
              The name to SHOW. For every dimension but company it is the key itself; for a company
              it is the employer's name, because the key has to be the row id (see Dimension) and a
              column of row ids is unreadable. Falls back to the key when a company row has since
              gone, so the row still identifies itself rather than going blank.
            */
            .put("label", label(row, key))
            .put("eligibleRatings",   ratings)
            .put("contributors",      contributorRange(row))
            .put("ratedManagers",     nz(row.getLong("rated_managers")))
            .put("distinctCompanies", nz(row.getLong("distinct_companies")))
            .put("unattributableRatings", nz(row.getLong("unattributable_ratings")))
            .put("recentRatings90d",  nz(row.getLong("recent_ratings_90d")))
            .put("monthsWithContributions", nz(row.getInteger("months_with_contributions")))
            .put("monthsWithContributions12m", nz(row.getInteger("months_with_contributions_12m")))
            .put("earliestRatingAt", iso(row.getOffsetDateTime("earliest_rating_at")))
            .put("latestRatingAt",   iso(row.getOffsetDateTime("latest_rating_at")))
            .put("historicalDepthDays", depthDays(row))
            .put("belowMinimumCohort",  belowMin)
            .put("concentration",       concentrationJson(row, cfg))
            .put("coverage", new JsonObject()
                .put("industry",   fraction(row.getLong("classified_industry"), ratings))
                .put("roleFamily", fraction(row.getLong("classified_role_family"), ratings))
                .put("seniority",  fraction(row.getLong("classified_seniority"), ratings))
                .put("country",    fraction(row.getLong("classified_country"), ratings))
                .put("attribution", fraction(row.getLong("attributed_ratings"), ratings)))
            .put("scoreDistribution", distributionJson(row))
            .put("privacyStatus", privacyByKey.getOrDefault(key, "not_assessed"));

        /*
          AVERAGES ONLY ABOVE THE MINIMUM, and the counts stay either way. A cohort that is too
          small to average is not too small to COUNT, and hiding the count as well would make the
          gap invisible to the person whose job is to close it.
        */
        if (belowMin) {
            json.put("categoryAverages", (Object) null)
                .put("averagesWithheld", true)
                .put("averagesWithheldReason",
                     "Fewer than " + cfg.minCohortRatings + " eligible ratings or fewer than "
                   + cfg.minCohortContributors + " known contributors.");
        } else {
            json.put("categoryAverages", categoryAverages(row)).put("averagesWithheld", false);
        }

        JsonObject verdicts = new JsonObject();
        for (String line : applicable) {
            verdicts.put(line, evaluate(line, criteria, row, cfg));
        }
        json.put("verdicts", verdicts);
        return json;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Criteria evaluation
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Every enabled criterion of one product line against one cohort.
     *
     * <p>Returns the criteria and a tally, never a score. The tally is "four of six met, one
     * indeterminate", which is a sentence somebody can act on, rather than "0.72", which is not.
     */
    private JsonObject evaluate(String productLine, List<Row> criteria, Row cohort, Settings cfg) {
        JsonArray results = new JsonArray();
        int met = 0, notMet = 0, indeterminate = 0;

        for (Row c : criteria) {
            if (!productLine.equals(c.getString("product_line"))) continue;
            if (Boolean.FALSE.equals(c.getBoolean("enabled")))     continue;

            String metric     = c.getString("metric");
            String comparison = c.getString("comparison");
            BigDecimal threshold = c.getBigDecimal("threshold");
            BigDecimal allowance = c.getBigDecimal("absolute_allowance");

            Measurement m = measure(metric, cohort, cfg);
            String status;
            if (m.indeterminate()) {
                status = "indeterminate";
                indeterminate++;
            } else if (passes(comparison, m.value(), threshold, m.rawCount(), allowance)) {
                status = "met";
                met++;
            } else {
                status = "not_met";
                notMet++;
            }

            results.add(new JsonObject()
                .put("id",         c.getLong("id"))
                .put("metric",     metric)
                .put("label",      c.getString("display_name"))
                .put("comparison", comparison)
                .put("threshold",  threshold == null ? null : threshold.doubleValue())
                .put("absoluteAllowance", allowance == null ? null : allowance.doubleValue())
                .put("actual",     m.value() == null ? null : m.value().doubleValue())
                .put("actualCount", m.rawCount())
                .put("status",     status)
                .put("note",       m.note())
                .put("rationale",  c.getString("rationale")));
        }

        return new JsonObject()
            .put("productLine",   productLine)
            .put("met",           met)
            .put("notMet",        notMet)
            .put("indeterminate", indeterminate)
            .put("total",         met + notMet + indeterminate)
            // A single word for the panel, derived from the tally and never from a weighting.
            .put("status", notMet == 0 && indeterminate == 0 && met > 0 ? "ready"
                         : notMet == 0 && met > 0                       ? "ready_with_gaps"
                         : met > notMet                                 ? "developing"
                                                                        : "insufficient")
            .put("criteria", results);
    }

    /** The cohort's display name, or its key when the server has no better name for it. */
    private static String label(Row row, String key) {
        String name = row.getColumnIndex("dimension_label") < 0
            ? null : row.getString("dimension_label");
        return name == null || name.isBlank() ? key : name;
    }

    /** A criterion's measured value, the count behind it, and why it may be unanswerable. */
    private record Measurement(BigDecimal value, Long rawCount, boolean indeterminate, String note) {
        static Measurement of(long count)   { return new Measurement(BigDecimal.valueOf(count), count, false, null); }
        static Measurement share(BigDecimal share, long count) { return new Measurement(share, count, false, null); }
        static Measurement unknown(String why) { return new Measurement(null, null, true, why); }
    }

    /**
     * Turns a criterion's metric name into a number taken from the cohort.
     *
     * <h2>Where indeterminate comes from</h2>
     *
     * <p>A concentration criterion is only a statement about something when enough of the cohort
     * carries an identifiable contributor. An erased contributor's several ratings look like
     * several different people, so concentration over a poorly attributed cohort is UNDERSTATED,
     * and a criterion that passed on understated evidence would be worse than one that declines to
     * answer. Below the configured coverage floor it reports indeterminate, and indeterminate is
     * not a pass.
     */
    private Measurement measure(String metric, Row cohort, Settings cfg) {
        long ratings    = nz(cohort.getLong("eligible_ratings"));
        long attributed = nz(cohort.getLong("attributed_ratings"));

        return switch (metric) {
            case "eligible_ratings"   -> Measurement.of(ratings);
            case "known_contributors" -> Measurement.of(nz(cohort.getLong("known_contributors")));
            case "rated_managers"     -> Measurement.of(nz(cohort.getLong("rated_managers")));
            case "distinct_companies" -> Measurement.of(nz(cohort.getLong("distinct_companies")));
            case "recent_ratings_90d" -> Measurement.of(nz(cohort.getLong("recent_ratings_90d")));
            case "historical_depth_days" -> {
                Long days = depthDays(cohort);
                yield days == null ? Measurement.unknown("No eligible rating in this cohort.")
                                   : Measurement.of(days);
            }
            // The last twelve months, which is the period the criterion's own wording is about.
            case "months_with_contributions" ->
                Measurement.of(nz(cohort.getInteger("months_with_contributions_12m")));

            case "largest_contributor_share" -> {
                if (ratings == 0) yield Measurement.unknown("No eligible ratings.");
                BigDecimal coverage = fractionDecimal(attributed, ratings);
                if (coverage.compareTo(cfg.attributionCoverageFloor) < 0) {
                    yield Measurement.unknown(
                        "Only " + pct(coverage) + " of this cohort's ratings carry an identifiable "
                      + "contributor, below the " + pct(cfg.attributionCoverageFloor)
                      + " floor. Concentration cannot be assessed and is not assumed to pass: an "
                      + "erased contributor's ratings look like several different people, so any "
                      + "figure here would understate concentration.");
                }
                Long top = cohort.getLong("largest_contributor_ratings");
                if (top == null) yield Measurement.unknown("No identifiable contributor in this cohort.");
                // Against the attributed population, because a contributor cannot hold a rating
                // that carries no contributor.
                yield Measurement.share(fractionDecimal(top, attributed), top);
            }

            case "largest_company_share" -> {
                if (ratings == 0) yield Measurement.unknown("No eligible ratings.");
                Long top = cohort.getLong("largest_company_ratings");
                if (top == null) yield Measurement.unknown("No rating in this cohort is attributed to an employer.");
                yield Measurement.share(fractionDecimal(top, ratings), top);
            }

            // Unreachable while readiness_criteria_metric_known holds, and a refusal rather than a
            // silent pass if it ever does not.
            default -> Measurement.unknown("Unknown metric: " + metric);
        };
    }

    /**
     * Whether a measured value clears its threshold.
     *
     * <p><b>The absolute allowance exists because a share alone is wrong at small n.</b> At the
     * company minimum of thirty eligible ratings, ten percent is three, and Rev 268 deliberately
     * allows one account two ratings of one manager, so an ordinary contributor with two
     * employments under two managers reaches four. An {@code at_most} criterion therefore passes
     * when either the share is within the threshold or the absolute count is within the allowance.
     */
    private static boolean passes(String comparison, BigDecimal value, BigDecimal threshold,
                                  Long rawCount, BigDecimal allowance) {
        if (value == null || threshold == null) return false;
        if ("at_least".equals(comparison)) return value.compareTo(threshold) >= 0;
        if (value.compareTo(threshold) <= 0) return true;
        return allowance != null && rawCount != null
            && BigDecimal.valueOf(rawCount).compareTo(allowance) <= 0;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Historical maturity
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * How deep one cohort's history is, window by window, and which comparisons it supports.
     *
     * <h2>Depth is not the same as a populated period</h2>
     *
     * <p>A window is available only when the cohort is old enough AND holds enough ratings inside
     * that window AND those ratings fall across enough distinct months. A cohort can therefore read
     * "24 months: not yet available" while holding a rating from three years ago, which is the
     * correct answer and the one a depth threshold alone cannot give.
     *
     * <h2>Each comparison period is judged on its own</h2>
     *
     * <p>A year-over-year comparison is not available because a cohort has twelve months of data.
     * It is available when the last twelve months and the twelve before them EACH hold enough
     * ratings across enough months. The previous period is evaluated against the same thresholds as
     * the current one, so a comparison can never be offered against a period that is nearly empty.
     */
    public Future<JsonObject> maturity(Dimension dim, String key) {
        return Future.all(repo.maturity(dim, key),
                          repo.span(dim, key),
                          repo.contributionMonths(dim, key, RECONSTRUCTED_MONTHS),
                          repo.reconstructedHistory(dim, key, RECONSTRUCTED_MONTHS),
                          repo.settings())
            .map(cf -> {
                List<Row> windows = cf.resultAt(0);
                Row span          = cf.resultAt(1);
                List<Row> months  = cf.resultAt(2);
                List<Row> series  = cf.resultAt(3);
                Settings cfg      = Settings.from(cf.resultAt(4));

                JsonArray windowsJson = new JsonArray();
                String capability = "Preliminary insights";
                Integer nextUnmet = null;

                for (Row w : windows) {
                    int wm            = w.getInteger("months");
                    long inWindow     = nz(w.getLong("ratings_in_window"));
                    int  monthsIn     = nz(w.getInteger("months_with_contributions"));
                    long prevWindow   = nz(w.getLong("ratings_in_previous_window"));
                    int  prevMonthsIn = nz(w.getInteger("months_with_contributions_previous"));
                    int  minRatings   = w.getInteger("min_ratings");
                    int  minMonths    = w.getInteger("min_months_with_contributions");

                    Long depth = depthDaysFrom(span);
                    boolean oldEnough = depth != null && depth >= (long) wm * 30;
                    boolean volume    = inWindow >= minRatings;
                    boolean spread    = monthsIn  >= minMonths;
                    boolean available = oldEnough && volume && spread;

                    // C3: the comparison needs BOTH periods, each on its own merits.
                    boolean previousSufficient = prevWindow >= minRatings && prevMonthsIn >= minMonths;

                    if (available) capability = w.getString("capability");
                    else if (nextUnmet == null) nextUnmet = wm;

                    List<String> unmet = new ArrayList<>();
                    if (!oldEnough) unmet.add("not enough elapsed history");
                    if (!volume)    unmet.add("only " + inWindow + " of " + minRatings + " eligible ratings in the window");
                    if (!spread)    unmet.add("contributions in only " + monthsIn + " of " + minMonths + " required months");

                    windowsJson.add(new JsonObject()
                        .put("months",      wm)
                        .put("label",       w.getString("display_name"))
                        .put("capability",  w.getString("capability"))
                        .put("available",   available)
                        .put("status",      available ? "available"
                                          : oldEnough ? "developing" : "not_yet_available")
                        .put("ratingsInWindow",   inWindow)
                        .put("minRatings",        minRatings)
                        .put("monthsWithContributions", monthsIn)
                        .put("minMonthsWithContributions", minMonths)
                        .put("contributorsInWindow", new JsonObject()
                            .put("known",        nz(w.getLong("known_contributors_in_window")))
                            .put("unattributed", nz(w.getLong("unattributed_in_window"))))
                        .put("ratedManagersInWindow", nz(w.getLong("rated_managers_in_window")))
                        .put("unmetReasons", new JsonArray(unmet))
                        // The period-over-period comparison this window would support.
                        .put("comparison", new JsonObject()
                            .put("available", available && previousSufficient)
                            .put("previousPeriodRatings", prevWindow)
                            .put("previousPeriodMonths",  prevMonthsIn)
                            .put("previousPeriodSufficient", previousSufficient)
                            .put("reason", available && previousSufficient
                                ? null
                                : !available
                                    ? "The current period is not yet sufficient."
                                    : "The current period is sufficient but the period before it "
                                    + "holds only " + prevWindow + " eligible ratings across "
                                    + prevMonthsIn + " months, so there is nothing sound to "
                                    + "compare against.")));
                }

                return new JsonObject()
                    .put("dimension", dim.key)
                    .put("key",       key)
                    .put("capability", capability)
                    .put("span", new JsonObject()
                        .put("earliestRatingAt", iso(span == null ? null : span.getOffsetDateTime("earliest_rating_at")))
                        .put("latestRatingAt",   iso(span == null ? null : span.getOffsetDateTime("latest_rating_at")))
                        .put("historicalDepthDays", depthDaysFrom(span))
                        .put("eligibleRatings", span == null ? 0L : nz(span.getLong("eligible_ratings")))
                        .put("monthsWithContributions", span == null ? 0 : nz(span.getInteger("months_with_contributions")))
                        .put("monthsSpanned", span == null ? 0 : nz(span.getInteger("months_spanned"))))
                    .put("windows",   windowsJson)
                    .put("gaps",      gapsJson(months, span))
                    .put("projections", projections(series, windows, span, nextUnmet))
                    .put("reconstructedHistory", reconstructedJson(series))
                    .put("settings", cfg.toJson());
            });
    }

    /**
     * The calendar months inside the cohort's span that carry no eligible rating.
     *
     * <p>A gap is not the same as a short history, and a buyer who is sold "two years of data"
     * should not discover that eight of those months are empty.
     */
    private JsonArray gapsJson(List<Row> months, Row span) {
        JsonArray out = new JsonArray();
        if (span == null || span.getOffsetDateTime("earliest_rating_at") == null) return out;

        java.util.Set<LocalDate> present = new java.util.LinkedHashSet<>();
        for (Row m : months) present.add(m.getLocalDate("month").withDayOfMonth(1));

        LocalDate cursor = span.getOffsetDateTime("earliest_rating_at")
                               .toLocalDate().withDayOfMonth(1);
        LocalDate end    = LocalDate.now(ZoneId.of("UTC")).withDayOfMonth(1);
        LocalDate runFrom = null;
        int longest = 0, current = 0;

        while (!cursor.isAfter(end)) {
            if (present.contains(cursor)) {
                if (runFrom != null) {
                    out.add(new JsonObject()
                        .put("from", runFrom.toString())
                        .put("to",   cursor.minusMonths(1).toString())
                        .put("months", current));
                    runFrom = null; current = 0;
                }
            } else {
                if (runFrom == null) runFrom = cursor;
                current++;
                longest = Math.max(longest, current);
            }
            cursor = cursor.plusMonths(1);
        }
        if (runFrom != null) {
            out.add(new JsonObject()
                .put("from", runFrom.toString())
                .put("to",   end.toString())
                .put("months", current));
        }
        // The longest gap rides on the array rather than beside it so a caller cannot read one
        // without the other.
        return new JsonArray().add(new JsonObject()
            .put("longestGapMonths", longest)
            .put("ranges", out));
    }

    /**
     * When the next unmet maturity window is projected to open.
     *
     * <h2>What this is honest about</h2>
     *
     * <p>A straight line through the recent months, nothing more. It assumes the current rate
     * continues, models no seasonality, no campaign and no data cleanup, and says so. Where the
     * recent rate is flat or falling, or where there are too few months to fit, it reports that
     * there is no reliable projection rather than printing a date that reads as a promise.
     */
    private JsonObject projections(List<Row> series, List<Row> windows, Row span, Integer nextUnmet) {
        JsonObject out = new JsonObject()
            .put("assumptions",
                 "A straight line through the last 6 complete months. Assumes the current "
               + "contribution rate continues. No seasonality, campaign or data cleanup is "
               + "modelled.");

        if (nextUnmet == null) {
            return out.put("available", false)
                      .put("reason", "Every configured window is already available.");
        }

        // The last six COMPLETE months. The current month is partial and would drag the fit down.
        List<Long> recent = new ArrayList<>();
        for (Row r : series) {
            if (Boolean.TRUE.equals(r.getBoolean("partial"))) continue;
            recent.add(nz(r.getLong("ratings")));
        }
        if (recent.size() < 6) {
            return out.put("available", false)
                      .put("nextWindowMonths", nextUnmet)
                      .put("reason", "Fewer than 6 complete months of history: too little to fit a rate to.");
        }
        List<Long> tail = recent.subList(recent.size() - 6, recent.size());
        long sum = 0;
        for (long n : tail) sum += n;
        double perMonth = sum / 6.0;

        if (perMonth <= 0) {
            return out.put("available", false)
                      .put("nextWindowMonths", nextUnmet)
                      .put("reason", "No eligible ratings in the last 6 complete months: no reliable projection.");
        }

        Row target = null;
        for (Row w : windows) if (w.getInteger("months") == nextUnmet) target = w;
        if (target == null) {
            return out.put("available", false).put("reason", "That window is no longer configured.");
        }

        long shortfall = Math.max(0, target.getInteger("min_ratings") - nz(target.getLong("ratings_in_window")));
        long monthsToVolume = (long) Math.ceil(shortfall / perMonth);

        // Elapsed history cannot be bought with contributions: a 24-month window needs 24 months.
        Long depth = depthDaysFrom(span);
        long monthsToDepth = depth == null ? nextUnmet
                           : Math.max(0, nextUnmet - (depth / 30));

        long months = Math.max(monthsToVolume, monthsToDepth);
        return out.put("available", true)
                  .put("nextWindowMonths", nextUnmet)
                  .put("nextWindowLabel",  target.getString("display_name"))
                  .put("ratingsPerMonth",  round2(perMonth))
                  .put("ratingsShortfall", shortfall)
                  .put("monthsToVolume",   monthsToVolume)
                  .put("monthsToElapsedHistory", monthsToDepth)
                  .put("projectedDate",    LocalDate.now(ZoneId.of("UTC")).plusMonths(months).toString())
                  .put("limitedBy", monthsToDepth >= monthsToVolume ? "elapsed_history" : "contribution_volume");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // History
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Both histories, side by side and explicitly labelled as different facts.
     *
     * <p><b>They are never concatenated into one series.</b> The reconstruction is revised every
     * time it is recomputed, because it reads the ratings that are eligible NOW; the snapshot is
     * not, because it recorded what was eligible THEN. Joining them would produce a line whose
     * early half silently changes whenever a rating is deleted.
     */
    public Future<JsonObject> history(Dimension dim, String key, int windowMonths) {
        return Future.all(repo.reconstructedHistory(dim, key, RECONSTRUCTED_MONTHS),
                          repo.observedHistory(dim, key, windowMonths),
                          repo.snapshotRuns(60))
            .map(cf -> {
                List<Row> reconstructed = cf.resultAt(0);
                List<Row> observed      = cf.resultAt(1);
                List<Row> runs          = cf.resultAt(2);

                JsonArray observedJson = new JsonArray();
                for (Row r : observed) {
                    Long contributors = r.getLong("known_contributors");
                    observedJson.add(new JsonObject()
                        .put("date",             r.getLocalDate("snapshot_date").toString())
                        .put("eligibleRatings",  r.getLong("eligible_ratings"))
                        // NULL is withheld by policy, which is not zero. Carried through as null so
                        // a chart cannot plot a withheld count as a fall to nothing.
                        .put("knownContributors", contributors)
                        .put("contributorsWithheld", contributors == null)
                        .put("unattributedRatings", r.getLong("unattributed_ratings"))
                        .put("ratedManagers",    r.getLong("rated_managers"))
                        .put("distinctCompanies", r.getLong("distinct_companies"))
                        .put("belowMinimumCohort", r.getBoolean("below_minimum_cohort"))
                        .put("reportingTimezone", r.getString("reporting_timezone"))
                        .put("classificationAsOf", r.getJsonObject("classification_as_of")));
                }

                JsonArray runsJson = new JsonArray();
                for (Row r : runs) {
                    runsJson.add(new JsonObject()
                        .put("date",     r.getLocalDate("snapshot_date").toString())
                        .put("outcome",  r.getString("outcome"))
                        .put("rowsWritten", r.getLong("rows_written"))
                        .put("finishedAt", iso(r.getOffsetDateTime("finished_at")))
                        .put("detail",   r.getString("detail")));
                }

                return new JsonObject()
                    .put("dimension", dim.key)
                    .put("key",       key)
                    .put("reconstructed", new JsonObject()
                        .put("kind",  "reconstructed")
                        .put("asOf",  LocalDate.now(ZoneId.of("UTC")).toString())
                        .put("limitation",
                             "Reconstructed from the contribution timestamps of ratings that are "
                           + "eligible today. It cannot see ratings since deleted, past "
                           + "eligibility states or past classifications, so it understates past "
                           + "volume and applies today's classifications to earlier months.")
                        .put("points", reconstructedJson(reconstructed)))
                    .put("observed", new JsonObject()
                        .put("kind", "observed")
                        .put("windowMonths", windowMonths)
                        .put("limitation",
                             "What the dataset actually contained on each date. Begins at the "
                           + "first published snapshot; a date with no point is a capture that did "
                           + "not run or did not finish, which the runs below distinguish from a "
                           + "quiet day.")
                        .put("points", observedJson))
                    .put("runs", runsJson);
            });
    }

    private static JsonArray reconstructedJson(List<Row> rows) {
        JsonArray out = new JsonArray();
        for (Row r : rows) {
            out.add(new JsonObject()
                .put("bucket",  r.getLocalDate("bucket").toString())
                .put("partial", r.getBoolean("partial"))
                .put("ratings", r.getLong("ratings"))
                .put("knownContributors", r.getLong("known_contributors"))
                .put("unattributed",      r.getLong("unattributed"))
                .put("ratedManagers",     r.getLong("rated_managers")));
        }
        return out;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Leave-one-out benchmarking
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * One company against its industry, with that company excluded from the benchmark.
     *
     * <h2>Additive and non-additive, and why the distinction is not pedantry</h2>
     *
     * <p>Rating counts and category sums are additive: the industry's sum minus the company's sum
     * is the sum over everybody else. Distinct contributors, distinct managers and concentration
     * are NOT. The same contributor can appear in both terms and a maximum is not a sum, so
     * subtracting them produces a number that is wrong rather than approximate.
     *
     * <p>So the excluded cohort is computed DIRECTLY for the one company being compared, rather
     * than precomputed for every company-against-industry pair, which would be quadratic in
     * companies. Both families are labelled in the response so a consumer cannot mistake one for
     * the other.
     */
    public Future<JsonObject> benchmark(long companyId) {
        return Future.all(repo.benchmarkExcluding(companyId),
                          repo.benchmarkConcentrationExcluding(companyId),
                          repo.settings())
            .map(cf -> {
                Row bench = cf.resultAt(0);
                Row conc  = cf.resultAt(1);
                Settings cfg = Settings.from(cf.resultAt(2));

                if (bench == null || bench.getString("industry") == null) {
                    return new JsonObject()
                        .put("companyId", companyId)
                        .put("available", false)
                        .put("reason", "This company has no industry classification, so there is "
                                     + "no benchmark cohort to compare it against.");
                }

                long ratings = nz(bench.getLong("eligible_ratings"));
                boolean belowMin = ratings < cfg.minCohortRatings
                    || nz(bench.getLong("known_contributors")) < cfg.minCohortContributors;

                JsonObject additive = new JsonObject()
                    .put("eligibleRatings", ratings)
                    .put("categoryAverages", belowMin ? null : benchmarkAverages(bench))
                    .put("averagesWithheld", belowMin)
                    .put("method", "subtraction_equivalent")
                    .put("methodNote",
                         "Rating counts and category sums are additive, so the benchmark excluding "
                       + "this company is the industry total minus its contribution. Computed "
                       + "directly here because the rows are already being scanned.");

                JsonObject nonAdditive = new JsonObject()
                    .put("knownContributors", bench.getLong("known_contributors"))
                    .put("unattributedRatings", bench.getLong("unattributed_ratings"))
                    .put("ratedManagers",     bench.getLong("rated_managers"))
                    .put("distinctCompanies", bench.getLong("distinct_companies"))
                    .put("largestContributorRatings",
                         conc == null ? null : conc.getLong("largest_contributor_ratings"))
                    .put("largestCompanyRatings",
                         conc == null ? null : conc.getLong("largest_company_ratings"))
                    .put("method", "direct_query")
                    .put("methodNote",
                         "Distinct counts and concentration cannot be obtained by subtraction: the "
                       + "same contributor or manager can appear in both terms and a maximum is "
                       + "not a sum. These are computed over the excluded cohort directly.");

                return new JsonObject()
                    .put("companyId", companyId)
                    .put("available", true)
                    .put("industry",  bench.getString("industry"))
                    .put("benchmarkExcludesSubject", true)
                    .put("additive",    additive)
                    .put("nonAdditive", nonAdditive);
            });
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Configuration
    // ─────────────────────────────────────────────────────────────────────────

    public Future<JsonObject> criteria() {
        return Future.all(repo.criteria(), repo.productLines(), repo.maturityWindows(), repo.settings())
            .map(cf -> {
                List<Row> criteria = cf.resultAt(0);
                List<Row> lines    = cf.resultAt(1);
                List<Row> windows  = cf.resultAt(2);
                Settings  cfg      = Settings.from(cf.resultAt(3));

                JsonArray c = new JsonArray();
                for (Row r : criteria) c.add(criterionJson(r));

                JsonArray l = new JsonArray();
                for (Row r : lines) {
                    l.add(new JsonObject()
                        .put("key",   r.getString("key"))
                        .put("label", r.getString("display_name"))
                        .put("dimensionTypes", new JsonArray(List.of(r.getArrayOfStrings("dimension_types"))))
                        .put("buyerCategories", r.getString("buyer_categories"))
                        .put("rationale", r.getString("rationale"))
                        .put("enabled", r.getBoolean("enabled")));
                }

                JsonArray w = new JsonArray();
                for (Row r : windows) {
                    w.add(new JsonObject()
                        .put("months", r.getInteger("months"))
                        .put("label",  r.getString("display_name"))
                        .put("capability", r.getString("capability"))
                        .put("minRatings", r.getInteger("min_ratings"))
                        .put("minMonthsWithContributions", r.getInteger("min_months_with_contributions")));
                }

                return new JsonObject()
                    .put("criteria", c)
                    .put("productLines", l)
                    .put("maturityWindows", w)
                    .put("settings", cfg.toJson())
                    .put("note",
                         "These are initial commercial screening thresholds. They are not "
                       + "validated standards, not guarantees of anonymity and not a legal "
                       + "clearance. Editing one re-evaluates immediately.");
            });
    }

    /**
     * Changes one criterion's threshold, allowance or enabled flag.
     *
     * <p>The metric and the comparison are not editable. They decide which code path evaluates the
     * criterion, and repointing a criterion at another metric would turn a settings screen into a
     * way to make a criterion measure something other than what its label says.
     */
    public Future<JsonObject> updateCriterion(long id, BigDecimal threshold,
                                              BigDecimal allowance, Boolean enabled) {
        if (threshold != null && threshold.signum() < 0) {
            return Future.failedFuture(ServiceException.badRequest("Threshold must not be negative"));
        }
        if (allowance != null && allowance.signum() < 0) {
            return Future.failedFuture(ServiceException.badRequest("Allowance must not be negative"));
        }
        if (threshold == null && allowance == null && enabled == null) {
            return Future.failedFuture(ServiceException.badRequest(
                "Nothing to change: send threshold, absoluteAllowance or enabled"));
        }
        return repo.updateCriterion(id, threshold, allowance, enabled)
            .compose(row -> row == null
                ? Future.failedFuture(ServiceException.notFound("No criterion with id " + id))
                : Future.succeededFuture(criterionJson(row)));
    }

    private static JsonObject criterionJson(Row r) {
        BigDecimal threshold = r.getBigDecimal("threshold");
        BigDecimal allowance = r.getBigDecimal("absolute_allowance");
        return new JsonObject()
            .put("id",          r.getLong("id"))
            .put("productLine", r.getString("product_line"))
            .put("metric",      r.getString("metric"))
            .put("label",       r.getString("display_name"))
            .put("comparison",  r.getString("comparison"))
            .put("threshold",   threshold == null ? null : threshold.doubleValue())
            .put("absoluteAllowance", allowance == null ? null : allowance.doubleValue())
            .put("rationale",   r.getString("rationale"))
            .put("enabled",     r.getBoolean("enabled"))
            .put("updatedAt",   iso(r.getOffsetDateTime("updated_at")));
    }

    /** Statuses a person may set. Nothing computes a privacy verdict. */
    private static final List<String> PRIVACY_STATUSES =
        List.of("not_assessed", "under_review", "cleared", "blocked");

    public Future<JsonObject> setPrivacyStatus(String dimensionType, String dimensionKey,
                                               String status, String note, UUID adminId) {
        Dimension dim = Dimension.of(dimensionType);
        if (dim == null) {
            return Future.failedFuture(ServiceException.badRequest("Unknown dimension: " + dimensionType));
        }
        if (dimensionKey == null || dimensionKey.isBlank()) {
            return Future.failedFuture(ServiceException.badRequest("A dimension key is required"));
        }
        if (!PRIVACY_STATUSES.contains(status)) {
            return Future.failedFuture(ServiceException.badRequest(
                "Unknown status: use " + String.join(", ", PRIVACY_STATUSES)));
        }
        return repo.setPrivacyStatus(dim.key, dimensionKey, status, note, adminId)
            .map(r -> new JsonObject()
                .put("dimension", r.getString("dimension_type"))
                .put("key",       r.getString("dimension_key"))
                .put("status",    r.getString("status"))
                .put("note",      r.getString("note"))
                .put("assessedAt", iso(r.getOffsetDateTime("assessed_at")))
                .put("reminder",
                     "Privacy readiness is independent of data sufficiency. Meeting a numerical "
                   + "threshold does not mean data is safe or appropriate to sell."));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Snapshot capture
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Captures one day's snapshot: every cohort of every kind, at all time and over twelve months.
     *
     * <h2>Atomic, and that is the whole reason this is a transaction</h2>
     *
     * <p>Rows are written with {@code published_at} NULL and one statement at the end of the same
     * transaction publishes the whole date. A capture that fails halfway leaves rows no reader can
     * see, rather than a day that appears to have lost two thirds of its cohorts. Readers filter on
     * {@code published_at IS NOT NULL} for exactly this reason.
     *
     * <h2>Why contributor counts go missing for small cohorts, on purpose</h2>
     *
     * <p>They are not captured at all below the minimum cohort size, and the column is NULL rather
     * than zero. If a small cohort's contributor count fell by one between two days while its
     * rating count did not move, the difference would disclose that somebody erased their account,
     * and in a cohort of twenty it would narrow which one. The count is the only field that leaks
     * this, so the count is the field that is not kept.
     *
     * <h2>Idempotent per date</h2>
     *
     * <p>A second capture for a date that already succeeded is a no-op. The primary key would
     * refuse the rows anyway, and the append-only trigger would refuse any attempt to revise them,
     * so the only thing left to decide is whether to make noise about a scheduled job that merely
     * ran twice. It does not.
     */
    public Future<JsonObject> capture(LocalDate date) {
        if (pool == null) {
            return Future.failedFuture(ServiceException.forbidden(
                "Snapshot capture is not configured in this process"));
        }
        return repo.settings().compose(settings -> {
            Settings cfg = Settings.from(settings);
            LocalDate day = date != null ? date : LocalDate.now(ZoneId.of(cfg.reportingTimezone));

            return repo.beginRun(day, cfg.reportingTimezone).compose(proceed -> {
                if (!proceed) {
                    return Future.succeededFuture(new JsonObject()
                        .put("date", day.toString())
                        .put("outcome", "skipped")
                        .put("detail", "A snapshot for this date has already been published."));
                }

                List<Future<List<Row>>> reads = new ArrayList<>();
                List<Dimension> dims = List.of(Dimension.values());
                for (Dimension d : dims)
                    for (int w : SNAPSHOT_WINDOWS) reads.add(repo.cohorts(d, w));

                return Future.all(new ArrayList<>(reads)).compose(cf -> {
                    List<Tuple> batch = new ArrayList<>();
                    int i = 0;
                    for (Dimension d : dims) {
                        for (int w : SNAPSHOT_WINDOWS) {
                            List<Row> rows = cf.resultAt(i++);
                            for (Row row : rows) batch.add(snapshotTuple(day, d, w, row, cfg));
                        }
                    }

                    return pool.withTransaction(tx ->
                            repo.writeSnapshotRows(tx, batch)
                                .compose(ignored -> repo.publishSnapshot(tx, day)))
                        .compose(published -> repo
                            .finishRun(day, "ok", published, dims.size(),
                                       "Captured " + batch.size() + " row(s) across "
                                     + dims.size() + " dimension(s) and "
                                     + SNAPSHOT_WINDOWS.length + " window(s).")
                            .map(v -> new JsonObject()
                                .put("date", day.toString())
                                .put("outcome", "ok")
                                .put("rowsWritten", published)
                                .put("reportingTimezone", cfg.reportingTimezone)))
                        .recover(err -> repo
                            .finishRun(day, "failed", 0, 0, String.valueOf(err.getMessage()))
                            // The original failure, not the bookkeeping's success: a capture that
                            // failed must fail its caller even though the run record wrote fine.
                            .compose(v -> Future.failedFuture(err)));
                });
            });
        });
    }

    /** One snapshot row, in the column order {@code writeSnapshotRows} declares. */
    private Tuple snapshotTuple(LocalDate day, Dimension dim, int windowMonths,
                                Row row, Settings cfg) {
        long ratings = nz(row.getLong("eligible_ratings"));
        long known   = nz(row.getLong("known_contributors"));
        boolean belowMin = ratings < cfg.minCohortRatings || known < cfg.minCohortContributors;

        JsonObject coverage = new JsonObject()
            .put("industry",    numerator(row, "classified_industry", ratings))
            .put("roleFamily",  numerator(row, "classified_role_family", ratings))
            .put("seniority",   numerator(row, "classified_seniority", ratings))
            .put("country",     numerator(row, "classified_country", ratings))
            .put("attribution", numerator(row, "attributed_ratings", ratings))
            .put("employer",    new JsonObject()
                .put("covered", ratings - nz(row.getLong("unattributable_ratings")))
                .put("total",   ratings));

        /*
          The labels this row was captured under, so a reclassification next year shows up as a
          CHANGE in the series rather than silently rewriting what this cohort looked like today.
        */
        JsonObject asOf = new JsonObject()
            .put("dimension", dim.key)
            .put("key",       row.getString("dimension_key"))
            .put("capturedUnder", "classification in force on " + day);

        /*
          java.util.Arrays.asList, NOT List.of. List.of refuses null elements, and a withheld
          contributor count is EXACTLY a null: the whole point of the small-cohort rule is that
          the column is absent rather than zero. List.of turns that policy into a
          NullPointerException on the first small cohort.
        */
        return Tuple.tuple(java.util.Arrays.asList(
            day,
            dim.key,
            String.valueOf(row.getString("dimension_key")),
            windowMonths,
            ratings,
            AnalyticsReadinessRepository.categorySums(row, "sum_", "cnt_"),
            distributionJson(row),
            // NULL, deliberately, below the minimum. See this method's javadoc.
            belowMin ? null : known,
            nz(row.getLong("unattributed_ratings")),
            nz(row.getLong("unattributed_anonymous")),
            nz(row.getLong("unattributed_erased")),
            nz(row.getLong("unattributed_unlinked")),
            nz(row.getLong("rated_managers")),
            nz(row.getLong("distinct_companies")),
            belowMin ? null : row.getLong("largest_contributor_ratings"),
            belowMin ? null : row.getLong("largest_company_ratings"),
            nz(row.getInteger("months_with_contributions")),
            row.getOffsetDateTime("earliest_rating_at"),
            row.getOffsetDateTime("latest_rating_at"),
            coverage,
            belowMin,
            asOf,
            cfg.reportingTimezone));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Shaping helpers
    // ─────────────────────────────────────────────────────────────────────────

    /** The platform's configurable thresholds, read once per request. */
    private record Settings(int minCohortRatings, int minCohortContributors,
                            BigDecimal attributionCoverageFloor, String reportingTimezone) {

        static Settings from(Row r) {
            return new Settings(
                r.getInteger("analytics_min_cohort_ratings"),
                r.getInteger("analytics_min_cohort_contributors"),
                r.getBigDecimal("analytics_attribution_coverage_floor"),
                r.getString("analytics_reporting_timezone"));
        }

        JsonObject toJson() {
            return new JsonObject()
                .put("minCohortRatings",      minCohortRatings)
                .put("minCohortContributors", minCohortContributors)
                .put("attributionCoverageFloor", attributionCoverageFloor.doubleValue())
                .put("reportingTimezone",     reportingTimezone)
                .put("note",
                     "The minimum cohort is an internal exploration threshold. It governs when "
                   + "this dashboard shows an average, and it is not a disclosure threshold, a "
                   + "publication threshold or an anonymity guarantee.");
        }
    }

    /**
     * A contributor figure, always as a range.
     *
     * <p>The true number is at least what is known and at most known plus unattributed, and nothing
     * narrows it further without reconstructing who wrote the unattributed ratings, which is
     * exactly what account erasure forbids. The breakdown is available on manager ratings only:
     * {@code company_reviews} and {@code interview_reviews} carry no {@code author_erased} column,
     * so there an erased contribution and a genuinely anonymous one are indistinguishable.
     */
    private static JsonObject contributorRange(Row row) {
        if (row == null) {
            return new JsonObject().put("known", 0L).put("atMost", 0L).put("unattributed", 0L);
        }
        long known = nz(row.getLong("known_contributors"));
        long unattributed = nz(row.getLong("unattributed_ratings"));
        return new JsonObject()
            .put("known",        known)
            .put("atMost",       known + unattributed)
            .put("unattributed", unattributed)
            .put("breakdown", new JsonObject()
                .put("anonymous", nz(row.getLong("unattributed_anonymous")))
                .put("erased",    nz(row.getLong("unattributed_erased")))
                .put("unlinked",  nz(row.getLong("unattributed_unlinked"))))
            .put("note",
                 "At least the known figure, at most known plus unattributed. Narrowing it further "
               + "would mean reconstructing who wrote the unattributed ratings, which account "
               + "erasure exists to prevent.");
    }

    /** Concentration, with the denominator it rests on and whether it can be assessed at all. */
    private static JsonObject concentrationJson(Row row, Settings cfg) {
        long ratings    = nz(row.getLong("eligible_ratings"));
        long attributed = nz(row.getLong("attributed_ratings"));
        BigDecimal coverage = ratings == 0 ? BigDecimal.ZERO : fractionDecimal(attributed, ratings);
        boolean assessable = ratings > 0 && coverage.compareTo(cfg.attributionCoverageFloor) >= 0;

        Long topContributor = row.getLong("largest_contributor_ratings");
        Long topCompany     = row.getLong("largest_company_ratings");

        return new JsonObject()
            .put("assessable", assessable)
            .put("attributionCoverage", coverage.doubleValue())
            .put("attributionCoverageFloor", cfg.attributionCoverageFloor.doubleValue())
            .put("attributedRatings", attributed)
            .put("eligibleRatings",   ratings)
            .put("largestContributorRatings", topContributor)
            .put("largestContributorShare",
                 !assessable || topContributor == null || attributed == 0 ? null
                     : fractionDecimal(topContributor, attributed).doubleValue())
            .put("largestCompanyRatings", topCompany)
            .put("largestCompanyShare",
                 topCompany == null || ratings == 0 ? null
                     : fractionDecimal(topCompany, ratings).doubleValue())
            .put("reason", assessable ? null
                 : "Too few of this cohort's ratings carry an identifiable contributor for "
                 + "concentration to mean anything. Reported as indeterminate rather than as a "
                 + "pass, because an erased contributor's ratings look like several different "
                 + "people and any figure here would understate concentration.");
    }

    private static JsonObject distributionJson(Row row) {
        JsonObject out = new JsonObject();
        for (int n = 1; n <= 5; n++) out.put(String.valueOf(n), nz(row.getLong("dist_" + n)));
        return out;
    }

    private static JsonObject categoryAverages(Row row) {
        JsonObject out = new JsonObject();
        for (String c : AnalyticsReadinessRepository.CATEGORIES) {
            BigDecimal sum = row.getBigDecimal("sum_" + c);
            long count = nz(row.getLong("cnt_" + c));
            out.put(c, count == 0 || sum == null ? null
                : sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP).doubleValue());
        }
        return out;
    }

    private static JsonObject benchmarkAverages(Row row) {
        JsonObject out = new JsonObject();
        for (String c : AnalyticsReadinessRepository.CATEGORIES) {
            BigDecimal sum = row.getBigDecimal("sum_" + c);
            long count = nz(row.getLong("cnt_" + c));
            out.put(c, count == 0 || sum == null ? null
                : sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP).doubleValue());
        }
        return out;
    }

    private static JsonObject coverageJson(Row r) {
        long total = nz(r.getLong("total_ratings"));
        return new JsonObject()
            .put("totalEligibleRatings", total)
            .put("attributedToEmployer", numerator(r, "attributed_to_company", total))
            .put("industry",             numerator(r, "classified_industry", total))
            .put("roleFamily",           numerator(r, "classified_role_family", total))
            .put("seniority",            numerator(r, "classified_seniority", total))
            .put("country",              numerator(r, "has_country", total))
            .put("attributedToContributor", numerator(r, "attributed_to_contributor", total))
            .put("companiesWithIndustry", new JsonObject()
                .put("covered", nz(r.getLong("companies_with_industry")))
                .put("total",   nz(r.getLong("companies_total"))));
    }

    private static JsonObject freshnessJson(Row r, Settings cfg) {
        return new JsonObject()
            .put("latestSnapshotDate",
                 r.getLocalDate("latest_snapshot_date") == null ? null
                     : r.getLocalDate("latest_snapshot_date").toString())
            .put("earliestSnapshotDate",
                 r.getLocalDate("earliest_snapshot_date") == null ? null
                     : r.getLocalDate("earliest_snapshot_date").toString())
            .put("publishedSnapshotDays", nz(r.getLong("published_snapshot_days")))
            .put("lastRunOutcome",    r.getString("last_run_outcome"))
            .put("lastRunFinishedAt", iso(r.getOffsetDateTime("last_run_finished_at")))
            .put("failedRuns",        nz(r.getLong("failed_runs")))
            .put("companyStatsUpdatedAt", iso(r.getOffsetDateTime("company_stats_updated_at")))
            .put("lastMaintenanceFinishedAt", iso(r.getOffsetDateTime("last_maintenance_finished_at")))
            .put("lastMaintenanceOutcome",    r.getString("last_maintenance_outcome"))
            .put("reportingTimezone", cfg.reportingTimezone)
            .put("currentFiguresAreLive", true)
            .put("note",
                 "The figures on this page are computed live from the source tables. The snapshot "
               + "dates describe the observed history only.");
    }

    /**
     * The product panels: what each product could be, who might buy it, and what is missing.
     *
     * <p>A panel's status is the best status any cohort of its kind reaches, and the candidate
     * count is how many reach "ready" or "ready with gaps". Deliberately NOT an average over
     * cohorts: one strong industry is a commercial opportunity even where the mean is weak, and
     * averaging would hide exactly the thing this page exists to find.
     */
    private JsonObject productLinesJson(List<Row> lines, List<Row> criteria,
                                        List<Row> privacy, Settings cfg) {
        JsonArray out = new JsonArray();
        for (Row line : lines) {
            out.add(new JsonObject()
                .put("key",   line.getString("key"))
                .put("label", line.getString("display_name"))
                .put("dimensionTypes", new JsonArray(List.of(line.getArrayOfStrings("dimension_types"))))
                .put("buyerCategories", line.getString("buyer_categories"))
                .put("rationale", line.getString("rationale"))
                .put("enabled",   line.getBoolean("enabled"))
                .put("criteriaCount", (int) criteria.stream()
                    .filter(c -> line.getString("key").equals(c.getString("product_line")))
                    .filter(c -> !Boolean.FALSE.equals(c.getBoolean("enabled")))
                    .count())
                .put("demandNote",
                     "Potential buyers, not established buyers. Willingness to pay is established "
                   + "through customer conversations."));
        }
        return new JsonObject()
            .put("lines", out)
            .put("note",
                 "Candidate counts per product line are returned by the dimension endpoints, which "
               + "evaluate each cohort against this line's criteria.");
    }

    private static Map<String, String> privacyIndex(List<Row> rows, Dimension dim) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Row r : rows) {
            if (dim.key.equals(r.getString("dimension_type"))) {
                out.put(r.getString("dimension_key"), r.getString("status"));
            }
        }
        return out;
    }

    private static List<String> linesFor(List<Row> lines, Dimension dim) {
        List<String> out = new ArrayList<>();
        for (Row r : lines) {
            if (Boolean.FALSE.equals(r.getBoolean("enabled"))) continue;
            for (String t : r.getArrayOfStrings("dimension_types")) {
                if (dim.key.equals(t)) { out.add(r.getString("key")); break; }
            }
        }
        return out;
    }

    private static JsonObject numerator(Row row, String column, long total) {
        return new JsonObject().put("covered", nz(row.getLong(column))).put("total", total);
    }

    private static JsonObject fraction(Long covered, long total) {
        return new JsonObject().put("covered", nz(covered)).put("total", total);
    }

    private static BigDecimal fractionDecimal(long part, long whole) {
        if (whole == 0) return BigDecimal.ZERO;
        return BigDecimal.valueOf(part)
            .divide(BigDecimal.valueOf(whole), 4, RoundingMode.HALF_UP);
    }

    private static String pct(BigDecimal fraction) {
        return fraction.multiply(BigDecimal.valueOf(100))
                       .setScale(0, RoundingMode.HALF_UP) + "%";
    }

    private static Long depthDays(Row row) {
        return depthFrom(row.getOffsetDateTime("earliest_rating_at"));
    }

    private static Long depthDaysFrom(Row span) {
        return span == null ? null : depthFrom(span.getOffsetDateTime("earliest_rating_at"));
    }

    private static Long depthFrom(OffsetDateTime earliest) {
        return earliest == null ? null : ChronoUnit.DAYS.between(earliest, OffsetDateTime.now());
    }

    private static String iso(OffsetDateTime t) {
        return t == null ? null : t.toString();
    }

    private static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static long nz(Long v) { return v == null ? 0L : v; }
    private static int  nz(Integer v) { return v == null ? 0 : v; }
}
