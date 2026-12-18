-- ─────────────────────────────────────────────────────────────────────────────
-- V140  ANALYTICS READINESS
--
-- The admin-only surface that assesses, from real data, how close the platform
-- is to being able to commercialise workplace analytics.
--
-- The design is /home/noragrats/b2-verification/DESIGN_ANALYTICS_READINESS.md.
-- Read section 4 of it before touching anything here that counts contributors.
--
-- WHAT THIS MIGRATION IS AND IS NOT.
--
-- It adds configuration (product lines, criteria, maturity windows), an
-- APPEND-ONLY snapshot record, a run log, a privacy-status record, and four
-- settings columns. It adds no projection of current state: current figures are
-- live queries over the source tables, which is the first rung of the section 21
-- escalation path and the right one for a surface a handful of admins read.
--
-- It changes no existing table's semantics. The only touch to a shared table is
-- one partial index on `reviews` and four nullable columns on the one-row
-- `platform_settings`, both of which section 10 lists as backward compatible.
-- RMM reads every object created here and writes none of them.
--
-- Idempotent throughout: every statement is IF NOT EXISTS or ON CONFLICT, so a
-- re-run after a partial failure changes nothing.
-- ─────────────────────────────────────────────────────────────────────────────


-- ── 1. SETTINGS ─────────────────────────────────────────────────────────────
--
-- On platform_settings rather than a new table, because a second settings table
-- is a second place to look. Nullable with application-side defaults would give
-- two answers; NOT NULL with a default gives one.
--
-- THE MINIMUM COHORT IS AN INTERNAL EXPLORATION THRESHOLD AND NOTHING MORE.
-- It governs when this dashboard will show an average or a contributor count to
-- an admin. It is not a disclosure threshold, not a publication threshold and
-- not an anonymity guarantee, and no surface built on it may imply otherwise.

ALTER TABLE platform_settings
  ADD COLUMN IF NOT EXISTS analytics_min_cohort_ratings INTEGER NOT NULL DEFAULT 5,
  ADD COLUMN IF NOT EXISTS analytics_min_cohort_contributors INTEGER NOT NULL DEFAULT 3,
  /*
    Below this share of ratings carrying an identifiable contributor, a
    concentration criterion cannot be assessed and reports INDETERMINATE rather
    than passing.

    0.70 means: at least seventy percent of the cohort's eligible ratings must
    carry a user_id before "the largest contributor wrote at most ten percent"
    is a statement about anything. An erased contributor's several ratings look
    like several different people, so concentration over a poorly attributed
    cohort is UNDERSTATED, and a criterion that silently passed on understated
    evidence would be worse than one that declines to answer.
  */
  ADD COLUMN IF NOT EXISTS analytics_attribution_coverage_floor NUMERIC(4,3) NOT NULL DEFAULT 0.700,
  /*
    One reporting timezone for every snapshot, recorded on the row as well as
    here, so that changing this setting later is DETECTABLE in the series rather
    than silently reinterpreting every past row.
  */
  ADD COLUMN IF NOT EXISTS analytics_reporting_timezone TEXT NOT NULL DEFAULT 'UTC';


-- ── 2. PRODUCT LINES ────────────────────────────────────────────────────────
--
-- Readiness is organised around what the data could SUPPORT and who might buy
-- it, not around raw counts. "Healthcare has 100 ratings" is not an opportunity;
-- "Healthcare could support an industry benchmark, and HR consultancies are the
-- buyers for one" is.
--
-- Buyer categories are CONFIGURATION TEXT. They are a commercial judgment that
-- belongs to a person, and nothing in the application invents or revises them.

CREATE TABLE IF NOT EXISTS analytics_product_lines (
    key              TEXT PRIMARY KEY,
    display_name     TEXT    NOT NULL,

    -- The cohort kinds this product is assessed over. An array because
    -- occupational benchmarking is families AND seniority levels, and splitting
    -- it into two product lines would double every criterion that governs it.
    dimension_types  TEXT[]  NOT NULL,

    buyer_categories TEXT    NOT NULL,
    rationale        TEXT    NOT NULL,
    position         INTEGER NOT NULL,
    enabled          BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT analytics_product_lines_dimensions_known CHECK (
        dimension_types <@ ARRAY['industry','company','country','role_family','seniority']::TEXT[]
        AND cardinality(dimension_types) > 0)
);

