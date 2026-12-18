-- ─────────────────────────────────────────────────────────────────────────────
-- APPROVED SPELLING ALIASES, SO TITLE QUALITY ACCUMULATES INSTEAD OF BEING
-- CLEANED UP AGAIN.
--
-- Authorized 2026-12-16, after two rounds of review. This replaces the practice
-- of writing a one-off migration every time the directory grows a new spelling
-- of a job it already holds. An admin decides once, the decision is stored, and
-- every later write of that spelling is housed by the database.
--
-- WHAT THIS IS NOT
--
--   Not a classifier. role_aliases keeps family and seniority (V49).
--   Not employment history. career_history and V97's title_key are untouched.
--   Not verification. manager_auto_reviews and the discovery evidence are
--   untouched.
--
-- This migration owns ONE question: what a job is called.
--
-- THE FOUR STAGES, three of which already existed
--
--   1. normalize_role_title (V49), then an exact catalogue match (V116, V120).
--   2. Trigram retrieval of near titles. Already built, no schema.
--   3. An AI recommendation per DISTINCT unresolved normalised title, cached in
--      job_title_aliases as a proposal.
--   4. An admin approves, rejects, or promotes the title into the catalogue.
--
-- Only stage 4 creates an alias. NOTHING AUTOMATED EVER APPLIES ONE.
-- ─────────────────────────────────────────────────────────────────────────────

-- ── 1. what was actually submitted ─────────────────────────────────────────────
--
-- V120 houses a title in place and records nothing, so for a search-created
-- manager with no rating and no claim the text somebody typed was lost at the
-- moment of the insert. reviews.manager_title and role_claims.title preserve it
-- only where a rating or a claim exists, which is not that population.
--
-- SET ON EVERY INSERT, not only where housing changed something. A null that
-- could mean either "lost historically" or "needed no correction" answers
-- neither question. Here null means exactly one thing: written before this
-- migration and not recoverable from a cleanup log.
--
-- Set on INSERT ONLY. On update it would be overwritten by the canonical title
-- the first time a correction was applied, destroying the record of the
-- submission it exists to keep.

ALTER TABLE managers          ADD COLUMN title_submitted         TEXT;
ALTER TABLE interview_reviews ADD COLUMN role_category_submitted TEXT;

COMMENT ON COLUMN managers.title_submitted IS
    'The job title exactly as it was supplied on insert, before house_job_title rewrote it. NULL '
    'means the row predates V138 and no cleanup log holds its original. Never updated: a later '
    'correction is recorded in job_title_alias_applications, not here.';
COMMENT ON COLUMN interview_reviews.role_category_submitted IS
    'As managers.title_submitted. Knowing who submitted a role does not tell you what they typed.';

-- ── 2. which alias housed a row, as a fact rather than an inference ───────────
--
-- TITLE EQUALITY AND title_submitted CANNOT ESTABLISH THIS, which is why this
-- column exists. A row whose submitted text is the variant and whose stored
-- title is the canonical one looks identical whether an alias housed it or an
-- admin typed the canonical title by hand, and reversing the second would undo
-- somebody's deliberate edit.
--
-- Recomputed on every write and nulled when the alias did not fire, so it can
-- never go stale. A bulk correction does NOT set it: those rows have their own
-- provenance in job_title_alias_applications, and the two populations do not
-- overlap.
--
-- Where neither source attributes a row, reversal LEAVES IT ALONE and the
-- preview lists it for a person. An incorrect automatic reversal is worse than
-- a row somebody has to look at.

ALTER TABLE managers          ADD COLUMN title_alias_key         TEXT;
ALTER TABLE interview_reviews ADD COLUMN role_category_alias_key TEXT;

COMMENT ON COLUMN managers.title_alias_key IS
    'The approved alias that produced this row''s stored title, or NULL. Written by the housing '
    'trigger only when the alias actually fired and the result is that alias''s canonical text.';
