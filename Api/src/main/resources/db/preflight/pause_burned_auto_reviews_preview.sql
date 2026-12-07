-- ─────────────────────────────────────────────────────────────────────────────
-- WHICH PENDING MANAGERS LEFT THE AUTO-REVIEW QUEUE ONLY BECAUSE AI WAS PAUSED
--
-- READ-ONLY. Sections 1 to 5 are SELECTs and change nothing. Section 6 is the
-- repair and is commented out; read sections 1 to 5 first and run it only if you
-- want its exact, named rows requeued.
--
--
-- THE BUG THIS LOOKS FOR
--
-- `AnthropicClient` throws ProcessingPaused while the operator's AI switch is
-- off. ManagerAutoReviewService's recover treated that like any other provider
-- failure: it wrote an `error` verdict into manager_auto_reviews AND, in the
-- same transaction, stamped managers.auto_reviewed_at. The sweep selects only
-- `auto_reviewed_at IS NULL`, so every row a pass touched while paused left the
-- queue permanently, unjudged, up to the batch size of 50 per pass. Turning the
-- switch back on did not bring them back.
--
-- Fixed in ManagerAutoReviewService.wasPaused: a paused call now records nothing
-- and stamps nothing. This script is about the rows burned BEFORE that fix.
--
--
-- HOW A BURNED ROW IS IDENTIFIED, AND WHY IT CANNOT BE CONFUSED WITH A REAL ONE
--
-- ProcessingPaused's message is generated in exactly one place and is a constant
-- prefix:
--
--     "AI processing is switched off, so no " + operation + " call was made"
--
-- The recover stored `err.getMessage()` verbatim in manager_auto_reviews.reason,
-- so the match is on that prefix and is exact. A genuine provider failure - a
-- timeout, a 529, an unparseable body - carries the provider's own message and
-- cannot collide with it.
--
-- THE MESSAGE PREFIX IS THE ONLY DISCRIMINATOR, AND THAT IS ENOUGH. It is worth
-- being exact about why, because the obvious corroboration does NOT hold: the
-- recover calls record(...) with its verdict argument null on EVERY failure
-- path, so model, confidence, input_tokens and output_tokens are null on a
-- genuine provider failure just as they are on a paused one. V121's
-- auto_review_model_verdicts_name_the_model constraint exempts 'error'
-- specifically to allow that.
--
-- So do not read a null model as evidence of a pause. The message is the
-- evidence: it is generated in exactly one constructor, it is a constant prefix,
-- and no provider error message can begin with it. Section 2 checks what is
-- actually checkable - that every matched row carries the identical message and
-- that none of them acted on anything.
--
--
-- WHY THIS IS NOT "RESET EVERYTHING WITH auto_review_outcome = 'error'"
--
-- That would also requeue every row whose call genuinely failed and was
-- genuinely paid for, which the queue has deliberately given up on so the sweep
-- does not pay for it again every night. Section 5 counts those separately so
-- you can see the difference before deciding.
--
-- Three further conditions narrow it to rows where requeueing is actually
-- correct:
--
--   a) the pause row must be the manager's LATEST auto-review. If a later
--      genuine verdict exists, the row was judged after the pause and
--      auto_reviewed_at is that judgement's stamp, not the pause's. Nothing to
--      repair.
--   b) the manager must still be pending_approval. If an admin has since
--      approved, rejected or ghosted it, the decision has been made by a person
--      and the AI queue has no further business with it.
--   c) auto_review_outcome must still be 'error'. Anything else means something
--      has written a newer outcome.
--
-- ─────────────────────────────────────────────────────────────────────────────

\echo ''
\echo '=== 1. Does this database carry any pause-burned rows at all? ==========='

SELECT count(*)                                            AS pause_rows_total,
       count(DISTINCT manager_id)                           AS managers_touched,
       min(created_at)                                      AS first_seen,
       max(created_at)                                      AS last_seen
  FROM manager_auto_reviews
 WHERE verdict = 'error'
   AND reason LIKE 'AI processing is switched off%';

\echo ''
\echo '=== 2. Is the matched set internally consistent? ========================'
\echo '    distinct_messages must be 1 and acted_on_anything must be 0.'
\echo '    A null model proves NOTHING here - every error row has one, paused'
\echo '    or not - so the message itself is what is being checked.'

SELECT count(*)                        AS pause_rows,
       count(DISTINCT reason)          AS distinct_messages,
       count(*) FILTER (WHERE acted)   AS acted_on_anything,
       min(reason)                     AS the_message
  FROM manager_auto_reviews
 WHERE verdict = 'error'
   AND reason LIKE 'AI processing is switched off%';