INSERT INTO analytics_product_lines
    (key, display_name, dimension_types, buyer_categories, rationale, position)
VALUES
    ('industry_benchmarking', 'Industry benchmarking',
     ARRAY['industry'],
     'HR consultancies, leadership development firms and workplace researchers',
     'Cross-company comparison within an industry. Needs enough companies that no '
     || 'single employer dominates the benchmark it is being compared against.', 1),

    ('company_analytics', 'Company analytics',
     ARRAY['company'],
     'HR directors, People Analytics teams and organizational development departments',
     'A single employer''s own figures against a benchmark that excludes them. '
     || 'Prioritised by rating density, contributor diversity and whether a '
     || 'sufficiently populated industry benchmark exists to compare against.', 2),

    ('occupational_benchmarking', 'Occupational benchmarking',
     ARRAY['role_family','seniority'],
     'Leadership training providers and professional associations',
     'Comparison by job family and seniority rather than by employer. Depends '
     || 'entirely on title normalisation and role classification coverage.', 3),

    ('geographic_benchmarking', 'Geographic benchmarking',
     ARRAY['country'],
     'Regional employer associations, economic development bodies and specialist recruiters',
     'Comparison by where the work happened. Geographic concentration is NOT '
     || 'evaluated as a fault here: a report about one country is supposed to be '
     || 'about one country.', 4),

    ('trend_subscriptions', 'Workplace trend subscriptions',
     ARRAY['industry'],
     'Research organizations and employee engagement consultants',
     'Recurring comparison over time rather than a point-in-time benchmark. '
     || 'Governed by historical maturity rather than by volume, because a year '
     || 'of thin months supports no trend and one thick month supports no '
     || 'comparison.', 5)
ON CONFLICT (key) DO NOTHING;


-- ── 3. CRITERIA ─────────────────────────────────────────────────────────────
--
-- NO COMPOSITE SCORE, EVER. Evaluation answers, per criterion: what the actual
-- value is, what the threshold is, and whether it is met, not met or
-- indeterminate. A weighted score would be a number nobody can explain and an
-- argument nobody can audit, and the whole point of this surface is that a
-- commercial decision can be traced back to the rows it rests on.

CREATE TABLE IF NOT EXISTS readiness_criteria (
    id            BIGSERIAL PRIMARY KEY,
    product_line  TEXT    NOT NULL REFERENCES analytics_product_lines(key) ON DELETE CASCADE,

    -- The metric the evaluator computes. A closed vocabulary, because an unknown
    -- metric must be a refusal at configuration time rather than a criterion that
    -- silently never evaluates.
    metric        TEXT    NOT NULL,
    display_name  TEXT    NOT NULL,
    comparison    TEXT    NOT NULL,
    threshold     NUMERIC NOT NULL,

    /*
      THE ABSOLUTE ALLOWANCE, and why a share alone is wrong at small n.

      At the company minimum of 30 eligible ratings, ten percent is three
      ratings. Rev 268 deliberately allows one account TWO ratings of one
      manager (rating_opportunities.ordinal IN (1,2)), so a contributor with two
      employments under two managers at that company reaches four ratings, or
      thirteen percent, having done nothing whatsoever unusual.

      So an at_most share criterion passes when EITHER the share is within the
      threshold OR the absolute count is within this allowance. It catches
      genuine dominance and not ordinary participation.

      SEEDED AT 4, which is two managers' worth of ordinary participation under
      that rule, or four managers rated once each. At the industry threshold of
      100 ratings, ten percent is 10 and the allowance never binds, which is why
      the industry figure never had this problem.

      NULL for criteria where an absolute allowance makes no sense.
    */
    absolute_allowance NUMERIC,

    rationale     TEXT    NOT NULL,
    position      INTEGER NOT NULL,
    enabled       BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT readiness_criteria_metric_known CHECK (metric IN (
        'eligible_ratings',
        'known_contributors',
        'rated_managers',
        'distinct_companies',
        'historical_depth_days',
        'recent_ratings_90d',
        'months_with_contributions',
        'largest_contributor_share',
        'largest_company_share')),
    CONSTRAINT readiness_criteria_comparison_known CHECK (comparison IN ('at_least','at_most')),
    CONSTRAINT readiness_criteria_one_per_metric UNIQUE (product_line, metric)
);