COMMENT ON COLUMN interview_reviews.role_category_alias_key IS
    'As managers.title_alias_key.';

CREATE INDEX managers_title_alias_key
    ON managers (title_alias_key) WHERE title_alias_key IS NOT NULL;
CREATE INDEX interview_reviews_role_category_alias_key
    ON interview_reviews (role_category_alias_key) WHERE role_category_alias_key IS NOT NULL;

-- ── 3. the alias store, which is also the AI cache ───────────────────────────
--
-- Keyed on V49's normalize_role_title, the same key job_titles.match_key and
-- managers.title_normalized already use. No second normaliser is introduced.
-- V97's normalise_title is a different function feeding the generated title_key
-- columns on career_history and role_conflicts, and nothing here touches those.
--
-- canonical_id is a FOREIGN KEY and never a copy of the title text, so renaming
-- a catalogue entry cannot leave an alias pointing at a spelling that no longer
-- exists.

CREATE TABLE job_title_aliases (
    /* normalize_role_title() of the spelling somebody used. */
    title_normalized TEXT PRIMARY KEY,

    /* The catalogue row this spelling means. Null until there is one. */
    canonical_id     BIGINT REFERENCES job_titles(id) ON DELETE RESTRICT,

    /*
      A title the catalogue SHOULD hold, as structured data rather than a
      sentence an admin has to read out of the rationale.
    */
    proposed_title   TEXT,

    recommendation   TEXT NOT NULL CHECK (recommendation IN
                        ('existing', 'new', 'insufficient')),
    state            TEXT NOT NULL CHECK (state IN
                        ('proposed', 'approved', 'rejected', 'retired')),
    /* Who decided. A manual row is never rewritten by an automated pass. */
    source           TEXT NOT NULL CHECK (source IN ('ai', 'manual')),

    model            TEXT,
    /*
      Bumped when the prompt changes, so a refresh pass can target everything
      resolved by an older one. Caching must not mean a title can never be
      reconsidered when the catalogue, the acronym set or the prompt improves.
    */
    prompt_version   INT  NOT NULL DEFAULT 1,
    rationale        TEXT,
    /* What the model was shown, so a decision can be judged after the fact. */
    candidates       JSONB,
    resolved_at      TIMESTAMPTZ,

    /*
      Whether applying this alias carried a MANUAL role classification from the
      variant key to the canonical one. See section 8.
    */
    classification_carried BOOLEAN NOT NULL DEFAULT FALSE,

    /*
      ON DELETE SET NULL, and deliberately absent from every CHECK below.
      Requiring decided_by on a decided row would make account erasure fail on
      this table: PostgreSQL would null the column and the constraint would
      refuse it. V130's ai_processing_pause_is_recorded settles the same
      question the same way - the moment is required, the actor is not. What
      survives erasure is that a decision was made and when.
    */
    decided_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    decided_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    /*
      Each recommendation carries what it needs and nothing it does not.

      'new' may ALSO carry canonical_id, which is what approving one does: the
      proposed title is promoted into the catalogue and the alias then points at
      it, because the variant's normalised key and the new title's key can
      differ. "Eng Ops Lead" and "Engineering Operations Manager" are different
      keys, so the catalogue entry alone would not house the variant.
    */
    CONSTRAINT alias_recommendation_is_complete CHECK (
        (recommendation = 'existing'     AND canonical_id   IS NOT NULL)
     OR (recommendation = 'new'          AND proposed_title IS NOT NULL)
     OR (recommendation = 'insufficient' AND canonical_id   IS NULL
                                         AND proposed_title IS NULL)
    ),
    CONSTRAINT alias_decision_is_recorded CHECK (
        state = 'proposed' OR decided_at IS NOT NULL
    ),
    CONSTRAINT approved_alias_names_a_title CHECK (
        state <> 'approved' OR canonical_id IS NOT NULL OR recommendation = 'new'
    )
);

