-- EVERY TITLE IS WRITTEN IN THE HOUSE SPELLING, FROM NOW ON AND NOT JUST TODAY.
--
-- V119 was a one-off backfill. It expanded acronyms across 554 rows and then stopped existing, so
-- the next person to type "ceo", "vice president" or "Chief data officer" put it straight back.
-- Nothing in the application normalises a title on write: the picker SUGGESTS and accepts free
-- text, which it must, because plenty of real titles are company-specific.
--
-- So the rule moves into the database, where every writer passes through it: the add form, the
-- search paths, the admin edit, RateMyManagers, a psql session, all of them.
--
-- WHAT THE HOUSE SPELLING IS, in the order the rules apply
--
--   1. V119's canonicalize_job_title(): expand an acronym with exactly ONE reading in the
--      catalogue, never one in brackets, and write "<President rank> <dept>" with "of".
--   2. comma_department_title(): "<catalogue rank>, <department>" becomes "<rank> of
--      <department>", with the guards below.
--   3. the catalogue's own spelling: if the result's normalised key matches exactly one
--      job_titles row, store THAT row's text. This is what turns "vice president" into "Vice
--      President" and "Chief data officer" into "Chief Data Officer".
--
-- WHAT THE COMMA RULE REFUSES, learned the hard way from two production previews
--
-- Every failure had the same shape: the text after the comma was another ROLE, not a department.
--
--     Co-Founder, CEO & Director       two roles
--     Pharmacist, Pharmacy Manager     two roles
--     Vice President, Controller       two roles
--     Director, Technology Leader      two roles
--     Vice President for Missions, Emeritus    a modifier, not a department
--     Directeur, Mécanique             French; "of" does not belong in it
--     PDG, cofondatrice et responsable du volet marketing      French, and two roles
--     Director, or                     not words
--     Director of Finance, Hotels...   the rank already says "of"
--
-- So a comma title is rewritten only when ALL hold: exactly one comma; the rank is a catalogue
-- title; the rank has no "of"; the department is ASCII letters and spaces, three or more; the
-- department contains no role word and no French function word; the result fits in 100 characters.
--
-- WHAT IT STILL WILL NOT DO
--
-- A title the catalogue has never seen, "Salesman" or "Locksmith", is stored exactly as typed.
-- Nothing can canonicalise wording it has no entry for. That is what the admin Job Titles tab is
-- for: promote it, and from then on this rule holds it to that spelling.

-- ── 1. the comma rule ───────────────────────────────────────────────────────

CREATE OR REPLACE FUNCTION comma_department_title(p_title TEXT) RETURNS TEXT
LANGUAGE plpgsql STABLE AS $$
DECLARE
    v_head TEXT;
    v_rest TEXT;
    v_out  TEXT;
BEGIN
    IF p_title IS NULL OR btrim(p_title) = '' THEN RETURN p_title; END IF;

    -- Exactly one comma. "Chairman, Founder, and CEO" is a list, not a rank and a department.
    IF length(p_title) - length(replace(p_title, ',', '')) <> 1 THEN RETURN p_title; END IF;

    v_head := btrim(split_part(p_title, ',', 1));
    v_rest := btrim(split_part(p_title, ',', 2));

    -- A rank that already says "of" would end up saying it twice.
    IF v_head ~* '\mof\M' THEN RETURN p_title; END IF;

    /*
      ASCII letters and spaces, three or more. This refuses "Director, or", anything carrying
      brackets, slashes or ampersands, and every French title: "Directeur, Mécanique" and
      "Chef, Approvisionnement Stratégique" are not improved by an English "of".
    */
    IF v_rest !~ '^[A-Za-z][A-Za-z ]{2,}$' THEN RETURN p_title; END IF;

    /*
      AND THE DEPARTMENT MUST NOT BE ANOTHER ROLE. This is the guard that matters: it is the one
      that stops "Pharmacist of Pharmacy Manager" and "Vice President of Controller". The French
      function words are here too, for the accent-free French titles like
      "Chef, Encadrement Et Soutien En Administration De Contrats".
    */
    IF v_rest ~* ('\m(' ||
            'ceo|cfo|cto|coo|cio|cmo|cpo|chro|cro|vp|svp|evp|avp|' ||
            'chief|president|director|manager|officer|founder|cofounder|' ||
            'partner|owner|lead|leader|head|supervisor|chairman|chair|principal|' ||
            'architect|engineer|analyst|specialist|assistant|associate|executive|' ||
            'administrator|coordinator|consultant|advisor|counsel|controller|' ||
            'emeritus|student|intern|trainee|dean|' ||
            'responsable|cofondatrice|cofondateur|adjoint|et|de|du|des|en|la|le|les' ||
        ')\M') THEN
        RETURN p_title;
    END IF;

    -- The rank has to be one the catalogue holds, or this is guesswork about what a title means.
    IF NOT EXISTS (SELECT 1 FROM job_titles jt
                    WHERE jt.match_key = normalize_role_title(v_head)) THEN
        RETURN p_title;
    END IF;

    v_out := v_head || ' of ' || v_rest;
    IF length(v_out) > 100 THEN RETURN p_title; END IF;
    RETURN v_out;
END $$;

COMMENT ON FUNCTION comma_department_title(TEXT) IS
    'Rewrites "<catalogue rank>, <department>" as "<rank> of <department>", refusing every title '
    'whose text after the comma is another role, a modifier, French, or not plain words.';