/*
  THE SEED VALUES, approved 2026-12-17.

  These are INITIAL COMMERCIAL SCREENING THRESHOLDS. They are not scientifically
  validated standards, they are not guarantees of anonymity, and they are not a
  legal clearance. Every surface that renders them says so.

  The three cross-company product lines beyond industry benchmarking are seeded
  from the industry column, because they are all cohorts spanning many employers
  and the same reasoning applies to them. Company analytics is the only
  single-employer cohort and is the only one seeded differently.
*/
INSERT INTO readiness_criteria
    (product_line, metric, display_name, comparison, threshold, absolute_allowance, rationale, position)
VALUES
    -- Industry benchmarking
    ('industry_benchmarking','eligible_ratings','Genuine eligible manager ratings','at_least',100,NULL,
     'Enough ratings that an industry average is not driven by a handful of opinions.',1),
    ('industry_benchmarking','known_contributors','Distinct known contributors','at_least',75,NULL,
     'Contributor diversity, counted over identifiable contributors only. See the design''s section 4: this is a floor on what is KNOWN, never a claim about the true population.',2),
    ('industry_benchmarking','rated_managers','Distinct rated managers','at_least',40,NULL,
     'A benchmark over few managers describes those managers, not the industry.',3),
    ('industry_benchmarking','distinct_companies','Distinct contributing companies','at_least',20,NULL,
     'An industry benchmark drawn from three employers is a comparison of three employers.',4),
    ('industry_benchmarking','historical_depth_days','Historical depth','at_least',90,NULL,
     'Initial screening depth. Historical MATURITY is measured continuously and separately; this is the floor, not the ceiling.',5),
    ('industry_benchmarking','recent_ratings_90d','Recent eligible ratings, last 90 days','at_least',20,NULL,
     'A cohort that stopped receiving contributions is a historical record, not a live benchmark.',6),
    ('industry_benchmarking','largest_contributor_share','Largest contributor share','at_most',0.10,4,
     'Guards against one person''s view being sold as an industry''s. Reports INDETERMINATE where attribution coverage is below the configured floor.',7),
    ('industry_benchmarking','largest_company_share','Largest company share','at_most',0.25,NULL,
     'Guards against an industry benchmark that is really one employer.',8),

    -- Company analytics
    ('company_analytics','eligible_ratings','Genuine eligible manager ratings','at_least',30,NULL,
     'Enough for a company figure to be worth quoting back to that company.',1),
    ('company_analytics','known_contributors','Distinct known contributors','at_least',20,NULL,
     'Contributor diversity within one employer, over identifiable contributors only.',2),
    ('company_analytics','rated_managers','Distinct rated managers','at_least',10,NULL,
     'Ten managers is the point at which a company figure stops being about individuals.',3),
    ('company_analytics','historical_depth_days','Historical depth','at_least',90,NULL,
     'Initial screening depth.',4),
    ('company_analytics','recent_ratings_90d','Recent eligible ratings, last 90 days','at_least',10,NULL,
     'Evidence the employer is still being rated.',5),
    ('company_analytics','largest_contributor_share','Largest contributor share','at_most',0.10,4,
     'With the absolute allowance, because at 30 ratings ten percent is three and an ordinary contributor can legitimately hold four.',6),

    -- Occupational benchmarking
    ('occupational_benchmarking','eligible_ratings','Genuine eligible manager ratings','at_least',100,NULL,
     'Seeded from the industry figure: a family or seniority cohort spans many employers.',1),
    ('occupational_benchmarking','known_contributors','Distinct known contributors','at_least',75,NULL,
     'Seeded from the industry figure.',2),
    ('occupational_benchmarking','rated_managers','Distinct rated managers','at_least',40,NULL,
     'Seeded from the industry figure.',3),
    ('occupational_benchmarking','distinct_companies','Distinct contributing companies','at_least',20,NULL,
     'An occupational benchmark drawn from few employers is an employer comparison wearing a job title.',4),
    ('occupational_benchmarking','historical_depth_days','Historical depth','at_least',90,NULL,
     'Initial screening depth.',5),
    ('occupational_benchmarking','recent_ratings_90d','Recent eligible ratings, last 90 days','at_least',20,NULL,
     'Seeded from the industry figure.',6),
    ('occupational_benchmarking','largest_contributor_share','Largest contributor share','at_most',0.10,4,
     'Seeded from the industry figure.',7),
    ('occupational_benchmarking','largest_company_share','Largest company share','at_most',0.25,NULL,
     'Seeded from the industry figure.',8),

    -- Geographic benchmarking. NO geographic concentration criterion, deliberately:
    -- a report about Canadian healthcare is not at fault for being Canadian.
    ('geographic_benchmarking','eligible_ratings','Genuine eligible manager ratings','at_least',100,NULL,
     'Seeded from the industry figure.',1),
    ('geographic_benchmarking','known_contributors','Distinct known contributors','at_least',75,NULL,
     'Seeded from the industry figure.',2),
    ('geographic_benchmarking','rated_managers','Distinct rated managers','at_least',40,NULL,
     'Seeded from the industry figure.',3),
    ('geographic_benchmarking','distinct_companies','Distinct contributing companies','at_least',20,NULL,
     'Seeded from the industry figure.',4),
    ('geographic_benchmarking','historical_depth_days','Historical depth','at_least',90,NULL,
     'Initial screening depth.',5),
    ('geographic_benchmarking','recent_ratings_90d','Recent eligible ratings, last 90 days','at_least',20,NULL,
     'Seeded from the industry figure.',6),
    ('geographic_benchmarking','largest_contributor_share','Largest contributor share','at_most',0.10,4,
     'Seeded from the industry figure.',7),
    ('geographic_benchmarking','largest_company_share','Largest company share','at_most',0.25,NULL,
     'Seeded from the industry figure.',8),

    -- Trend subscriptions: governed by DEPTH and CONSISTENCY rather than volume.
    ('trend_subscriptions','historical_depth_days','Historical depth','at_least',365,NULL,
     'A trend product needs a year before it can offer an annual comparison.',1),
    ('trend_subscriptions','months_with_contributions','Months with genuine contributions','at_least',9,NULL,
     'Nine of the last twelve months carrying contributions. A year that is three busy months and nine empty ones supports no trend, which is the distinction between HAVING history and having a POPULATED history.',2),
    ('trend_subscriptions','eligible_ratings','Genuine eligible manager ratings','at_least',100,NULL,
     'Seeded from the industry figure.',3),
    ('trend_subscriptions','known_contributors','Distinct known contributors','at_least',75,NULL,
     'Seeded from the industry figure.',4),
    ('trend_subscriptions','recent_ratings_90d','Recent eligible ratings, last 90 days','at_least',20,NULL,
     'A trend needs the series to still be moving.',5)
