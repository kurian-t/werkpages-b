-- ─────────────────────────────────────────────────────────────────────────────
-- WHICH OPERATION WROTE THIS EMPLOYMENT ROW
--
-- career_history.source already says what KIND of thing asserted an employment:
-- 'contributor', 'moderator', 'import', 'research'. It does not say WHICH one, and
-- for rows a merge materialises that distinction is the difference between a safe
-- retry and a duplicated job.
--
--
-- THE PROBLEM THIS SOLVES
--
-- A manager's current job is asserted by managers.company / managers.title /
-- managers.company_id and is not written into career_history until something
-- materialises it. So merging two profiles whose jobs lived only on the manager
-- records moved nothing, and the absorbed profile's employment was dropped when
-- its row was marked merged_into. The merge now materialises both headlines
-- first, through the same canonical helper the career editor uses.
--
-- That raises a question the merge has to answer twice, and the two answers are
-- NOT the same question:
--
--   IS THIS MANAGER RECORD'S ASSERTION ALREADY WRITTEN DOWN?
--     Company and title, because that is the whole of what a headline carries.
--     Asked only of a headline being materialised.
--
--   ARE THESE TWO EMPLOYMENT RECORDS THE SAME EMPLOYMENT?
--     Company AND title AND start day AND both periods known. Unchanged by this
--     migration. Company and title alone are NOT proof: somebody can hold one
--     title at one employer twice, having left and been hired back, and folding
--     those together destroys a real employment and reattributes its ratings.
--
-- Conflating them is the tempting shortcut, and it is wrong in the direction that
-- loses data. source_ref keeps them apart: a merge retry recognises its OWN
-- earlier row by name instead of inferring it from a value match that would also
-- catch a legitimate return.
--
--
-- THE FORMAT
--
-- '<operation>:<id>', and currently only 'merge:<manager_merge_events.id>'. Text
-- rather than a foreign key on purpose: the column is for provenance from any
-- operation that materialises an employment, and constraining it to one table's
-- ids now would mean another migration for the second caller. The id is readable
-- and joinable by hand, which is what an operator actually needs.
--
--
-- RMM COMPATIBILITY, per CLAUDE.md section 10
--
-- A NULLABLE column with NO default and NO check. RMM's INSERTs into
-- career_history name their columns and omit this one, so they continue to work
-- unchanged, and every existing row keeps a NULL that correctly reads as "not
-- written by a named operation". Nothing in RMM reads it. This is the one shape
-- that section 10 lists as ordinarily backward-compatible, and the deployment
-- order in section 11 still applies: WerkPages migrates, then RMM.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE career_history ADD COLUMN IF NOT EXISTS source_ref TEXT;

COMMENT ON COLUMN career_history.source_ref IS
  'Which operation wrote this row, as <operation>:<id> - currently only '
  'merge:<manager_merge_events.id>. NULL for every row written by an ordinary '
  'contribution. Lets a merge retry recognise its own earlier materialisation '
  'without treating company + title as proof of duplicate employment, which it is '
  'not: a return to the same title at the same employer is a second employment.';

-- The retry lookup, and the only access pattern: "did THIS merge already
-- materialise an employment onto this person". Partial, because the overwhelming
-- majority of rows are ordinary contributions with no source_ref at all.
CREATE INDEX IF NOT EXISTS career_history_source_ref
    ON career_history (manager_id, source_ref)
    WHERE source_ref IS NOT NULL;
