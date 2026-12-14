-- ============================================================================
-- THE PLACEHOLDER GOES WHEN A REAL RATING ARRIVES, AND THE DATABASE DECIDES IT.
--
-- WHAT WAS REPORTED
--
-- "When a user adds a real rating the fake one is not auto-deleting. I need to
-- manually go in and delete it myself." Reported from the admin panel, with a
-- profile showing a fabricated rating beside a genuine one.
--
-- WHY IT HAPPENED
--
-- Retirement was a Java step every submission path had to remember, and three
-- of the seven paths that record a genuine rating never did:
--
--   * ManagerService.createDropOffReview - somebody rates a manager, presses
--     submit without an account, and the rating is written live and public.
--     This is the likeliest production case by a wide margin, because the
--     profiles that carry placeholders are the ones found by search, and a
--     logged-out visitor rating one takes exactly this path.
--   * ManagerService.publishAnonymously - an admin publishes a captured draft
--     as a real public rating.
--   * RoleAwareSubmissionService.insertRatingAndCharge - the role-aware
--     submission, which inserts held and settles to live in the same
--     transaction. Behind ROLE_AWARE_SUBMISSION_ENABLED, so it has broken
--     nothing yet, and would have the day the flag is turned on.
--
-- The other four call retireExampleRating and always have. Nothing told the
-- three they had to, which is what a rule enforced by remembering costs: the
-- four that work are not evidence, they are a sample.
--
-- WHY IT IS A TRIGGER AND NOT THREE MORE CALLS
--
-- A fourth omission is one new submission path away, and the next one will be
-- in a service that does not exist yet. "A manager never holds a placeholder
-- and a genuine rating at the same time" is an invariant about the data, so it
-- belongs where the data is, next to the trigger that classifies placeholders
-- on the way in (V108) and the one that keeps company statistics (V90).
-- CLAUDE.md section 13.
--
-- WHAT COUNTS AS A REAL RATING
--
-- ReviewSql.genuine: live, not deleted, origin 'contributor'. A HELD rating
-- retires nothing - it is not visible to anybody, so the demonstration still
-- has something to demonstrate - and it retires the placeholder at the moment
-- it is released, through the UPDATE arm below. That is the release path
-- SubmissionEmploymentRelease takes when an admin approves a profile, which
-- was the fourth gap and is closed by the same trigger.
--
-- WHAT IT DELETES
--
-- Exactly what ReviewRepository.deleteSeedReview has deleted on the four
-- working paths for as long as the column has existed: the manager's
-- platform-generated placeholder, outright. Not soft-deleted. ManagerMergeService
-- soft-deletes a redundant seed on purpose, and that stays as it is - a merge
-- keeps the record that a profile was ever seeded because the profile survives
-- the merge and the question "was this seeded" is still answerable about it.
-- This is the other case: the placeholder's whole reason to exist has ended, and
-- making this path behave differently from the four beside it would leave a
-- profile's history depending on which form its first contributor used.
--
-- Guarded against the three references that would RESTRICT the delete, so a
-- contributor's submission can never be refused because of something attached
-- to a fabricated row. None of them can hold a placeholder as the paths stand -
-- an example has no claim, so it cannot be in a role conflict, and supersessions
-- belong to career edits - and the submission failing is a far worse outcome
-- than the placeholder surviving, so the question is asked rather than assumed.
--
-- WHAT THE JAVA STILL DOES
--
-- retireExampleRating stays on its four call sites, unchanged. It runs after
-- the submission's transaction commits, finds the row already gone, and skips
-- its recalculation - a no-op, kept deliberately so that a deployment with this
-- migration applied and an older jar, or the reverse, retires the placeholder
-- either way.
--
-- NOTHING RECALCULATES HERE, AND NOTHING NEEDS TO.
--
-- Since V106 a placeholder is origin 'platform_example', and recalculate counts
-- ReviewSql.genuine, which excludes it. So the manager's cached average and
-- rating count never included the row being deleted and do not move when it
-- goes. company_stats_live and the employment projections are maintained by
-- their own DELETE triggers on this table.
-- ============================================================================