COMMENT ON TABLE job_title_aliases IS
    'One row per distinct normalised spelling that the catalogue does not hold: the AI''s cached '
    'recommendation and, once an admin has decided, the mapping the database applies on write. '
    'A proposal may be refreshed; a decision may not be overwritten by any automated pass.';

CREATE INDEX job_title_aliases_open
    ON job_title_aliases (created_at) WHERE state = 'proposed';
CREATE INDEX job_title_aliases_canonical
    ON job_title_aliases (canonical_id) WHERE canonical_id IS NOT NULL;

-- ── 4. every row a bulk application touched ──────────────────────────────────
--
-- The other half of provenance, and what makes a reversal exact rather than
-- approximate. reverted_to records what the row ACTUALLY holds after the
-- housing trigger has run on the way back, so an imperfect restore says so
-- instead of being claimed as a clean one.
--
-- superseded_at is not a failure. It means the row's title changed after this
-- correction - a verified promotion, an admin edit - so reversing would
-- overwrite a later, legitimate value. Those rows are left exactly as they are.

CREATE TABLE job_title_alias_applications (
    id               BIGSERIAL PRIMARY KEY,
    title_normalized TEXT   NOT NULL REFERENCES job_title_aliases(title_normalized),
    source           TEXT   NOT NULL CHECK (source IN ('manager', 'interview_review')),
    /*
      TEXT, as every job_title_cleanup_v* table before it. managers.id is a bigint and
      interview_reviews.id is a UUID, so one typed column cannot hold both.
    */
    row_id           TEXT   NOT NULL,
    old_title        TEXT   NOT NULL,
    new_title        TEXT   NOT NULL,
    /* Nulled by account erasure, and in no CHECK, for the reason above. */
    applied_by       UUID   REFERENCES users(id) ON DELETE SET NULL,
    applied_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    reverted_at      TIMESTAMPTZ,
    reverted_to      TEXT,
    superseded_at    TIMESTAMPTZ,
    CONSTRAINT application_has_one_outcome CHECK (
        reverted_at IS NULL OR superseded_at IS NULL
    )
);

COMMENT ON TABLE job_title_alias_applications IS
    'Every title a bulk alias application rewrote, with what it was. A backfill over text people '
    'wrote has no inverse without this, and "approximately reversible" is not reversible.';

CREATE INDEX job_title_alias_applications_live
    ON job_title_alias_applications (title_normalized)
 WHERE reverted_at IS NULL AND superseded_at IS NULL;

-- ── 5. the catalogue and the aliases cannot disagree, in either direction ────
--
-- A spelling the catalogue holds is canonical BY DEFINITION, so an approved
-- alias for it would be a second answer to a settled question, and which one
-- won would depend on evaluation order.
--
-- BOTH DIRECTIONS, AT THE DATABASE. Guarding only the promote endpoint leaves
-- the other direction open and leaves psql open, and this is the shared schema
-- two backends write to.
--
-- THE ADVISORY LOCK IS THE POINT. Without it two concurrent transactions - one
-- approving an alias for key K, one promoting a title whose match_key is K -
-- each check, each see nothing, and both commit. Both triggers take the same
-- lock on the same key first, so one of them always sees the other's work.

CREATE OR REPLACE FUNCTION refuse_alias_the_catalogue_already_holds() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state <> 'approved' THEN RETURN NEW; END IF;

    PERFORM pg_advisory_xact_lock(hashtext('job_title_key:' || NEW.title_normalized));

    IF EXISTS (SELECT 1 FROM job_titles jt WHERE jt.match_key = NEW.title_normalized) THEN
        RAISE EXCEPTION
            'the catalogue already holds "%", so it cannot also be an alias for something else',
            NEW.title_normalized
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER job_title_aliases_not_in_catalogue
    BEFORE INSERT OR UPDATE ON job_title_aliases
    FOR EACH ROW EXECUTE FUNCTION refuse_alias_the_catalogue_already_holds();