ON CONFLICT (product_line, metric) DO NOTHING;


-- ── 4. MATURITY WINDOWS ─────────────────────────────────────────────────────
--
-- HAVING OLD DATA IS NOT THE SAME AS HAVING A POPULATED HISTORICAL PERIOD, and
-- this table is where that distinction lives.
--
-- A window is AVAILABLE only when all three hold:
--
--   1. the earliest eligible rating is at least that old;
--   2. eligible ratings inside the window meet min_ratings;
--   3. months inside the window carrying at least one eligible rating meet
--      min_months_with_contributions.
--
-- Three numbers per window, not one. A cohort can therefore read "24 months:
-- not yet available" while holding a rating from three years ago, which is the
-- correct answer and the one a single depth threshold cannot give.
--
-- ADDING A 48-MONTH WINDOW LATER IS ONE ROW HERE. No code changes, which is the
-- "supports additional depth as the platform matures" requirement.

CREATE TABLE IF NOT EXISTS analytics_maturity_windows (
    months       INTEGER PRIMARY KEY CHECK (months > 0),
    display_name TEXT    NOT NULL,
    capability   TEXT    NOT NULL,
    min_ratings  INTEGER NOT NULL CHECK (min_ratings > 0),
    min_months_with_contributions INTEGER NOT NULL CHECK (min_months_with_contributions > 0),
    position     INTEGER NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    -- A window cannot require contributions in more months than it contains.
    CONSTRAINT analytics_maturity_windows_months_fit
        CHECK (min_months_with_contributions <= months)
);