\echo ''
\echo '=== 3. THE REPAIR SET: the exact managers section 6 would requeue ======='

WITH latest AS (
    SELECT DISTINCT ON (manager_id)
           manager_id, id AS review_id, verdict, reason, created_at
      FROM manager_auto_reviews
     ORDER BY manager_id, created_at DESC, id DESC
)
SELECT m.id,
       m.name,
       m.company,
       m.approval_status,
       m.auto_review_outcome,
       m.auto_reviewed_at,
       l.created_at AS pause_recorded_at
  FROM managers m
  JOIN latest   l ON l.manager_id = m.id
 WHERE l.verdict = 'error'
   AND l.reason LIKE 'AI processing is switched off%'
   AND m.approval_status    = 'pending_approval'
   AND m.auto_review_outcome = 'error'
 ORDER BY m.id;

\echo ''
\echo '=== 4. Excluded, and why - these are NOT repaired ======================='

WITH latest AS (
    SELECT DISTINCT ON (manager_id)
           manager_id, id AS review_id, verdict, reason
      FROM manager_auto_reviews
     ORDER BY manager_id, created_at DESC, id DESC
),
paused AS (
    SELECT DISTINCT manager_id FROM manager_auto_reviews
     WHERE verdict = 'error' AND reason LIKE 'AI processing is switched off%'
)
SELECT CASE
         WHEN l.verdict <> 'error'
              OR l.reason NOT LIKE 'AI processing is switched off%'
           THEN 'judged again after the pause, so the stamp is that verdict''s'
         WHEN m.approval_status <> 'pending_approval'
           THEN 'a person has since decided it (' || m.approval_status || ')'
         WHEN m.auto_review_outcome <> 'error'
           THEN 'a newer outcome has been written (' || m.auto_review_outcome || ')'
         ELSE 'other'
       END                  AS why_excluded,
       count(*)             AS managers
  FROM paused p
  JOIN managers m ON m.id = p.manager_id
  JOIN latest   l ON l.manager_id = p.manager_id
 WHERE NOT (l.verdict = 'error'
            AND l.reason LIKE 'AI processing is switched off%'
            AND m.approval_status    = 'pending_approval'
            AND m.auto_review_outcome = 'error')
 GROUP BY 1
 ORDER BY 2 DESC;

\echo ''
\echo '=== 5. For contrast: GENUINE failures, which stay given up on =========='
\echo '    these reached the provider and may have been billed. They are NOT'
\echo '    requeued, and a blanket reset of auto_review_outcome would have'
\echo '    requeued every one of them.'

SELECT count(DISTINCT manager_id) AS managers_with_real_error_verdicts
  FROM manager_auto_reviews
 WHERE verdict = 'error'
   AND reason NOT LIKE 'AI processing is switched off%';

\echo ''
\echo '=== 6. THE REPAIR - commented out. Read 1 to 5 first. =================='
--
-- Requeueing is clearing the stamp and the outcome, and nothing else. It does
-- NOT delete the manager_auto_reviews rows: those are the audit trail of what
-- the sweep did while paused, they are accurate, and losing them would hide the
-- only evidence this ever happened.
--
-- The WHERE clause is character-for-character section 3's, so what you read is
-- what you change. Run it inside the transaction as written and read the row
-- count against section 3's before committing.
--
-- BEGIN;
--
-- WITH latest AS (
--     SELECT DISTINCT ON (manager_id)
--            manager_id, verdict, reason
--       FROM manager_auto_reviews
--      ORDER BY manager_id, created_at DESC, id DESC
-- ),
-- repairable AS (
--     SELECT m.id
--       FROM managers m
--       JOIN latest   l ON l.manager_id = m.id
--      WHERE l.verdict = 'error'
--        AND l.reason LIKE 'AI processing is switched off%'
--        AND m.approval_status    = 'pending_approval'
--        AND m.auto_review_outcome = 'error'
-- )
-- UPDATE managers m
--    SET auto_reviewed_at    = NULL,
--        auto_review_outcome = NULL
--  WHERE m.id IN (SELECT id FROM repairable);
--
-- -- Expect exactly section 3's row count. If it differs, something changed
-- -- between the two reads: ROLLBACK and run this script again.
--
-- COMMIT;
--
--
-- AFTERWARDS. The rows are back in the sweep's selection and will be judged on
-- its next pass. Confirm with:
--
--   SELECT count(*) FROM managers
--    WHERE approval_status = 'pending_approval' AND auto_reviewed_at IS NULL;
--
-- Make sure the AI switch is ON before expecting anything to happen, or the
-- fixed code will correctly skip them again - this time without burning them.