CREATE OR REPLACE FUNCTION refuse_catalogue_title_an_alias_claims() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtext('job_title_key:' || NEW.match_key));

    IF EXISTS (SELECT 1 FROM job_title_aliases a
                WHERE a.title_normalized = NEW.match_key
                  AND a.state = 'approved') THEN
        RAISE EXCEPTION
            '"%" is an approved alias for another title; retire that alias before promoting it',
            NEW.match_key
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER job_titles_not_an_approved_alias
    BEFORE INSERT OR UPDATE OF title, match_key ON job_titles
    FOR EACH ROW EXECUTE FUNCTION refuse_catalogue_title_an_alias_claims();

-- ── 6. the housing pipeline gains one step ───────────────────────────────────
--
-- IN THE DATABASE, so both backends behave identically without either shipping
-- code. RMM writes managers through the same table and therefore the same
-- trigger; there is no application-layer copy of this rule to drift.
--
-- Placed AFTER the catalogue block, so catalogue precedence is structural
-- rather than a rule somebody has to remember: where the catalogue matched it
-- has already replaced v_out with its own text, and this block is skipped.
--
-- CHAINS ARE IMPOSSIBLE. An alias target is a job_titles row by foreign key,
-- and a catalogue row is caught by the earlier block, so this step's output is
-- always canonical and never itself aliased. One hop, always.

/*
  THE KEY AN ALIAS IS LOOKED UP BY, defined once.

  NOT normalize_role_title(p_title). The acronym and department rules run FIRST, so "VP Sales"
  reaches the lookup as "Vice President of Sales" and keys as "vice president of sales", while
  normalizing the raw text gives "vice president sales". The trigger below has to ask the same
  question house_job_title asks, and two copies of this expression would eventually answer
  differently - at which point provenance would silently stop being recorded.
*/
CREATE OR REPLACE FUNCTION job_title_house_key(p_title TEXT) RETURNS TEXT
LANGUAGE sql STABLE AS $$
    SELECT normalize_role_title(comma_department_title(canonicalize_job_title(p_title)))
$$;

COMMENT ON FUNCTION job_title_house_key(TEXT) IS
    'The normalised key house_job_title matches the catalogue and the aliases on, after the '
    'acronym and department rules have run. Not the same as normalize_role_title of the raw text.';

CREATE OR REPLACE FUNCTION house_job_title(p_title TEXT) RETURNS TEXT
LANGUAGE plpgsql STABLE AS $$
DECLARE
    v_out       TEXT;
    v_catalogue TEXT;
    v_alias     TEXT;
    v_key       TEXT;
BEGIN
    IF p_title IS NULL OR btrim(p_title) = '' THEN RETURN p_title; END IF;

    v_out := comma_department_title(canonicalize_job_title(p_title));
    v_key := normalize_role_title(v_out);

    /*
      THE CATALOGUE'S OWN SPELLING WINS.

      Only where the normalised key matches EXACTLY ONE catalogue row: two rows sharing a key
      would make this a coin toss, and a coin toss is what the whole design refuses. This is the
      rule that turns "vice president" into "Vice President" - the acronym rules never touch case.
    */
    IF (SELECT count(DISTINCT jt.title) FROM job_titles jt WHERE jt.match_key = v_key) = 1 THEN
        SELECT min(jt.title) INTO v_catalogue
          FROM job_titles jt WHERE jt.match_key = v_key;
        IF v_catalogue IS NOT NULL THEN
            RETURN v_catalogue;
        END IF;
    END IF;

    /*
      AND OTHERWISE, A SPELLING AN ADMIN HAS ALREADY RULED ON.

      Reached only where the catalogue has never held this key, so it cannot contradict the
      catalogue. 'approved' only: a proposal is a cached opinion and houses nothing.
    */
    SELECT jt.title INTO v_alias
      FROM job_title_aliases a
      JOIN job_titles jt ON jt.id = a.canonical_id
     WHERE a.title_normalized = v_key
       AND a.state = 'approved';

    IF v_alias IS NOT NULL THEN
        RETURN v_alias;
    END IF;

    RETURN v_out;