INSERT INTO analytics_maturity_windows
    (months, display_name, capability, min_ratings, min_months_with_contributions, position)
VALUES
    ( 3, '3 months',  'Initial quarterly benchmarking',                     30,  2, 1),
    ( 6, '6 months',  'Quarter-over-quarter comparisons',                   60,  4, 2),
    ( 9, '9 months',  'Developing longer-term trends',                      90,  6, 3),
    (12, '12 months', 'Annual reporting and four-quarter comparisons',     120,  9, 4),
    (18, '18 months', 'Some year-over-year comparisons',                   180, 13, 5),
    (24, '24 months', 'Two full years of historical comparisons',          240, 18, 6),
    (36, '36 months', 'Longer-term workplace and management trends',       360, 27, 7)
ON CONFLICT (months) DO NOTHING;


-- ── 5. SNAPSHOTS ────────────────────────────────────────────────────────────
--
-- APPEND-ONLY, and that is the whole reason this does not need the rebuild and
-- reconciliation tooling section 21 demands of an incrementally maintained read
-- table. It is a record of the PAST. Nothing derives current state from it, so
-- there is no second source of truth to drift.
--
-- SUMS AND DENOMINATORS, NEVER AVERAGES. An average cannot be re-aggregated,
-- cannot be compared across cohorts of different size, and cannot reproduce the
-- figure it came from. Every published metric must be reproducible from one of
-- these rows alone, because the later paid features (reports, comparisons,
-- watchlists, notifications) will read exactly these rows.

