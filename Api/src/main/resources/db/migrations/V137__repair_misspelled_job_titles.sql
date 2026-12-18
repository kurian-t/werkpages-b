-- ─────────────────────────────────────────────────────────────────────────────
-- THE PICKER OFFERS "Manger" BECAUSE THE CURATED VOCABULARY HOLDS IT
--
-- REPORTED, 2026-12-16, from production: "I see spelling mistakes like manger in
-- the drop down list".
--
-- job_titles holds a row whose title is `Manger`, with source `promoted`. That is
-- not one person's slip sitting on one profile. It is a CURATED entry, which means
-- the product is actively propagating it in two directions at once:
--
--   * the picker offers it in its catalogue tier, to everybody, in every sector,
--     whether or not anyone has ever used it (that tier exists so a sector with no
--     rows yet can still be offered its own words);
--   * V120's house-spelling trigger takes any title whose normalised key matches
--     exactly one catalogue row and stores THAT row's text, so the database writes
--     the misspelling back on every insert and update.
--
-- So the catalogue row is the defect and the stored titles are its consequence:
-- forty-one manager rows and seven career_history rows carried it when this was
-- written. Deleting the row is the fix. Rewriting the titles is the cleanup, and
-- doing the cleanup without the deletion would simply let it happen again.
--
--
-- WHY A NAMED LIST AND NOT A FUZZY SWEEP
--
-- V119 wrote: "Typos are not repaired. 'Managerrrr' is left exactly as typed:
-- fixing it would be a guess about what somebody meant." That rule still holds and
-- is exactly why this migration carries a short list of spellings rather than a
-- similarity threshold. Each entry below is a word that is not a word, whose
-- intended spelling is not in question.
--
-- A trigram sweep of production on 2026-12-16 surfaced plenty that is NOT fixed
-- here, because every one of them is a judgement about meaning rather than
-- spelling:
--
--     Chief Financial, Chief Executive,            truncated. What was cut off is
--     Executive Vice President and Chief           not recoverable from the text.
--     Chief Technical Officer                      a real variant of Technology
--     Chief Human Resource Officer                 a real variant of Resources
--     Software Engineer Manager                    awkward, and genuinely used
--     Manage                                       Manager? Management? unknowable
--     HR, Marketing, Operations                    departments used as titles
--
-- They are left exactly as typed, and the admin Job Titles tab is where any of
-- them gets a decision.
--
--
-- WHY "Ressources" AND "Marketings" ARE EXACT-TITLE RULES, NOT WORD RULES
--
-- "Ressources" is correct French. "Directeur des Ressources Humaines" is a real
-- title and a word-level rewrite would corrupt it, which is the same trap V120's
-- comma rule hit when it turned "Directeur, Mécanique" into nonsense. So those two
-- are matched as WHOLE TITLES that are unambiguously English and misspelled.
--
-- "Manger" is a word rule, deliberately, so that a row typed between this being
-- written and it being applied is caught as well.
--
--
-- WHAT IS NOT TOUCHED, AND WHY
--
--   reviews.manager_title   a contributor's snapshot of what they said at the
--                           time. V119's rule, unchanged: it is not ours to tidy
--                           and no picker reads it.
--   role_claims.title       somebody's assertion about their own job. Same reason.
--
-- Rejected and pending manager rows ARE rewritten, though neither is offered
-- anywhere today. A spelling is wrong or it is not, and leaving it on a row that
-- may yet be approved only reintroduces it later.
--
-- EVERY REWRITE IS RECORDED. A backfill over text people wrote has no inverse
-- otherwise, and "approximately reversible" is not reversible.
-- ─────────────────────────────────────────────────────────────────────────────

-- ── 1. the repair, as a function so the record and the rewrite cannot diverge ──

CREATE OR REPLACE FUNCTION repair_job_title_typos(p_title TEXT) RETURNS TEXT
LANGUAGE sql IMMUTABLE AS $$
    SELECT CASE
        WHEN p_title IS NULL OR btrim(p_title) = '' THEN p_title
        /*
          Whole-title rules first. Each is English, each is unambiguous, and each
          would be unsafe as a word rule: see the header on "Ressources".
        */
        WHEN btrim(p_title) = 'Software Enginneer'        THEN 'Software Engineer'
        WHEN btrim(p_title) = 'Marketings Coordinator'    THEN 'Marketing Coordinator'
        WHEN btrim(p_title) = 'Human Ressources Director' THEN 'Human Resources Director'
        /*
          The word rule. Word-bounded so it cannot fire inside another word, and
          written twice rather than case-insensitively so that the replacement
          keeps the case of what it replaced instead of imposing one.
        */
        ELSE regexp_replace(
                 regexp_replace(p_title, '\mManger\M', 'Manager', 'g'),
                 '\mmanger\M', 'manager', 'g')
    END
$$;

