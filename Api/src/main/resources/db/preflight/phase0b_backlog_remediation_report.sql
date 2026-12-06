-- ============================================================================
-- PHASE 0b: DETERMINISTIC BACKLOG REMEDIATION REPORT
--
-- NO WRITES TO ANY APPLICATION TABLE. NO MODEL CALLS. ZERO ADDITIONAL AI SPEND.
--
-- This script proposes what to do with the pending moderation queue using only
-- what is already in the database: the pending rows themselves and the AI
-- verdicts that have ALREADY been paid for. It reaches no external service and
-- it asks no model anything.
--
-- HOW "NO WRITES" IS ENFORCED, in two stages, because PostgreSQL will not
-- create a temporary table inside a READ ONLY transaction:
--
--   Stage A builds the working set as TEMPORARY tables. Every statement is a
--           CREATE TEMPORARY TABLE ... AS SELECT. pg_temp is session-local and
--           disappears when psql disconnects, so nothing it does outlives the
--           run or is visible to anybody else. If you edit this stage, keep
--           that shape: it is the one place the script is not refused by the
--           server for trying to write.
--
--   Stage B reports. It is opened READ ONLY, so every figure below is produced
--           by a transaction the server itself will not let write.
--
-- ON_ERROR_STOP is on, so a mistake stops the script rather than cascading
-- through forty "transaction is aborted" lines.
--
-- WHY IT EXISTS. On 2026-12-02 the queue held 132 pending managers, 95 of them
-- held by the auto review. Seventy-six of those 95 were artifacts of ONE
-- defect: the anonymous search capture fires on a pause in typing and dedupes
-- on firstName|lastName|title|companyName, so a name being corrected produces a
-- new row on every pause. Six rows, one person:
--
--     Alan Ziemianin | hob nob | Food and Beverage Manager
--     Alan Ziemianin | hob nob | Food and Beverage Manager
--     Alan Ziemainin | hob nob | Food and Beverage Manager
--     Alan Zeimainin | hob nob | Food and Beverage Manager
--     Alan Zaimiani  | hob nob | Food and Beverage Manager
--     Alan Zaimiani  |         | Food and Beverage Manager
--
-- A model call was spent judging each of them as a separate human being.
--
-- WHY IT IS DETERMINISTIC AND NOT A MODEL. Clustering "Ziemianin" with
-- "Zaimiani" is string distance, not judgement: fuzzystrmatch and pg_trgm do it
-- exactly, repeatably and for nothing. Paying a language model per row to reach
-- the same answer is what produced 1,098 verdicts and about $30 in five hours.
-- The model is for questions that need the world; this one needs arithmetic.
--
-- WHAT IT WILL NOT DO. It never collapses two different first names onto one
-- row. "Tina John" becoming "Sarah John" is the same keystrokes as a corrected
-- spelling, and the difference between a typo and a second person cannot be
-- recovered from the strings - so those land in the AMBIGUOUS RESIDUE (result 4)
-- for a human, never in the proposed clusters. The same guard is why the
-- capture path no longer rewrites the earlier row: see
-- ManagerService.captureAnonymousSearch.
--
-- HOW TO RUN IT
--
--     psql "$DATABASE_URL" -f phase0b_backlog_remediation_report.sql
--
-- Add -o report.txt to keep the output. Nothing here needs a maintenance
-- window: it is seven SELECTs over a 132-row working set.
--
-- EXTENSIONS USED, all already installed in this database:
--   fuzzystrmatch  V26  levenshtein(), dmetaphone()
--   pg_trgm        V55  similarity()
--   unaccent       V94  unaccent()
--
-- This file lives in the Werkpages tree because Werkpages owns the shared
-- schema. It is a report, not a migration: it is not in db/migrations, it is
-- not in flyway_schema_history, and it has no checksum entry.
-- ============================================================================

\pset pager off
\timing off
\set ON_ERROR_STOP on

-- ============================ STAGE A: WORKING SET ==========================
BEGIN;
SET LOCAL statement_timeout = '120s';