CREATE TABLE IF NOT EXISTS analytics_readiness_snapshots (
    snapshot_date  DATE    NOT NULL,
    dimension_type TEXT    NOT NULL,
    dimension_key  TEXT    NOT NULL,

    -- 0 is all time. Every other value is a window from analytics_maturity_windows,
    -- without a foreign key: a window removed from configuration must not take its
    -- history with it.
    window_months  INTEGER NOT NULL CHECK (window_months >= 0),

    -- ── additive measures ───────────────────────────────────────────────────
    eligible_ratings BIGINT NOT NULL,

    -- {"communication_style": {"sum": 412.5, "count": 103}, ...}
    -- Each category carries its OWN count, because a rating may score some
    -- categories and not others, and one shared denominator would be wrong for
    -- every category that is not the fullest.
    category_sums  JSONB   NOT NULL DEFAULT '{}'::jsonb,

    -- {"1": 3, "2": 11, "3": 28, "4": 40, "5": 21} over overall_rating, rounded.
    score_distribution JSONB NOT NULL DEFAULT '{}'::jsonb,

    -- ── non-additive measures ───────────────────────────────────────────────
    --
    -- NOT recoverable by subtracting one cohort from another: the same
    -- contributor or manager can appear in both terms, and a maximum is not a
    -- sum. Stored because they cannot be derived.

    /*
      NULL MEANS WITHHELD BY POLICY, AND IS NOT ZERO.

      A cohort below the minimum size does not have its contributor count
      captured at all. Not captured and expired early: NOT CAPTURED.

      The reason is a disclosure channel rather than tidiness. If a small
      cohort's contributor count falls by one between two days while its rating
      count does not move, that difference discloses that somebody erased their
      account, and in a cohort of twenty it narrows which one. The count is the
      only field that leaks this, so the count is the field that is not kept.
    */
    known_contributors BIGINT,

    unattributed_ratings   BIGINT NOT NULL DEFAULT 0,
    -- Separable on `reviews` only. company_reviews and interview_reviews have no
    -- author_erased column, so for those an erased contribution and a genuinely
    -- anonymous one are indistinguishable and only the total above is available.
    unattributed_anonymous BIGINT,
    unattributed_erased    BIGINT,
    unattributed_unlinked  BIGINT,

    rated_managers     BIGINT NOT NULL DEFAULT 0,
    distinct_companies BIGINT NOT NULL DEFAULT 0,

    -- Counts, not shares, so a share can be recomputed against whichever
    -- denominator a later reader needs. NULL where withheld or not assessable.
    largest_contributor_ratings BIGINT,
    largest_company_ratings     BIGINT,

    months_with_contributions INTEGER NOT NULL DEFAULT 0,
    earliest_rating_at TIMESTAMPTZ,
    latest_rating_at   TIMESTAMPTZ,

    -- {"industry": {"covered": 410, "total": 520}, "role_family": {...}, ...}
    -- Numerator AND denominator, so a coverage percentage is reproducible and a
    -- change in it can be attributed to the numerator or the denominator moving.
    coverage JSONB NOT NULL DEFAULT '{}'::jsonb,

    -- ── provenance ──────────────────────────────────────────────────────────

    below_minimum_cohort BOOLEAN NOT NULL DEFAULT FALSE,

    /*
      THE CLASSIFICATION THIS ROW WAS CAPTURED UNDER.

      A company reclassified from Retail to Technology next year must not
      retroactively rewrite what Retail looked like last March. Storing the
      labels on the row means a reclassification shows up as a CHANGE in the
      series rather than being hidden by it, which is the whole value of having
      a series.
    */
    classification_as_of JSONB NOT NULL DEFAULT '{}'::jsonb,

    -- Recorded per row as well as in settings, so changing the setting later is
    -- detectable rather than silently reinterpreting every past row.
    reporting_timezone TEXT NOT NULL,
    captured_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    /*
      PUBLICATION IS ATOMIC, AND THIS COLUMN IS HOW.

      Every row for a date is written with published_at NULL, and one statement
      at the end of the same transaction sets it for the whole date. Readers
      filter on published_at IS NOT NULL, so a capture that fails halfway is
      INVISIBLE rather than being a day that appears to have lost two thirds of
      its cohorts.
    */
    published_at TIMESTAMPTZ,

    PRIMARY KEY (snapshot_date, dimension_type, dimension_key, window_months),

    CONSTRAINT analytics_snapshots_dimension_known CHECK (dimension_type IN (
        'platform','industry','company','country','role_family','seniority')),

    -- A withheld contributor count and the flag that explains it must agree, or
    -- a reader cannot tell "withheld" from "we forgot".
    CONSTRAINT analytics_snapshots_withholding_is_explained CHECK (
        known_contributors IS NOT NULL OR below_minimum_cohort = TRUE)
);

CREATE INDEX IF NOT EXISTS analytics_snapshots_published
    ON analytics_readiness_snapshots (dimension_type, dimension_key, window_months, snapshot_date)
    WHERE published_at IS NOT NULL;

/*
  APPEND-ONLY, ENFORCED.

  The one permitted UPDATE is publication: published_at going from NULL to a
  value with every other column byte-identical. Everything else, and every
  DELETE, is refused.

  Modelled on refuse_retirement_change() from V104, which guards
  rating_opportunity_retirements the same way and for the same reason: a record
  of what was true on a date is worthless if it can be edited afterwards.

  to_jsonb(OLD) - 'published_at' rather than a column list, because a column
  list is a thing somebody forgets to extend when they add a column, and the
  forgotten column is then quietly editable forever.
*/
CREATE OR REPLACE FUNCTION refuse_snapshot_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION
            'analytics_readiness_snapshots is append-only: % for % % on % cannot be deleted',
            TG_OP, OLD.dimension_type, OLD.dimension_key, OLD.snapshot_date
            USING ERRCODE = 'restrict_violation';
    END IF;

    IF OLD.published_at IS NULL
       AND NEW.published_at IS NOT NULL
       AND (to_jsonb(OLD) - 'published_at') = (to_jsonb(NEW) - 'published_at') THEN
        RETURN NEW;                       -- publication, and nothing else
    END IF;

    RAISE EXCEPTION
        'analytics_readiness_snapshots is append-only: only publication may update a row (% % on %)',
        OLD.dimension_type, OLD.dimension_key, OLD.snapshot_date
        USING ERRCODE = 'restrict_violation';