CREATE OR REPLACE FUNCTION retire_placeholder_rating() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    retired INTEGER;
BEGIN
    DELETE FROM reviews p
     WHERE p.manager_id = NEW.manager_id
       -- weight = TRUE first: reviews_weight_idx (manager_id, weight) WHERE
       -- weight = TRUE is partial on exactly this, so the lookup is an index
       -- probe rather than a scan of the manager's ratings. origin is the
       -- authority on what a placeholder is (V106); weight is the same fact
       -- spelled the older way, and V108 made the two agree on every row.
       AND p.weight = TRUE
       AND p.origin = 'platform_example'
       AND p.id <> NEW.id
       AND NOT EXISTS (SELECT 1 FROM role_conflict_reviews  x WHERE x.review_id  = p.id)
       AND NOT EXISTS (SELECT 1 FROM review_supersessions   x WHERE x.replaced_by = p.id)
       AND NOT EXISTS (SELECT 1 FROM reviews                x WHERE x.merge_duplicate_of = p.id);

    GET DIAGNOSTICS retired = ROW_COUNT;
    IF retired > 0 THEN
        RAISE DEBUG 'retired % placeholder rating(s) for manager % after genuine rating %',
                    retired, NEW.manager_id, NEW.id;
    END IF;
    RETURN NULL;
END;
$$;

COMMENT ON FUNCTION retire_placeholder_rating() IS
    'Removes a manager''s platform-generated placeholder the moment a genuine rating becomes '
    'publicly visible on that manager. Fired by reviews_retire_placeholder_ins and _upd.';

DROP TRIGGER IF EXISTS reviews_retire_placeholder_ins ON reviews;
CREATE TRIGGER reviews_retire_placeholder_ins
    AFTER INSERT ON reviews
    FOR EACH ROW
    WHEN (NEW.origin = 'contributor'
          AND NEW.disposition = 'live'
          AND NEW.deleted_at IS NULL
          AND NEW.manager_id IS NOT NULL)
    EXECUTE FUNCTION retire_placeholder_rating();

-- The release arm. A role-aware rating is inserted held and settled in the same
-- transaction, and a rating held pending profile approval is released days
-- later by SubmissionEmploymentRelease; both become visible through an UPDATE
-- of disposition, not an insert, so the INSERT trigger alone would have left
-- every one of those placeholders standing.
DROP TRIGGER IF EXISTS reviews_retire_placeholder_upd ON reviews;
CREATE TRIGGER reviews_retire_placeholder_upd
    AFTER UPDATE OF disposition ON reviews
    FOR EACH ROW
    WHEN (NEW.origin = 'contributor'
          AND NEW.disposition = 'live'
          AND OLD.disposition IS DISTINCT FROM 'live'
          AND NEW.deleted_at IS NULL
          AND NEW.manager_id IS NOT NULL)
    EXECUTE FUNCTION retire_placeholder_rating();

-- ============================================================================
-- AND THE ONES ALREADY STANDING.
--
-- The trigger fixes submissions from here on. It does nothing about the
-- profiles that already show a fabricated rating beside a real one, which is
-- what was actually reported and what an admin has been deleting by hand.
--
-- Deletes the placeholder only where a genuine, live, undeleted rating already
-- exists on the same manager - the condition the trigger would have acted on
-- had it existed when that rating arrived. A manager with no genuine rating
-- keeps its placeholder, because the placeholder is still doing its job there.
--
-- No recalculation, for the reason given above: these rows never counted.
-- ============================================================================

DO $$
DECLARE
    cleared INTEGER;
BEGIN
    DELETE FROM reviews p
     WHERE p.weight = TRUE
       AND p.origin = 'platform_example'
       AND EXISTS (
             SELECT 1 FROM reviews g
              WHERE g.manager_id  = p.manager_id
                AND g.origin      = 'contributor'
                AND g.disposition = 'live'
                AND g.deleted_at IS NULL)
       AND NOT EXISTS (SELECT 1 FROM role_conflict_reviews  x WHERE x.review_id  = p.id)
       AND NOT EXISTS (SELECT 1 FROM review_supersessions   x WHERE x.replaced_by = p.id)
       AND NOT EXISTS (SELECT 1 FROM reviews                x WHERE x.merge_duplicate_of = p.id);

    GET DIAGNOSTICS cleared = ROW_COUNT;
    RAISE NOTICE 'V136: removed % placeholder rating(s) from profiles that already hold a genuine one', cleared;
END;
$$;
