-- V141: AN ORDER AN ADMIN CAN STATE, for a trajectory dates cannot order.
--
-- WHY THIS EXISTS
--
-- A merge brings one person's two profiles together, and the jobs that arrive carry no dates:
-- a manager record asserts WHERE somebody works and never SINCE WHEN, so an employment
-- materialised from one has nothing to sort by. The trajectory therefore fell back to its
-- documented assumption, "no date means older", and drew the job an admin had just approved at
-- the far end of the person's history, under a profile header that still named the employer they
-- had left.
--
-- Reported twice as the merge discarding the new role. It never discarded it; it had no way to
-- place it, and no way for the person who DID know to say.
--
-- So: the admin arranges the roles when they merge, and that arrangement is stored.
--
-- ASCENDING IS OLDEST FIRST, matching the trajectory's own direction (client/lib/careerRoles.ts
-- orders oldest first, and compareCareerStages is the single definition of that). The admin UI may
-- present the list current-first if that reads better; the stored direction is the one the renderer
-- already uses, so no reader has to invert anything.
--
-- NULL MEANS NOBODY STATED ONE, which is every row written before this and every row written by
-- any path that does not ask. Readers fall back to dates exactly as they do today, so this column
-- changes nothing until somebody fills it in.
--
-- SHARED-SCHEMA SAFETY (CLAUDE.md section 10): nullable, no default, no constraint. An RMM INSERT
-- that names no display_order is unaffected, and RMM reads the column through the same repository
-- SQL as WerkPages.

ALTER TABLE career_history
  ADD COLUMN IF NOT EXISTS display_order INTEGER;

COMMENT ON COLUMN career_history.display_order IS
  'The position an admin gave this role in the career trajectory, ascending = oldest first. '
  'NULL where nobody stated one, which is the default and the common case: readers fall back to '
  'start_date, and then to the "no date means older" assumption. Set by the merge arrangement '
  '(ManagerMergeService.applyArrangement), which is the one place a human is asked to order roles '
  'that have no dates to order them by.';

-- NO INDEX, deliberately. Every read of this column is already scoped to one manager - the profile
-- payload aggregates career_history by manager_id and the segments query groups within one - so the
-- sort is over a handful of rows that the existing manager_id access path has already found. An
-- index here would be one more thing to maintain on every career_history write and would not be
-- used. Section 28: no obvious inefficiency, and no premature optimisation either.