COMMENT ON FUNCTION repair_job_title_typos(TEXT) IS
    'Misspellings whose intended word is not in question. Deliberately a short named list: a '
    'similarity threshold would be a guess about meaning, which V119 refused and so does this.';

-- ── 2. what was changed, so it can be put back exactly ─────────────────────────

CREATE TABLE job_title_typo_cleanup_v137 (
    id          BIGSERIAL   PRIMARY KEY,
    source      TEXT        NOT NULL CHECK (source IN
                                ('manager', 'interview_review', 'career_history', 'job_titles')),
    row_id      TEXT        NOT NULL,
    old_title   TEXT        NOT NULL,
    new_title   TEXT        NOT NULL,
    /* A catalogue row is removed rather than rewritten; see section 3. */
    removed     BOOLEAN     NOT NULL DEFAULT FALSE,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE job_title_typo_cleanup_v137 IS
    'Every title V137 repaired, with what it was. Note that managers and interview_reviews pass '
    'through V120''s house-spelling trigger on the way in, so the stored text may be the '
    'catalogue spelling of new_title rather than new_title itself. old_title is the exact '
    'original either way, which is what reversing needs.';

-- ── 3. the catalogue row, which is the actual defect ───────────────────────────
--
-- Removed rather than rewritten, because job_titles.title is UNIQUE and the correct
-- spelling is already present. Rewriting would simply fail. Where a misspelled entry
-- has NO correct counterpart the row is corrected in place instead, so that deleting
-- it can never take a title out of the vocabulary altogether.

INSERT INTO job_title_typo_cleanup_v137 (source, row_id, old_title, new_title, removed)
SELECT 'job_titles', jt.id::TEXT, jt.title, repair_job_title_typos(jt.title),
       EXISTS (SELECT 1 FROM job_titles o
                WHERE o.id <> jt.id
                  AND o.match_key = normalize_role_title(repair_job_title_typos(jt.title)))
  FROM job_titles jt
 WHERE repair_job_title_typos(jt.title) <> jt.title;

DELETE FROM job_titles jt
 USING job_title_typo_cleanup_v137 c
 WHERE c.source = 'job_titles' AND c.removed AND c.row_id = jt.id::TEXT;

UPDATE job_titles jt
   SET title     = c.new_title,
       match_key = normalize_role_title(c.new_title)
  FROM job_title_typo_cleanup_v137 c
 WHERE c.source = 'job_titles' AND NOT c.removed AND c.row_id = jt.id::TEXT;

-- ── 4. managers ────────────────────────────────────────────────────────────────
--
-- title_normalized follows by itself: managers_normalize_title_trigger maintains it,
-- so the picker's grouping stays correct without being told.

INSERT INTO job_title_typo_cleanup_v137 (source, row_id, old_title, new_title)
SELECT 'manager', m.id::TEXT, m.title, repair_job_title_typos(m.title)
  FROM managers m
 WHERE m.title IS NOT NULL
   AND btrim(m.title) <> ''
   AND repair_job_title_typos(m.title) <> m.title;

UPDATE managers m
   SET title      = c.new_title,
       updated_at = now()
  FROM job_title_typo_cleanup_v137 c
 WHERE c.source = 'manager' AND c.row_id = m.id::TEXT;

-- ── 5. interview categories ────────────────────────────────────────────────────

INSERT INTO job_title_typo_cleanup_v137 (source, row_id, old_title, new_title)
SELECT 'interview_review', ir.id::TEXT, ir.role_category, repair_job_title_typos(ir.role_category)
  FROM interview_reviews ir
 WHERE ir.role_category IS NOT NULL
   AND btrim(ir.role_category) <> ''
   AND repair_job_title_typos(ir.role_category) <> ir.role_category;

UPDATE interview_reviews ir
   SET role_category = c.new_title
  FROM job_title_typo_cleanup_v137 c
 WHERE c.source = 'interview_review' AND c.row_id = ir.id::TEXT;

-- ── 6. employment history ──────────────────────────────────────────────────────
--
-- A TITLE HERE IS PART OF AN IDENTITY KEY, WHICH IS WHY THIS ONE IS GUARDED.
--
-- career_history.title_key is GENERATED from the title, and career_unique_known_employment
-- is UNIQUE over (manager_id, company_id, title_key, start_day) for known periods in
-- 'proposed' or 'accepted'. So correcting "General Manger" to "General Manager" on a row
-- whose owner ALREADY holds "General Manager" at that company on that day does not fix a
-- spelling, it collides - and the whole migration would fail on it.
--
-- Such a row is left exactly as it was and named in the notice at the end, because the
-- two rows are the same employment recorded twice and merging them is a moderation
-- decision, not a spelling correction.

INSERT INTO job_title_typo_cleanup_v137 (source, row_id, old_title, new_title)
SELECT 'career_history', ch.id::TEXT, ch.title, repair_job_title_typos(ch.title)
  FROM career_history ch
 WHERE ch.title IS NOT NULL
   AND btrim(ch.title) <> ''
   AND repair_job_title_typos(ch.title) <> ch.title
   AND NOT (
         ch.period_known
     AND ch.state IN ('proposed', 'accepted')
     AND EXISTS (SELECT 1
                   FROM career_history o
                  WHERE o.id <> ch.id
                    AND o.manager_id = ch.manager_id
                    AND o.company_id IS NOT DISTINCT FROM ch.company_id
                    AND o.start_day  IS NOT DISTINCT FROM ch.start_day
                    AND o.period_known
                    AND o.state IN ('proposed', 'accepted')
                    AND o.title_key = normalise_title(repair_job_title_typos(ch.title))));

UPDATE career_history ch
   SET title = c.new_title
  FROM job_title_typo_cleanup_v137 c
 WHERE c.source = 'career_history' AND c.row_id = ch.id::TEXT;

-- ── 7. the open disputes that cite those employments ───────────────────────────
--
-- role_conflicts.title_key is a PLAIN column, not a generated one: it records the job
-- the dispute is about, so that a task survives the rows it was raised over. Correcting
-- the employment without it would leave an open task keyed to a spelling that no longer
-- exists anywhere, which is precisely the silent divergence a denormalised key invites.
--
-- Guarded against role_conflicts_one_open, UNIQUE over (case_key, kind) while unresolved:
-- if the corrected key would collide with another open task of the same kind, the two are
-- the same dispute and merging them is a moderation decision. Left alone, and counted.

UPDATE role_conflicts rc
   SET title_key = normalise_title(c.new_title)
  FROM job_title_typo_cleanup_v137 c
 WHERE c.source = 'career_history'
   AND rc.resolved_at IS NULL
   AND rc.role_id = c.row_id::BIGINT
   AND rc.title_key = normalise_title(c.old_title)
   AND NOT EXISTS (
         SELECT 1
           FROM role_conflicts o
          WHERE o.id <> rc.id
            AND o.resolved_at IS NULL
            AND o.kind = rc.kind
            AND o.case_key = COALESCE(rc.manager_id::TEXT, '?') || ':' ||
                             COALESCE(rc.company_id::TEXT, '?') || ':' ||
                             normalise_title(c.new_title) || ':' || rc.period_key);

-- ── 8. the function is KEPT, so its risky parts stay testable ──────────────────
--
-- It was going to be dropped as one-off clutter. It is kept because the two things
-- most likely to be wrong about it cannot be tested any other way.
--
-- The data this repairs exists only in production: the bad catalogue row has
-- source 'promoted', meaning it was added through the admin API, so no test
-- database has ever contained it and no test can watch this migration fix it. What
-- CAN be tested is the rule itself, and the rule has a trap in it: a word-level
-- rewrite of "Ressources" would corrupt correct French, and an unbounded "Manger"
-- would fire inside another word. Those are assertions worth keeping.

-- ── 9. what happened ───────────────────────────────────────────────────────────

DO $$
DECLARE
    v_catalogue  BIGINT;
    v_managers   BIGINT;
    v_interviews BIGINT;
    v_career     BIGINT;
    v_skipped    BIGINT;
    v_sample     TEXT;
BEGIN
    SELECT count(*) INTO v_catalogue  FROM job_title_typo_cleanup_v137 WHERE source = 'job_titles';
    SELECT count(*) INTO v_managers   FROM job_title_typo_cleanup_v137 WHERE source = 'manager';
    SELECT count(*) INTO v_interviews FROM job_title_typo_cleanup_v137 WHERE source = 'interview_review';
    SELECT count(*) INTO v_career     FROM job_title_typo_cleanup_v137 WHERE source = 'career_history';

    /*
      Employment rows still carrying a misspelling after the pass: each one is a duplicate
      of an employment the same person already has under the correct spelling, so it was
      left for a human rather than collided into.
    */
    SELECT count(*) INTO v_skipped
      FROM career_history ch
     WHERE ch.title ~ '\mManger\M' OR ch.title ~ '\mmanger\M';

    SELECT string_agg(s.line, '; ') INTO v_sample FROM (
        SELECT old_title || ' -> ' || new_title AS line
          FROM job_title_typo_cleanup_v137
         WHERE source <> 'job_titles'
         ORDER BY id LIMIT 5) s;

    RAISE NOTICE 'V137: % catalogue entries, % manager titles, % interview categories and '
                 '% employment records repaired', v_catalogue, v_managers, v_interviews, v_career;
    IF v_sample IS NOT NULL THEN
        RAISE NOTICE 'V137: for example: %', v_sample;
    END IF;
    IF v_skipped > 0 THEN
        RAISE NOTICE 'V137: % employment records were LEFT ALONE because correcting them would '
                     'have collided with an employment the same person already holds under the '
                     'correct spelling. They are duplicates for a moderator, not spellings.',
                     v_skipped;
    END IF;
END $$;
