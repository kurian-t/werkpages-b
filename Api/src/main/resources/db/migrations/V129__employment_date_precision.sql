-- V129: how precise a researched employment date actually is.
--
-- WHY A COLUMN AND NOT A CONVENTION.
--
-- Research can now establish when an employment began, from a sentence retrieved from a page. A
-- page very often gives only a year ("joined in 2016") or only a month ("since March 2019"), and
-- start_date is a timestamptz: storing 2016 as 2016-01-01 makes a year indistinguishable from a
-- stated first of January. Somebody reading the profile, or an admin merging two records, then has
-- no way to tell a precise date from a truncated one, and start_day is what the merge and the
-- proposal guard compare.
--
-- period_known already says "there is a period here at all". This says how much of it the source
-- actually supplied.
--
-- Nullable with no default, so every existing row and every write that does not mention it is
-- unaffected: RMM reads this schema and does not set these columns (see CLAUDE.md section 10,
-- "adding a nullable column" is the backward-compatible case).

ALTER TABLE career_history
    ADD COLUMN start_precision TEXT,
    ADD COLUMN end_precision   TEXT;

-- The three precisions a page can give. 'day' is a date the source stated in full; it is NOT the
-- default, because an absent value means "nobody recorded how precise this is", which is the
-- truthful state of every row written before this migration.
ALTER TABLE career_history
    ADD CONSTRAINT career_start_precision_valid
        CHECK (start_precision IS NULL OR start_precision IN ('year','month','day')),
    ADD CONSTRAINT career_end_precision_valid
        CHECK (end_precision IS NULL OR end_precision IN ('year','month','day'));

-- A precision with no date behind it is a claim about nothing, and the pair would then disagree
-- with period_known. Mirrors career_period_known_has_a_date, which exists for the same reason.
ALTER TABLE career_history
    ADD CONSTRAINT career_start_precision_has_a_date
        CHECK (start_precision IS NULL OR start_date IS NOT NULL),
    ADD CONSTRAINT career_end_precision_has_a_date
        CHECK (end_precision IS NULL OR end_date IS NOT NULL);

COMMENT ON COLUMN career_history.start_precision IS
    'How precise the SOURCE was about the start: year, month or day. NULL means unrecorded, which '
    'is every row written before V129. A year-only finding is stored as the first day of that '
    'year with precision year, so a truncated date is never mistaken for a stated one.';
COMMENT ON COLUMN career_history.end_precision IS
    'As start_precision, for the end of the employment.';