-- ----------------------------------------------------------------------------
-- The shared derivation. Every result below reads from these.
-- ----------------------------------------------------------------------------
CREATE TEMPORARY TABLE phase0b_rows AS
SELECT
    m.id,
    m.name,
    m.company,
    m.title,
    m.country,
    m.state,
    m.created_at,
    m.capture_token,
    m.submitted_by,
    m.submitted_by IS NULL AS from_anonymous_capture,
    -- Normalised forms. unaccent first, so "Zieminín" and "Zieminin" compare
    -- as the same letters rather than as a spelling difference.
    lower(unaccent(regexp_replace(trim(m.name), '\s+', ' ', 'g')))                  AS nname,
    lower(unaccent(regexp_replace(coalesce(trim(m.company), ''), '\s+', ' ', 'g'))) AS ncompany,
    lower(unaccent(regexp_replace(coalesce(trim(m.title),   ''), '\s+', ' ', 'g'))) AS ntitle,
    -- First and last token of the name. The first token is the identity guard:
    -- a different first name is a different person unless one is being typed.
    split_part(lower(unaccent(regexp_replace(trim(m.name), '\s+', ' ', 'g'))), ' ', 1) AS nfirst,
    regexp_replace(lower(unaccent(regexp_replace(trim(m.name), '\s+', ' ', 'g'))),
                   '^.*\s', '')                                                        AS nlast,
    -- How much of the record is actually filled in. Decides the survivor.
    (CASE WHEN coalesce(trim(m.company), '') <> '' THEN 1 ELSE 0 END
   + CASE WHEN coalesce(trim(m.title),   '') <> '' THEN 1 ELSE 0 END
   + CASE WHEN coalesce(trim(m.country), '') <> '' THEN 1 ELSE 0 END
   + CASE WHEN coalesce(trim(m.state),   '') <> '' THEN 1 ELSE 0 END)                  AS filled_fields
FROM managers m
WHERE m.approval_status = 'pending_approval';

-- The verdict already purchased for each row: the most recent one, which is the
-- one the operator would be reading. Rows with no verdict are the ones the
-- sweep never reached.
CREATE TEMPORARY TABLE phase0b_verdicts AS
SELECT DISTINCT ON (r.manager_id)
    r.manager_id,
    r.verdict,
    r.confidence,
    r.corroboration,
    r.gate_reason,
    r.reason,
    r.duplicate_of,
    r.model,
    r.prompt_version,
    r.input_tokens,
    r.output_tokens,
    r.acted,
    r.created_at AS judged_at
FROM manager_auto_reviews r
ORDER BY r.manager_id, r.created_at DESC, r.id DESC;