END $$;

COMMENT ON FUNCTION house_job_title(TEXT) IS
    'The spelling a job title is stored in: acronyms expanded, a department written with "of", '
    'the catalogue''s own text where the catalogue knows the title, and otherwise an approved '
    'alias where an admin has ruled on the spelling. Applied by trigger on every write, because '
    'the picker suggests and cannot enforce.';

-- ── 7. the triggers keep the submission and the provenance ───────────────────
--
-- Still named so they sort before managers_normalize_title: that computes
-- title_normalized FROM title, and if it ran first it would key the row by the
-- spelling this is about to replace.

CREATE OR REPLACE FUNCTION managers_house_title_trigger() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_in  TEXT := NEW.title;
    v_key TEXT := job_title_house_key(NEW.title);
BEGIN
    NEW.title := house_job_title(v_in);

    IF TG_OP = 'INSERT' THEN
        NEW.title_submitted := v_in;
    END IF;

    /*
      Set only where the alias ACTUALLY fired: the incoming key has an approved alias AND the
      housed result is that alias's canonical text. An admin who types the canonical title by
      hand produces a different incoming key, matches nothing here, and their edit is therefore
      never attributed to the alias - which is the whole reason this is a column and not a
      comparison made later.

      SELECT INTO assigns NULL when nothing matches, so this cannot go stale across updates.
    */
    SELECT a.title_normalized INTO NEW.title_alias_key
      FROM job_title_aliases a
      JOIN job_titles jt ON jt.id = a.canonical_id
     WHERE a.title_normalized = v_key
       AND a.state = 'approved'
       AND jt.title = NEW.title;

    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION interview_house_title_trigger() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_in  TEXT := NEW.role_category;
    v_key TEXT := job_title_house_key(NEW.role_category);
BEGIN
    NEW.role_category := house_job_title(v_in);

    IF TG_OP = 'INSERT' THEN
        NEW.role_category_submitted := v_in;
    END IF;

    SELECT a.title_normalized INTO NEW.role_category_alias_key
      FROM job_title_aliases a
      JOIN job_titles jt ON jt.id = a.canonical_id
     WHERE a.title_normalized = v_key
       AND a.state = 'approved'
       AND jt.title = NEW.role_category;

    RETURN NEW;
END $$;

-- ── 8. a manual classification is not lost when a title changes key ──────────
--
-- role_aliases is keyed on title_normalized, so applying an alias moves every
-- affected manager from the variant key to the canonical one. Where a PERSON
-- classified the variant by hand, that judgement would be orphaned and the
-- canonical key would then be classified by rule on the next sweep - a human
-- correction silently replaced by an automated one, which is exactly what
-- V49's own comment says must never happen.
--
-- So an application carries a MANUAL classification across when the canonical
-- key has none, records that it did on the alias, and NEVER overwrites an
-- existing classification. Where both keys are classified and they disagree,
-- the preview says so and a person decides.

CREATE OR REPLACE FUNCTION carry_manual_role_classification(p_from TEXT, p_to TEXT)
RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE
    v_rows INT := 0;
BEGIN
    IF p_from IS NULL OR p_to IS NULL OR p_from = p_to THEN RETURN FALSE; END IF;

    INSERT INTO role_aliases (title_normalized, role_family, seniority, source)
    SELECT p_to, r.role_family, r.seniority, 'manual'
      FROM role_aliases r
     WHERE r.title_normalized = p_from
       AND r.source = 'manual'
       AND NOT EXISTS (SELECT 1 FROM role_aliases o WHERE o.title_normalized = p_to);

    GET DIAGNOSTICS v_rows = ROW_COUNT;
    RETURN v_rows > 0;
