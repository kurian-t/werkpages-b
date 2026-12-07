-- ─────────────────────────────────────────────────────────────────────────────
-- HOW MANY TIMES STAGE 6 HAS BEEN TRIED, AND WHEN TO STOP TRYING
--
-- Separates two things the budget ledger had conflated: what has been CHARGED
-- for, and whether the question may be ASKED again.
--
--
-- THE STRANDING, AND WHY IT IS NOT A LEDGER BUG
--
-- ai_budget_fingerprint is UNIQUE over ('reserved','dispatched','settled'). A
-- call that was dispatched and then failed cannot be known not to have been
-- billed, so MeteredCall settles it at the reserved maximum - state 'settled' -
-- and the key stays held. That is conservative and correct: the alternative is
-- paying repeatedly for an answer that may already have been generated and
-- charged for.
--
-- The consequence was that one transient provider failure stranded that
-- candidate's identity question for ever. Nothing was wrong with the accounting.
-- What was missing was a SEPARATE notion of retry eligibility, and anywhere to
-- see that a candidate had stopped making progress.
--
-- Releasing the charged row would have been the wrong fix twice over: it would
-- discard a spending record that may be real, and 'abandoned' does not mean "no
-- charge" either - it means nobody will retry under that key. Neither state is a
-- claim that money was not taken.
--
--
-- WHAT THIS ADDS
--
-- identity_attempts counts PAID ATTEMPTS AT THE CURRENT QUESTION. The ledger
-- keeps every reservation exactly as it is; this says whether a further one is
-- allowed. The reservation fingerprint gains an attempt ordinal so each retry is
-- its own ledger row, which means:
--
--   * no charged reservation is released or rewritten;
--   * every attempt is separately accounted for and separately auditable;
--   * a retry is still refused as a duplicate if an identical attempt is already
--     in flight, because the ordinal only changes between attempts.
--
-- Bounded, because an unbounded retry of a question that keeps failing is a
-- budget leak with extra steps. On exhaustion the candidate is moved to
-- needs_admin_review - the existing visible state, already surfaced in the admin
-- queue - with a decision row saying how many attempts were made. That is the
-- manual-review state: a person can see it, and nothing retries behind their back.
--
-- RESET ON A NEW QUESTION. The counter is about THE CURRENT question, so
-- identity_attempts_for records WHICH question it counts. A new observation, an
-- edited field or a competing profile appearing changes the fingerprint, the
-- stored one no longer matches, and the count restarts at 1 by construction
-- rather than by a sweep remembering to clear it.
--
-- It cannot key off resolution_fingerprint, which holds the last question
-- ANSWERED. A question that has only ever failed has never been written there, so
-- that column cannot distinguish "two failures at this question" from "one
-- failure at each of two questions" - and those are the two cases the bound has
-- to tell apart.
--
-- A PAUSE IS NOT AN ATTEMPT. MeteredCall refuses before reserving when the AI
-- switch is off, so nothing is charged and nothing is counted. This is the same
-- rule the manager auto-review pause fix restored, for the same reason: the
-- switch is a spend control and must be usable at will.
--
--
-- RMM COMPATIBILITY, per CLAUDE.md section 10
--
-- NOT NULL WITH A DEFAULT, which is the safe form: section 10 forbids a NOT NULL
-- column with NO default, because that breaks INSERTs omitting it. Both products
-- write manager_candidates through ManagerDiscoveryService and neither names this
-- column, so both continue unchanged and every existing row reads 0 - correctly,
-- since no attempt has been counted for any of them.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE manager_candidates
    ADD COLUMN IF NOT EXISTS identity_attempts INTEGER NOT NULL DEFAULT 0;

ALTER TABLE manager_candidates
    ADD COLUMN IF NOT EXISTS identity_attempts_for TEXT;

COMMENT ON COLUMN manager_candidates.identity_attempts IS
  'Paid attempts at the CURRENT identity question, reset whenever '
  'resolution_fingerprint changes. Retry eligibility, NOT a spending record - '
  'ai_budget_reservations holds every charge and this never releases or rewrites '
  'one. A pause is not an attempt, because nothing is reserved while the AI switch '
  'is off. On reaching the bound the candidate goes to needs_admin_review.';

COMMENT ON COLUMN manager_candidates.identity_attempts_for IS
  'The identity fingerprint identity_attempts is counted against, so a changed '
  'question restarts the count by construction. NOT resolution_fingerprint, which '
  'holds the last question ANSWERED and is therefore null for a question that has '
  'only ever failed - exactly the case the bound exists for.';

-- The sweep's selection already filters on state; this is for the operator
-- question "which candidates are burning attempts", which has no other index.
CREATE INDEX IF NOT EXISTS manager_candidates_identity_attempts
    ON manager_candidates (identity_attempts)
    WHERE identity_attempts > 0;
