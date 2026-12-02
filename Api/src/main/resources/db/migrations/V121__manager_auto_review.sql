-- WHAT THE MACHINE DECIDED ABOUT A MANAGER, AND WHY.
--
-- The admin queue does not scale with one person. A ghost goes live with no review at all and a
-- search-created row waits for a review that may never come, so the bar today is zero on one path
-- and infinite on the other. An automated first pass raises both.
--
-- This table is the record of that pass. It is not optional and it is not telemetry. Without it
-- you cannot spot check what the machine did, cannot reverse a class of mistake in bulk, cannot
-- see behaviour drift after a model or prompt change, and cannot answer "why is this profile
-- live" in six months.
--
-- WHAT IT IS NOT
--
-- Not verification. Nothing reachable from here can establish that a named person holds a named
-- job; the sources that could are not permitted and plenty of real managers appear nowhere
-- online. This records a plausibility and hygiene judgement, plus whatever public corroboration
-- was found for a spelling. No surface built on it may tell a reader a manager is "verified".
--
-- WHY EVERY DECISION IS WRITTEN DOWN, including the ones that spent no tokens
--
-- A row refused by a hard gate never reaches the model, and recording only the model's answers
-- would leave the queue's largest category invisible: the submissions the system declined to
-- judge. 'gated' and 'error' are decisions. They are the ones worth counting.

CREATE TABLE manager_auto_reviews (
    id              BIGSERIAL PRIMARY KEY,
    manager_id      BIGINT      NOT NULL REFERENCES managers(id) ON DELETE CASCADE,

    -- approve   : nothing to change, nothing resembling it, no gate hit
    -- duplicate : it resembles a live profile; a person decides, this never merges
    -- junk      : not a real submission - keyboard noise, a joke name, a slur
    -- hold      : judged, and not confident enough to publish
    -- gated     : refused before any model ran. gate_reason says which rule
    -- error     : the call failed, timed out, was declined, or came back unreadable
    --
    -- THERE IS NO 'reject'. Rejecting a manager as junk debits the submitter's confidence
    -- score, and an account below the watch threshold has its NEXT submission held - so an
    -- automatic rejection would penalise a real person on a model's say-so, and the penalty
    -- compounds quietly where nobody is looking. 'junk' marks it and puts it in front of a
    -- human, who rejects it in one press. The machine never takes something away.
    verdict         TEXT        NOT NULL
                    CHECK (verdict IN ('approve','duplicate','junk','hold','gated','error')),

    -- WHAT THE ROW WAS WHEN IT WAS JUDGED. A ghost is already published, so a verdict on one can
    -- only ever raise a flag; a pending row can be released by it. Recorded because the same
    -- verdict means two different things depending on this, and approval_status moves afterwards.
    subject_status  TEXT        NOT NULL,

    gate_reason     TEXT,
    confidence      TEXT        CHECK (confidence IS NULL OR confidence IN ('high','medium','low')),

    -- WHETHER ANYTHING PUBLIC BACKED THE SUBMISSION UP, which is what decides publication.
    --
    -- 'corroborated' : a public page supports the employer, the person in that role, or both
    -- 'partly'       : one half checked out and the other did not
    -- 'none'         : the search returned nothing relevant, which is the ORDINARY case
    --
    -- 'none' is not a mark against a submission. Most managers are not public figures and the
    -- sites that would list them are excluded by their own terms. It means a person decides,
    -- not that the submission is doubted.
    corroboration   TEXT        CHECK (corroboration IS NULL
                                       OR corroboration IN ('corroborated','partly','none')),
    reason          TEXT,

    -- WHAT IT WOULD CHANGE, with the before value beside it, and never applied in the same breath
    -- as an approval: a proposed correction is itself the signal that the machine was unsure, so
    -- it routes the row to a person instead of publishing it.
    corrections     JSONB,

    -- WHAT IT FOUND, when it searched: the pages, what they supported, what they did not. The
    -- evidence a human reads to accept or reject a correction. Null when nothing was searched.
    evidence        JSONB,

    duplicate_of    BIGINT      REFERENCES managers(id) ON DELETE SET NULL,

    -- WHICH MODEL AND WHICH PROMPT. Nullable together, because a gated row ran neither, and
    -- writing a model name on a decision no model made would corrupt the only record of what the
    -- model actually does. prompt_version matters as much as model: a prompt edit changes every
    -- decision after it and nothing else would record that it happened.
    model           TEXT,
    prompt_version  INT         CHECK (prompt_version IS NULL OR prompt_version > 0),

    input_tokens    INT,
    output_tokens   INT,
    latency_ms      INT,

    -- FALSE IN SHADOW MODE, which is how this ships. The verdicts accumulate and nothing acts on
    -- them, so the only evidence about whether the prompt is right exists before it can do harm.
    acted           BOOLEAN     NOT NULL DEFAULT FALSE,

    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    -- A gate that fired says which one. Otherwise the queue shows "held" with no reason and the
    -- admin is back to guessing, which is the thing being replaced.
    CONSTRAINT auto_review_gated_has_reason
        CHECK (verdict <> 'gated' OR gate_reason IS NOT NULL),

    -- A duplicate names what it duplicates. Without it the verdict is an accusation with no
    -- subject and the admin cannot act on it without searching by hand.
    CONSTRAINT auto_review_duplicate_names_the_other
        CHECK (verdict <> 'duplicate' OR duplicate_of IS NOT NULL),

    -- A row cannot be a duplicate of itself.
    CONSTRAINT auto_review_duplicate_is_another_row
        CHECK (duplicate_of IS NULL OR duplicate_of <> manager_id),

    -- A verdict the model produced records which model produced it. The two that bypass it do not.
    CONSTRAINT auto_review_model_verdicts_name_the_model
        CHECK (verdict IN ('gated','error')
               OR (model IS NOT NULL AND prompt_version IS NOT NULL))
);

-- The admin queue reads the latest verdict for the row it is drawing.
CREATE INDEX manager_auto_reviews_manager ON manager_auto_reviews (manager_id, created_at DESC);

-- Reading the shadow run: what it decided, in order, before anything acted.
CREATE INDEX manager_auto_reviews_unacted ON manager_auto_reviews (created_at DESC)
    WHERE acted = FALSE;


-- THE ROW'S OWN ANSWER, so the queue and the directory can say what happened to it without
-- joining the audit on every render.
--
-- Nullable, and null means "not looked at yet" rather than "nothing found". Every manager that
-- predates this is null, which is the truth about them.
ALTER TABLE managers
    ADD COLUMN auto_review_outcome TEXT
        CHECK (auto_review_outcome IS NULL
               OR auto_review_outcome IN ('approved','duplicate','junk','held','gated','error')),
    ADD COLUMN auto_reviewed_at    TIMESTAMPTZ;

-- Finding what still needs a pass, which is what the catch-up sweep asks for. Partial, because
-- the answer is almost always "the small unreviewed tail", not the whole table.
CREATE INDEX managers_awaiting_auto_review ON managers (created_at)
    WHERE auto_reviewed_at IS NULL;

COMMENT ON COLUMN managers.auto_review_outcome IS
    'The latest automated first-pass outcome. Not verification: see manager_auto_reviews.';