-- ----------------------------------------------------------------------------
-- The pair graph. One row per ordered pair (a.id < b.id) that the rules say is
-- the same editing episode, with the rule that said so.
--
-- Every clause is symmetric and deterministic. Nothing here is a threshold
-- somebody tuned until the answer looked nice: the distances are the ones the
-- production data actually exhibits, and the ambiguous cases are excluded
-- rather than guessed.
-- ----------------------------------------------------------------------------
CREATE TEMPORARY TABLE phase0b_pairs AS
WITH candidate AS (
    SELECT
        a.id AS a_id, b.id AS b_id,
        a.nname AS a_name, b.nname AS b_name,
        a.nfirst AS a_first, b.nfirst AS b_first,
        a.nlast AS a_last, b.nlast AS b_last,
        a.ncompany AS a_co, b.ncompany AS b_co,
        a.ntitle AS a_title, b.ntitle AS b_title,
        abs(extract(epoch FROM (a.created_at - b.created_at))) AS seconds_apart,
        a.capture_token IS NOT NULL
            AND a.capture_token = b.capture_token AS same_episode_token
    FROM phase0b_rows a
    JOIN phase0b_rows b ON b.id > a.id
),
judged AS (
    SELECT
        c.*,
        -- SAME EMPLOYER. Equal, or one being typed into the other, or one still
        -- blank because the employer field had not been reached yet, or close
        -- enough by trigram that it is the same name spelled differently. The
        -- prefix rule mirrors findCapturedByNameAndCompany, which already
        -- treats "Lum" and "Lumenwerx" as one employer.
        (c.a_co = c.b_co
         OR c.a_co = '' OR c.b_co = ''
         OR (length(c.a_co) >= 3 AND c.b_co LIKE c.a_co || '%')
         OR (length(c.b_co) >= 3 AND c.a_co LIKE c.b_co || '%')
         OR (c.a_co <> '' AND c.b_co <> '' AND similarity(c.a_co, c.b_co) >= 0.6)
        ) AS same_employer,
        -- SAME ROLE. Equal, or one still being typed, or one blank.
        (c.a_title = c.b_title
         OR c.a_title = '' OR c.b_title = ''
         OR (length(c.a_title) >= 3 AND c.b_title LIKE c.a_title || '%')
         OR (length(c.b_title) >= 3 AND c.a_title LIKE c.b_title || '%')
        ) AS same_role,
        -- ONE NAME BEING TYPED INTO THE OTHER. "Jon Bouch" -> "Jon Bouchard".
        -- The safest clause in the file: a strict prefix cannot be two people
        -- unless one of them has a name that is a prefix of the other's, which
        -- the surname-length floor makes vanishingly unlikely to matter.
        (c.a_name <> c.b_name
         AND (c.b_name LIKE c.a_name || '%' OR c.a_name LIKE c.b_name || '%')
        ) AS prefix_chain,
        -- THE SAME PERSON'S NAME, MISSPELLED. Same first name, surname within
        -- two edits, surname long enough that two edits is a correction rather
        -- than most of the word. Ziemianin / Ziemainin / Zeimainin / Zaimiani.
        (c.a_first = c.b_first
         AND length(c.a_last) >= 4 AND length(c.b_last) >= 4
         AND levenshtein(c.a_last, c.b_last) BETWEEN 1 AND 3
        ) AS spelling_variant,
        -- THE SAME PERSON'S NAME, SPELLED BY EAR. Same first name, surname that
        -- sounds the same. Catches the pairs too far apart for levenshtein.
        (c.a_first = c.b_first
         AND c.a_last <> c.b_last
         AND length(c.a_last) >= 4 AND length(c.b_last) >= 4
         AND dmetaphone(c.a_last) = dmetaphone(c.b_last)
        ) AS phonetic_variant,
        -- THE IDENTITY GUARD, and the reason this report refuses rather than
        -- guesses. Two different first names are two different people, and
        -- "Tina John" -> "Sarah John" is indistinguishable from a corrected
        -- spelling by any string rule there is. Unless one first name is a
        -- prefix of the other - somebody mid-word - these rows never cluster.
        (c.a_first <> c.b_first
         AND NOT (c.b_first LIKE c.a_first || '%' OR c.a_first LIKE c.b_first || '%')
        ) AS different_person_guard
    FROM candidate c
)
SELECT
    a_id, b_id, a_name, b_name, a_co, b_co, a_title, b_title,
    seconds_apart,
    CASE
        WHEN same_episode_token THEN 'same capture token'
        WHEN a_name = b_name    THEN 'identical name'
        WHEN prefix_chain       THEN 'name being typed'
        WHEN spelling_variant   THEN 'surname within 3 edits'
        WHEN phonetic_variant   THEN 'surname sounds the same'
    END AS linked_by
FROM judged
WHERE NOT different_person_guard
  AND (
    -- A shared capture token is proof of one editing episode and needs no
    -- further evidence: the client minted it for one run of typing.
    same_episode_token
    -- WITHIN ONE SITTING. The episode token the client now sends expires on
    -- three minutes idle; thirty minutes here is the generous read of the same
    -- idea for the rows that predate it. The production clusters are seconds to
    -- a few minutes apart.
    OR (seconds_apart <= 1800 AND (
      -- AN IDENTICAL NAME, whatever else moved. Requiring the employer AND the
      -- role to match as well was tried first and was too strict to find the
      -- production cases: "Samer Jeha, Salesman, no employer" and "Samer Jeha,
      -- Driver / Operator at City of Calgary" are FOUR SECONDS apart and agree
      -- on neither, because both fields were still being filled in. The guard
      -- against merging two real people who share a name is that one of the two
      -- must still match, so "John Smith, Chef at A" and "John Smith, Nurse at
      -- B" stay apart.
      (a_name = b_name AND (same_employer OR same_role))
      -- A NAME BEING TYPED, or misspelled, needs the employer and the role to
      -- agree: the name itself is no longer doing the identifying.
      OR ((prefix_chain OR spelling_variant OR phonetic_variant)
          AND same_employer AND same_role)
    ))
  );

