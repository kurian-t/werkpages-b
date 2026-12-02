-- ROLLBACK FOR V120, which put the house job-title spelling on every write.
--
-- V120 added two BEFORE INSERT OR UPDATE triggers and three functions. It wrote no data of its
-- own: every row it has changed since was changed by one of those triggers as that row was
-- written. So this undo removes the rule and leaves the rows alone, which is the only honest
-- thing it can do.
--
-- WHAT THIS DOES NOT RESTORE, and why that is correct
--
-- A title the trigger normalised on the way in has no "before" recorded anywhere. V119's backfill
-- had job_title_cleanup_v119 precisely because a one-off rewrite CAN be reversed exactly; a
-- trigger that houses every write cannot, because the spelling a contributor typed was never
-- stored. Inventing one by applying the rules backwards would write a title nobody ever typed.
--
-- So: the rule stops, the stored titles stay as they are. If a specific title is wrong, correct
-- that title; that is a smaller and truer repair than un-housing the whole table.
--
-- WHAT STAYS BEHIND ON PURPOSE
--
-- canonicalize_job_title() is V119's, not V120's, and other code calls it. Dropping it here would
-- take out the acronym expansion the admin tools and the title catalogue both rely on.

BEGIN;

-- The rule itself: the two triggers that apply it on every write.
DROP TRIGGER IF EXISTS managers_house_title  ON managers;
DROP TRIGGER IF EXISTS interview_house_title ON interview_reviews;

-- Their trigger bodies, which nothing else calls.
DROP FUNCTION IF EXISTS managers_house_title_trigger();
DROP FUNCTION IF EXISTS interview_house_title_trigger();

-- V120's own helpers. house_job_title() is the entry point the triggers used; it is dropped
-- first because comma_department_title() is called from inside it.
DROP FUNCTION IF EXISTS house_job_title(TEXT);
DROP FUNCTION IF EXISTS comma_department_title(TEXT);

COMMIT;

-- AFTERWARDS
--
-- Flyway still has V120 in flyway_schema_history, and must: the version was applied. Running this
-- does not un-apply it, it removes what it installed. A redeploy of the same jar will NOT put the
-- triggers back, because Flyway will not re-run an applied version. Reinstating the rule means a
-- new migration carrying the same statements.
