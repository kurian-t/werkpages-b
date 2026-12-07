-- ─────────────────────────────────────────────────────────────────────────────
-- WHEN THE TITLE ON A PROFILE WAS NOBODY'S STATEMENT
--
-- A discovery candidate may be approvable without anybody having stated a job
-- title: the name, the employer and the country are established and the title
-- simply never appeared. The product's answer is to display "Manager" - true of
-- every manager on the site by construction, and the least specific thing that
-- can be said - rather than hold the profile for want of a word.
--
--
-- WHY A COLUMN AND NOT JUST THE STRING
--
-- managers.title is TEXT NOT NULL, so the fallback has to be STORED; there is no
-- option to leave it empty and let a renderer fill it in. Which means that
-- without this column, "Manager" written as a fallback and "Manager" because
-- somebody said so are the same bytes, and nothing downstream can tell a placeholder
-- from a statement.
--
-- That matters in three places that already exist:
--
--   * DISPLAY. A title nobody asserted should not be presented with the same
--     confidence as one somebody did.
--   * THE AI REVIEW. CandidateDecisionEngine treats a title correction as a
--     different kind of thing from a title being filled in for the first time.
--     A fallback is an empty title wearing a word, and a correction to it is a
--     FILL, not a disagreement with a human.
--   * EVIDENCE. The B2B snippet rule is that a snippet may CONFIRM a supplied
--     fact and may never fill or correct a field. A fallback is not a supplied
--     fact, so there is nothing for a snippet to confirm, and this column is how
--     that distinction survives into the evidence checks.
--
--
-- NOT A GENERAL "unverified" FLAG
--
-- It says one thing: this exact column's value was defaulted rather than stated.
-- It is deliberately not a confidence score, not a verification status, and not a
-- claim about the rest of the row - every one of which would invite being read as
-- more than it is.
--
--
-- RMM COMPATIBILITY, per CLAUDE.md section 10
--
-- NOT NULL WITH A DEFAULT, the form section 10 permits: an INSERT omitting it
-- still works and every existing row reads FALSE, which is correct - every title
-- on the site today was written by somebody or imported from a record, and none
-- of them is this fallback. RMM does not read it.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE managers
    ADD COLUMN IF NOT EXISTS title_is_fallback BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN managers.title_is_fallback IS
  'TRUE when managers.title holds the "Manager" fallback because no title was ever '
  'stated, rather than a title somebody asserted. managers.title is NOT NULL so the '
  'fallback must be stored, and without this flag a placeholder and a statement are '
  'the same bytes. Says nothing about any other column.';

-- Whoever is clearing the queue will want "which published profiles are still
-- wearing the fallback". Partial, because almost none of them are.
CREATE INDEX IF NOT EXISTS managers_title_is_fallback
    ON managers (title_is_fallback)
    WHERE title_is_fallback;