-- ----------------------------------------------------------------------------
-- Transitive closure: the connected components of the pair graph.
-- Ziemianin-Ziemainin and Ziemainin-Zeimainin make one cluster of three even
-- though the ends of the chain are four edits apart.
--
-- The component is named by its smallest member id, which makes the clustering
-- stable across runs and across ordering.
-- ----------------------------------------------------------------------------
CREATE TEMPORARY TABLE phase0b_clusters AS
WITH RECURSIVE undirected AS (
    SELECT a_id AS src, b_id AS dst FROM phase0b_pairs
    UNION ALL
    SELECT b_id AS src, a_id AS dst FROM phase0b_pairs
),
reach(root, node) AS (
    SELECT id, id FROM phase0b_rows
    UNION
    SELECT r.root, u.dst
    FROM reach r
    JOIN undirected u ON u.src = r.node
),
component AS (
    SELECT node AS id, min(root) AS cluster_id
    FROM reach
    GROUP BY node
)
SELECT c.cluster_id, c.id
FROM component c;

CREATE INDEX ON phase0b_clusters (cluster_id);
CREATE INDEX ON phase0b_rows (id);
COMMIT;

-- ============================ STAGE B: THE REPORT ===========================
-- Opened READ ONLY. Every number below comes out of a transaction the server
-- will not allow to write, whatever anybody edits into it.
BEGIN;
SET TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '120s';

-- ----------------------------------------------------------------------------
-- RESULT 1 - HEADLINE. What the queue is actually made of.
-- ----------------------------------------------------------------------------
\echo
\echo '=== 1. HEADLINE ==========================================================='
SELECT
    count(*)                                                     AS pending_rows,
    count(*) FILTER (WHERE from_anonymous_capture)               AS from_anonymous_search,
    count(*) FILTER (WHERE NOT from_anonymous_capture)           AS from_an_account,
    (SELECT count(*) FROM phase0b_rows r
      WHERE NOT EXISTS (SELECT 1 FROM phase0b_verdicts v WHERE v.manager_id = r.id))
                                                                 AS never_judged,
    (SELECT count(DISTINCT cluster_id) FROM phase0b_clusters)     AS distinct_people_proposed
FROM phase0b_rows;

\echo
\echo '--- what the already-purchased verdicts said -------------------------------'
SELECT
    coalesce(v.verdict, '(never judged)') AS verdict,
    coalesce(v.confidence, '-')           AS confidence,
    coalesce(v.corroboration, '-')        AS corroboration,
    count(*)                              AS rows,
    sum(coalesce(v.input_tokens, 0))      AS input_tokens,
    sum(coalesce(v.output_tokens, 0))     AS output_tokens
FROM phase0b_rows r
LEFT JOIN phase0b_verdicts v ON v.manager_id = r.id
GROUP BY 1, 2, 3
ORDER BY rows DESC;

-- ----------------------------------------------------------------------------
-- RESULT 2 - PROPOSED CLUSTERS, with a survivor chosen deterministically.
--
-- Survivor order, in full:
--   1. a purchased 'approve' at high confidence, if one of them has it - the
--      money is already spent and that is the row it endorsed;
--   2. the most complete record;
--   3. the longest name - a finished surname beats a prefix of it;
--   4. the latest arrival, then the lowest id, so the answer never wobbles.
--
-- NOTHING IS APPLIED. These are proposals for a human to accept.
-- ----------------------------------------------------------------------------
\echo
\echo '=== 2. PROPOSED CLUSTERS =================================================='
WITH sized AS (
    SELECT cluster_id, count(*) AS n FROM phase0b_clusters GROUP BY cluster_id HAVING count(*) > 1
),
/*
  WHICH FIELDS THE CLUSTER DISAGREES ABOUT, so the operator can see where the
  survivor pick is a real choice rather than a formality. "Jon Bouchard at
  Lasermaxx" and "Jon Bouchard at Mazz" are one person whose employer was
  retyped, and no rule in this file knows which of the two they meant.
*/
disagreement AS (
    SELECT
        cl.cluster_id,
        count(DISTINCT nullif(r.ncompany, '')) AS distinct_employers,
        count(DISTINCT nullif(r.ntitle,   '')) AS distinct_roles
    FROM phase0b_clusters cl
    JOIN phase0b_rows r ON r.id = cl.id
    GROUP BY cl.cluster_id
),
ranked AS (
    SELECT
        cl.cluster_id,
        r.*,
        v.verdict, v.confidence, v.corroboration,
        row_number() OVER (
            PARTITION BY cl.cluster_id
            ORDER BY
                (v.verdict = 'approve' AND v.confidence = 'high') DESC NULLS LAST,
                r.filled_fields DESC,
                length(r.nname) DESC,
                r.created_at DESC,
                r.id ASC
        ) AS pick
    FROM phase0b_clusters cl
    JOIN sized s ON s.cluster_id = cl.cluster_id
    JOIN phase0b_rows r ON r.id = cl.id
    LEFT JOIN phase0b_verdicts v ON v.manager_id = r.id
)
SELECT
    ranked.cluster_id,
    CASE WHEN ranked.pick = 1 THEN 'SURVIVOR' ELSE 'retire' END AS proposal,
    ranked.id, ranked.name, ranked.company, ranked.title, ranked.country, ranked.state,
    ranked.filled_fields,
    coalesce(ranked.verdict, '(never judged)') AS purchased_verdict,
    coalesce(ranked.confidence, '-')           AS confidence,
    to_char(ranked.created_at, 'YYYY-MM-DD HH24:MI:SS') AS created_at,
    (SELECT string_agg(DISTINCT p.linked_by, ', ')
       FROM phase0b_pairs p
      WHERE p.a_id = ranked.id OR p.b_id = ranked.id) AS linked_by,
    CASE
        WHEN d.distinct_employers > 1 AND d.distinct_roles > 1 THEN 'employer AND role disagree'
        WHEN d.distinct_employers > 1                          THEN 'employer disagrees'
        WHEN d.distinct_roles     > 1                          THEN 'role disagrees'
        ELSE ''
    END AS needs_a_human_on