-- ── 2. the house spelling, all three rules in order ─────────────────────────

CREATE OR REPLACE FUNCTION house_job_title(p_title TEXT) RETURNS TEXT
LANGUAGE plpgsql STABLE AS $$
DECLARE
    v_out       TEXT;
    v_catalogue TEXT;
BEGIN
    IF p_title IS NULL OR btrim(p_title) = '' THEN RETURN p_title; END IF;

    v_out := comma_department_title(canonicalize_job_title(p_title));

    /*
      THE CATALOGUE'S OWN SPELLING WINS.

      Only where the normalised key matches EXACTLY ONE catalogue row: two rows sharing a key
      would make this a coin toss, and a coin toss is what the whole design refuses. This is the
      rule that turns "vice president" into "Vice President" - the acronym rules never touch case.
    */
    SELECT jt.title INTO v_catalogue
      FROM job_titles jt
     WHERE jt.match_key = normalize_role_title(v_out)
     GROUP BY jt.title
     HAVING count(*) >= 1
     LIMIT 2;

    IF (SELECT count(DISTINCT jt.title) FROM job_titles jt
         WHERE jt.match_key = normalize_role_title(v_out)) = 1 THEN
        SELECT min(jt.title) INTO v_catalogue
          FROM job_titles jt WHERE jt.match_key = normalize_role_title(v_out);
        IF v_catalogue IS NOT NULL THEN v_out := v_catalogue; END IF;
    END IF;

    RETURN v_out;
END $$;

COMMENT ON FUNCTION house_job_title(TEXT) IS
    'The spelling a job title is stored in: acronyms expanded, a department written with "of", '
    'and the catalogue''s own text where the catalogue knows the title. Applied by trigger on '
    'every write, because the picker suggests and cannot enforce.';

-- ── 3. the trigger ──────────────────────────────────────────────────────────
--
-- NAMED SO IT RUNS FIRST. Triggers of the same timing fire in alphabetical order, and
-- managers_normalize_title computes title_normalized FROM title: if it ran first it would key the
-- row by the spelling this is about to replace. "h" sorts before "n".

CREATE OR REPLACE FUNCTION managers_house_title_trigger() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    NEW.title := house_job_title(NEW.title);
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS managers_house_title ON managers;
CREATE TRIGGER managers_house_title
    BEFORE INSERT OR UPDATE OF title ON managers
    FOR EACH ROW EXECUTE FUNCTION managers_house_title_trigger();

CREATE OR REPLACE FUNCTION interview_house_title_trigger() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    NEW.role_category := house_job_title(NEW.role_category);
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS interview_house_title ON interview_reviews;
CREATE TRIGGER interview_house_title
    BEFORE INSERT OR UPDATE OF role_category ON interview_reviews
    FOR EACH ROW EXECUTE FUNCTION interview_house_title_trigger();

-- ── 4. and the rows that are already here ───────────────────────────────────
--
-- Recorded first, so this is reversible exactly. Every status, pending included: a title an admin
-- is about to approve must be the one that goes live.

CREATE TABLE job_title_cleanup_v120 (
    id         BIGSERIAL PRIMARY KEY,
    source     TEXT        NOT NULL CHECK (source IN ('manager', 'interview_review')),
    row_id     TEXT        NOT NULL,
    old_title  TEXT        NOT NULL,
    new_title  TEXT        NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO job_title_cleanup_v120 (source, row_id, old_title, new_title)
SELECT 'manager', m.id::TEXT, m.title, house_job_title(m.title)
  FROM managers m
 WHERE m.title IS NOT NULL AND btrim(m.title) <> ''
   AND house_job_title(m.title) <> m.title;

INSERT INTO job_title_cleanup_v120 (source, row_id, old_title, new_title)
SELECT 'interview_review', ir.id::TEXT, ir.role_category, house_job_title(ir.role_category)
  FROM interview_reviews ir
 WHERE ir.role_category IS NOT NULL AND btrim(ir.role_category) <> ''
   AND house_job_title(ir.role_category) <> ir.role_category;

UPDATE managers m SET title = c.new_title, updated_at = now()
  FROM job_title_cleanup_v120 c
 WHERE c.source = 'manager' AND c.row_id = m.id::TEXT;

UPDATE interview_reviews ir SET role_category = c.new_title
  FROM job_title_cleanup_v120 c
 WHERE c.source = 'interview_review' AND c.row_id = ir.id::TEXT;

DO $$
DECLARE v_m BIGINT; v_i BIGINT; v_sample TEXT;
BEGIN
    SELECT count(*) INTO v_m FROM job_title_cleanup_v120 WHERE source = 'manager';
    SELECT count(*) INTO v_i FROM job_title_cleanup_v120 WHERE source = 'interview_review';
    SELECT string_agg(s.line, '; ') INTO v_sample FROM (
        SELECT old_title || ' -> ' || new_title AS line
          FROM job_title_cleanup_v120 ORDER BY id LIMIT 5) s;
    RAISE NOTICE 'V120: % manager titles and % interview categories written in the house spelling',
                 v_m, v_i;
    IF v_sample IS NOT NULL THEN RAISE NOTICE 'V120: for example: %', v_sample; END IF;
    RAISE NOTICE 'V120: from now on the trigger holds every write to it';
END $$;
