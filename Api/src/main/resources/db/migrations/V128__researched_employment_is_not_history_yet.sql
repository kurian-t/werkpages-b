-- A ROLE THE PLATFORM RESEARCHED IS NOT CAREER HISTORY UNTIL A MODERATOR SAYS SO.
--
-- V126 and V127 gave the discovery pipeline the ability to propose an
-- employment for an already-published manager: a career_history row in state
-- 'proposed', at the same employer, written only when a passage retrieved from
-- a permitted source names the person beside that employer and spells the
-- researched title. The intent was that it sit in the moderation queue like any
-- other unaccepted employment and change nothing until accepted.
--
-- IT DID NOT SIT QUIETLY. Four readers of career_history filter on manager_id
-- and not on state, so the row was live the moment it was written:
--
--   1. the profile aggregate in ManagerRepository.SELECT_BODY
--        json_agg over career_history with no state predicate, so the row
--        appeared in the PUBLIC careerHistory array on every profile read,
--        indistinguishable from accepted history.
--
--   2. syncHeadlineFromCareerHistory
--        SELECT DISTINCT ON (manager_id) ... ORDER BY (end_date IS NULL) DESC.
--        A researched row has no end date, so it joins the open group, and on a
--        manager with no other open role it WINS and rewrites managers.company,
--        managers.title and managers.status. The public headline, from a web
--        page, with nobody having agreed to it.
--
--   3. findCurrentRoleStart
--        WHERE end_date IS NULL, no state predicate. The researched row reads as
--        the current role, so a genuinely newer role is then judged older than
--        it and refused the headline.
--
--   4. findSelectableEmployments
--        offers 'proposed' deliberately, because a CONTRIBUTOR's proposal is
--        somebody's account of a job and they may well be the person rating it.
--        A researched row is nobody's account: it would invite a contributor to
--        file a rating against an employment the platform inferred.
--
-- WHY A NEW source VALUE RATHER THAN FILTERING ON state
--
-- Because 'proposed' means two different things and only one of them is this.
-- A contributor proposing a job they held is a person standing behind a claim;
-- the platform proposing one from a search result is not. Those must be
-- distinguishable, and source is where this schema already records "who said
-- so": 'contributor', 'admin', 'import'.
--
-- 'import' was the closest existing value and is wrong for it:
-- materialiseManagerRecordEmployment writes 'import' for the manager record's
-- OWN employment, which is exactly what somebody rating their current boss
-- needs to pick, and findSelectableEmployments' comment says so in as many
-- words. Reusing it would have made the two indistinguishable in the one place
-- the distinction matters.
--
-- WHAT THIS DELIBERATELY DOES NOT CHANGE
--
-- Contributor-proposed rows. They are visible on the public profile today, and
-- whether an unaccepted contributor claim should be is a product question that
-- predates this work by a year and is recorded as a finding rather than decided
-- here. Every predicate below names source AND state, so a contributor's
-- proposal behaves exactly as it does now.
--
-- AND ONE THING CHECKED RATHER THAN ASSUMED
--
-- career_history.source has NO CHECK constraint. V97 added it as
-- `source TEXT NOT NULL DEFAULT 'import'` and constrained nothing; the
-- `..._source_known` CHECK that looks like its counterpart belongs to
-- role_claims, and career_history's only source-ish constraints are on
-- declared_source, which is a different column about a location. Verified
-- against pg_constraint on a migrated database rather than inferred from the
-- migration text, because an ALTER dropping a constraint that does not exist
-- fails the whole migration.
--
-- So 'research' is already writable and this migration adds no CHECK. A CHECK
-- would be a worthwhile tightening on its own and is NOT bundled in here: it
-- would have to be proven against production's existing values first, and that
-- is a separate change with its own evidence.
--
-- ADDITIVE: one function and two comments. No column changes, no constraint
-- changes, no data changes.

COMMENT ON COLUMN career_history.source IS
  'Who said so. contributor: a person''s own account. admin: a moderator. import: the manager '
  'record''s own employment, materialised. research: the discovery pipeline proposed it from a '
  'retrieved source, and it is NOT history until a moderator accepts it.';

-- ----------------------------------------------------------------------------
-- The shared named predicate
-- ----------------------------------------------------------------------------
--
-- Section 21: query filtering belongs in explicit repository SQL, with shared
-- named predicate helpers where necessary. Five readers need this exact test
-- and five copies of it is five places for one to be forgotten, which is how
-- the leak above happened in the first place.
--
-- IMMUTABLE and SQL-bodied, so the planner inlines it and it costs nothing in a
-- WHERE clause. It reads two scalars and touches no table.
CREATE OR REPLACE FUNCTION career_row_is_unaccepted_research(p_state TEXT, p_source TEXT)
RETURNS BOOLEAN
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT p_state = 'proposed' AND p_source = 'research';
$$;

COMMENT ON FUNCTION career_row_is_unaccepted_research(TEXT, TEXT) IS
  'TRUE for an employment the discovery pipeline proposed and no moderator has accepted. Such a '
  'row must not appear as career history, decide the headline, count as the current role, or be '
  'offered for a rating. Accepting it clears the predicate by changing state, with no other edit.';