FROM ranked
JOIN disagreement d ON d.cluster_id = ranked.cluster_id
ORDER BY ranked.cluster_id, ranked.pick, ranked.id;

-- ----------------------------------------------------------------------------
-- RESULT 3 - PREFIX CHAINS on their own.
--
-- The subset safe enough to act on in bulk: one name is literally the start of
-- the other, same employer, same role, minutes apart. "Jon Bouch" is not a
-- person who happens to share a workplace with "Jon Bouchard".
-- ----------------------------------------------------------------------------
\echo
\echo '=== 3. PREFIX CHAINS (the safest subset) =================================='
SELECT
    p.a_id, p.a_name AS typed_first,
    p.b_id, p.b_name AS typed_later,
    p.a_co, p.b_co, p.a_title,
    round(p.seconds_apart)::int AS seconds_apart
FROM phase0b_pairs p
WHERE p.linked_by = 'name being typed'
ORDER BY p.seconds_apart, p.a_id;

-- ----------------------------------------------------------------------------
-- RESULT 4 - AMBIGUOUS RESIDUE. A person decides these, and the report says
-- why it would not.
--
-- The first group is the one that matters: same surname, same employer, same
-- role, minutes apart, DIFFERENT first name. Every one of these is either a
-- corrected first name or a second person looked up in the same sitting, and
-- no string rule can tell which. Collapsing them would delete a real search;
-- publishing both might invent a colleague.
-- ----------------------------------------------------------------------------
\echo
\echo '=== 4. AMBIGUOUS RESIDUE (human decides) =================================='
WITH near_miss AS (
    SELECT
        a.id AS a_id, a.name AS a_name, b.id AS b_id, b.name AS b_name,
        a.company AS a_co, b.company AS b_co, a.title AS a_title,
        abs(extract(epoch FROM (a.created_at - b.created_at))) AS seconds_apart,
        CASE
            WHEN a.nlast = b.nlast THEN 'same surname, different first name'
            WHEN levenshtein(a.nlast, b.nlast) <= 2 THEN 'similar surname, different first name'
        END AS why_unresolved
    FROM phase0b_rows a
    JOIN phase0b_rows b ON b.id > a.id
    WHERE a.nfirst <> b.nfirst
      AND NOT (b.nfirst LIKE a.nfirst || '%' OR a.nfirst LIKE b.nfirst || '%')
      AND length(a.nlast) >= 4 AND length(b.nlast) >= 4
      AND (a.nlast = b.nlast
           OR (length(a.nlast) >= 5 AND length(b.nlast) >= 5
               AND levenshtein(a.nlast, b.nlast) <= 2))
      /*
        BOTH EMPLOYERS NAMED, AND THE SAME ONE. The clustering above waives a
        blank employer because somebody mid-form has not reached the field yet.
        Waiving it HERE manufactures pairs instead: with the waiver this listed
        "Samer Jeha" (no employer) against "Tina John at Sunrise Dental" purely
        because levenshtein('jeha','john') is 3, which is two strangers and
        exactly the noise that makes a residue list get ignored.
      */
      AND a.ncompany <> '' AND b.ncompany <> ''
      AND (a.ncompany = b.ncompany
           OR (length(a.ncompany) >= 3 AND b.ncompany LIKE a.ncompany || '%')
           OR (length(b.ncompany) >= 3 AND a.ncompany LIKE b.ncompany || '%')
           OR similarity(a.ncompany, b.ncompany) >= 0.6)
      AND abs(extract(epoch FROM (a.created_at - b.created_at))) <= 1800
)
SELECT a_id, a_name, b_id, b_name, a_co, b_co, a_title,
       round(seconds_apart)::int AS seconds_apart, why_unresolved