END $$;

DROP TRIGGER IF EXISTS analytics_snapshots_append_only ON analytics_readiness_snapshots;
CREATE TRIGGER analytics_snapshots_append_only
    BEFORE UPDATE OR DELETE ON analytics_readiness_snapshots
    FOR EACH ROW EXECUTE FUNCTION refuse_snapshot_change();


-- ── 6. SNAPSHOT RUNS ────────────────────────────────────────────────────────
--
-- A MISSING DATE AND A QUIET DATE ARE DIFFERENT FACTS, and without this table
-- they are the same absence. One row per ATTEMPT, so a date with no snapshot
-- rows is either a run that failed, a run that was skipped, or a run that never
-- happened, and the series can say which.
--
-- Same shape as company_stats_maintenance_runs (V91), deliberately: an operator
-- reading one should not have to learn a second vocabulary for the other.

CREATE TABLE IF NOT EXISTS analytics_readiness_snapshot_runs (
    snapshot_date DATE PRIMARY KEY,
    started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at   TIMESTAMPTZ,
    outcome       TEXT,
    rows_written  BIGINT,
    dimensions_covered INTEGER,
    detail        TEXT,
    reporting_timezone TEXT NOT NULL,

    CONSTRAINT analytics_snapshot_runs_outcome_known
        CHECK (outcome IS NULL OR outcome IN ('ok','skipped','failed'))
);


-- ── 7. PRIVACY STATUS ───────────────────────────────────────────────────────
--
-- DATA SUFFICIENCY IS NOT PRIVACY CLEARANCE, and this table is the mechanism
-- that keeps them from being confused.
--
-- It defaults to not_assessed and is only ever set by a person. Nothing computes
-- it, nothing infers it from a threshold, and it is never combined with the
-- criteria verdict into a single badge. Meeting a numerical threshold does not
-- mean data is safe or appropriate to sell, and a dashboard that merged the two
-- would say exactly that.

CREATE TABLE IF NOT EXISTS analytics_readiness_privacy_status (
    dimension_type TEXT NOT NULL,
    dimension_key  TEXT NOT NULL,

    status      TEXT NOT NULL DEFAULT 'not_assessed',
    note        TEXT,
    assessed_by UUID REFERENCES users(id) ON DELETE SET NULL,
    assessed_at TIMESTAMPTZ,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    PRIMARY KEY (dimension_type, dimension_key),

    CONSTRAINT analytics_privacy_dimension_known CHECK (dimension_type IN (
        'platform','industry','company','country','role_family','seniority')),
    CONSTRAINT analytics_privacy_status_known CHECK (status IN (
        'not_assessed','under_review','cleared','blocked')),

    -- A decision must say when it was taken. "cleared" with no date is a claim
    -- nobody is accountable for.
    CONSTRAINT analytics_privacy_decision_is_dated CHECK (
        status = 'not_assessed' OR assessed_at IS NOT NULL)
);


-- ── 8. ONE INDEX ────────────────────────────────────────────────────────────
--
-- Every query in this feature filters on exactly this predicate and most of them
-- bucket on created_at, so this is the one index worth adding ahead of a
-- measurement rather than the several that would be speculative.
--
-- Section 10 lists an index addition on a shared table as backward compatible,
-- and this one alters no semantics: it is partial on the genuine-and-live
-- predicate that ReviewSql.genuine already expresses in application code.

CREATE INDEX IF NOT EXISTS reviews_genuine_live_created_at
    ON reviews (created_at)
    WHERE disposition = 'live' AND deleted_at IS NULL AND origin = 'contributor';


DO $$
DECLARE v_lines INTEGER; v_criteria INTEGER; v_windows INTEGER;
BEGIN
    SELECT count(*) INTO v_lines    FROM analytics_product_lines;
    SELECT count(*) INTO v_criteria FROM readiness_criteria;
    SELECT count(*) INTO v_windows  FROM analytics_maturity_windows;
    RAISE NOTICE 'V140: % product line(s), % criteria, % maturity window(s)',
        v_lines, v_criteria, v_windows;
    RAISE NOTICE 'V140: snapshots are append-only; publication is the only permitted update';
END $$;