END $$;

COMMENT ON FUNCTION carry_manual_role_classification(TEXT, TEXT) IS
    'Moves a hand-made family and seniority onto the canonical key when an alias is applied, but '
    'only where the canonical key has no classification of its own. Never overwrites.';

-- ── 9. what the cleanup logs can still tell us about the originals ───────────
--
-- Three passes rewrote titles before this column existed and each recorded what
-- it replaced. Earliest wins: V119 ran before V120 ran before V137, so V119's
-- old_title is the closest thing to what was typed.
--
-- Rows not in any of those logs keep NULL, which is the honest answer. Updating
-- title_submitted does not fire the housing trigger, which is BEFORE UPDATE OF
-- title, so nothing is re-housed here.

WITH original AS (
    SELECT DISTINCT ON (s.row_id) s.row_id, s.old_title
      FROM (
            SELECT row_id, old_title, 1 AS pass, id FROM job_title_cleanup_v119
             WHERE source = 'manager'
            UNION ALL
            SELECT row_id, old_title, 2 AS pass, id FROM job_title_cleanup_v120
             WHERE source = 'manager'
            UNION ALL
            SELECT row_id, old_title, 3 AS pass, id FROM job_title_typo_cleanup_v137
             WHERE source = 'manager'
           ) s
     ORDER BY s.row_id, s.pass, s.id
)
UPDATE managers m
   SET title_submitted = o.old_title
  FROM original o
 WHERE m.id::TEXT = o.row_id
   AND m.title_submitted IS NULL;

WITH original AS (
    SELECT DISTINCT ON (s.row_id) s.row_id, s.old_title
      FROM (
            SELECT row_id, old_title, 1 AS pass, id FROM job_title_cleanup_v119
             WHERE source = 'interview_review'
            UNION ALL
            SELECT row_id, old_title, 2 AS pass, id FROM job_title_cleanup_v120
             WHERE source = 'interview_review'
            UNION ALL
            SELECT row_id, old_title, 3 AS pass, id FROM job_title_typo_cleanup_v137
             WHERE source = 'interview_review'
           ) s
     ORDER BY s.row_id, s.pass, s.id
)
UPDATE interview_reviews ir
   SET role_category_submitted = o.old_title
  FROM original o
 WHERE ir.id::TEXT = o.row_id
   AND ir.role_category_submitted IS NULL;

-- ── 10. what happened ────────────────────────────────────────────────────────

DO $$
DECLARE
    v_managers   BIGINT;
    v_interviews BIGINT;
    v_unknown    BIGINT;
BEGIN
    SELECT count(*) INTO v_managers
      FROM managers WHERE title_submitted IS NOT NULL;
    SELECT count(*) INTO v_interviews
      FROM interview_reviews WHERE role_category_submitted IS NOT NULL;
    SELECT count(*) INTO v_unknown
      FROM managers WHERE title_submitted IS NULL AND title IS NOT NULL;

    RAISE NOTICE 'V138: % manager and % interview originals recovered from the cleanup logs',
                 v_managers, v_interviews;
    /*
      NULL MEANS UNKNOWN, NOT UNCHANGED. An earlier wording claimed the stored title was what was
      typed, which is false: V120 houses a title on INSERT and records nothing, so any row written
      after V120 may have been rewritten with no trace. The cleanup logs cover only the one-off
      backfills V119, V120 and V137 performed over the rows that existed at the time.
    */
    RAISE NOTICE 'V138: % manager rows keep a NULL original, meaning what they were submitted as '
                 'cannot be established. That is NOT a claim that the stored title is what was '
                 'typed: V120 houses on insert and recorded nothing before this migration',
                 v_unknown;
    RAISE NOTICE 'V138: every row written from now on keeps its submitted title, whether or not '
                 'housing changes it';
END $$;