FROM near_miss
WHERE why_unresolved IS NOT NULL
ORDER BY seconds_apart, a_id;

-- ----------------------------------------------------------------------------
-- RESULT 5 - SINGLETONS. Rows nothing clusters with, which is one decision
-- each, with the verdict already paid for beside them so the decision does not
-- need a second one.
-- ----------------------------------------------------------------------------
\echo
\echo '=== 5. SINGLETONS (one decision each) ====================================='
WITH sized AS (
    SELECT cluster_id, count(*) AS n FROM phase0b_clusters GROUP BY cluster_id
)
SELECT
    r.id, r.name, r.company, r.title, r.country, r.state,
    r.from_anonymous_capture,
    coalesce(v.verdict, '(never judged)') AS purchased_verdict,
    coalesce(v.confidence, '-')           AS confidence,
    coalesce(v.corroboration, '-')        AS corroboration,
    coalesce(v.gate_reason, '-')          AS gate_reason,
    left(coalesce(v.reason, ''), 160)     AS reason,
    to_char(r.created_at, 'YYYY-MM-DD HH24:MI') AS created_at
FROM phase0b_clusters cl
JOIN sized s ON s.cluster_id = cl.cluster_id AND s.n = 1
JOIN phase0b_rows r ON r.id = cl.id
LEFT JOIN phase0b_verdicts v ON v.manager_id = r.id
ORDER BY coalesce(v.verdict, 'zzz'), r.created_at;

-- ----------------------------------------------------------------------------
-- RESULT 6 - THE SPEND ALREADY MADE, over the WHOLE table and not just the
-- queue. This is the number that paid for the Phase 0 scope fix: an 'approve'
-- on a row that was already published changed nothing, and that is the shape
-- most of the first 1,098 verdicts had.
-- ----------------------------------------------------------------------------
\echo
\echo '=== 6. VERDICTS ALREADY PURCHASED, ALL ROWS ==============================='
SELECT
    r.subject_status,
    r.verdict,
    r.acted,
    count(*)                            AS verdicts,
    sum(coalesce(r.input_tokens, 0))    AS input_tokens,
    sum(coalesce(r.output_tokens, 0))   AS output_tokens,
    min(r.created_at)                   AS first_at,
    max(r.created_at)                   AS last_at
FROM manager_auto_reviews r
GROUP BY 1, 2, 3
ORDER BY verdicts DESC;

\echo
\echo '--- rows still unjudged, by status (what each workstream has left) --------'
SELECT approval_status,
       count(*) AS unjudged
FROM managers
WHERE auto_reviewed_at IS NULL
GROUP BY 1
ORDER BY unjudged DESC;

-- ----------------------------------------------------------------------------
-- RESULT 7 - WHAT ACTING ON RESULTS 2 AND 3 WOULD SAVE.
-- ----------------------------------------------------------------------------
\echo
\echo '=== 7. WHAT THE PROPOSALS WOULD REMOVE FROM THE QUEUE ====================='
WITH sized AS (
    SELECT cluster_id, count(*) AS n FROM phase0b_clusters GROUP BY cluster_id
)
SELECT
    count(*) FILTER (WHERE s.n > 1)                  AS rows_in_clusters,
    count(DISTINCT s.cluster_id) FILTER (WHERE s.n > 1) AS clusters,
    count(*) FILTER (WHERE s.n > 1)
      - count(DISTINCT s.cluster_id) FILTER (WHERE s.n > 1) AS rows_retired_if_accepted,
    count(*) FILTER (WHERE s.n = 1)                  AS singletons
FROM phase0b_clusters cl
JOIN sized s ON s.cluster_id = cl.cluster_id;

ROLLBACK;

\echo
\echo 'Report complete. Stage B was READ ONLY and has been rolled back; stage A'
\echo 'touched only session-local temporary tables. No application table changed'
\echo 'and no model was called.'
