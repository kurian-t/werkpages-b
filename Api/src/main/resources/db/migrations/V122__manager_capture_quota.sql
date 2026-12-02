-- A cap on how many PENDING managers one address can create by searching.
--
-- WHAT WAS UNCAPPED
--
-- Every write in this product is capped except this one. SubmissionLimits caps managers, reviews,
-- edits and interviews at 10 a day and companies at 12, and each of those counts
-- `countSubmittedTodayByUser(userId)` - per ACCOUNT. The anonymous search path has no account, so
-- none of them reached it.
--
-- The ghost quotas (anonymous_ghost_quota: 1 per 7 days per address, 50/hour and 200/day
-- site-wide) look like they cover this and do not. They govern whether a search PUBLISHES a
-- manager. When one of them holds, the search still records a `pending_approval` row and answers
-- the ordinary "no manager found" - which is correct behaviour and is deliberately silent, but it
-- means one visitor could add rows to the moderation queue without limit, forever, and nothing
-- counted them.
--
-- Measured on 2026-12-02: 780 of the ~810 manager submissions in 30 days had submitted_by NULL,
-- i.e. came through this path. Every account with a name behind it had between 3 and 10. The
-- volume is mostly ordinary searching for managers who are not listed yet, which is the feature
-- working; the point is that nothing bounded it, and the queue is what absorbs the difference.
--
-- WHY A SEPARATE TABLE FROM company_creation_quota
--
-- Same shape, different question, and they must expire independently: twelve companies and ten
-- captures are different allowances, and joining them would mean a visitor who named a new
-- employer spent part of their manager budget on it.
--
-- THE ADDRESS IS HASHED, NEVER STORED
--
-- Same rule as anonymous_ghost_quota and company_creation_quota: whether an address has been busy,
-- never which address it was. The hash is domain-separated in the application layer so the three
-- tables cannot be joined on it to follow one address between them.
CREATE TABLE IF NOT EXISTS manager_capture_quota (
    id          BIGSERIAL   PRIMARY KEY,
    -- Nullable, like its sibling, so an authenticated path could be counted here later without a
    -- schema change. Today every row comes from the anonymous path and this is always null.
    user_id     UUID,
    -- Nullable because an address we cannot identify must not be bucketed together with every
    -- other unidentifiable caller - that would let one visitor exhaust the allowance for all of
    -- them. An unidentifiable caller is simply not counted here; see the repository.
    ip_hash     TEXT,
    manager_id  BIGINT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT manager_capture_quota_subject CHECK (user_id IS NOT NULL OR ip_hash IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS manager_capture_quota_user_idx ON manager_capture_quota (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS manager_capture_quota_ip_idx   ON manager_capture_quota (ip_hash, created_at DESC);

-- How many captures this subject has made in the window.
--
-- Counts the user and the address together rather than taking the larger of the two, for the same
-- reason company_creation_count does: switching accounts must not hand out a fresh allowance.
CREATE OR REPLACE FUNCTION manager_capture_count(p_user_id UUID, p_ip_hash TEXT, p_hours INT DEFAULT 24)
RETURNS BIGINT AS $$
    SELECT count(*)
    FROM manager_capture_quota q
    WHERE q.created_at > now() - make_interval(hours => p_hours)
      AND ( (p_user_id IS NOT NULL AND q.user_id = p_user_id)
         OR (p_ip_hash IS NOT NULL AND q.ip_hash = p_ip_hash) );
$$ LANGUAGE sql STABLE;

-- Pruning. A rate control, not a record: rows older than the window answer no question.
CREATE OR REPLACE FUNCTION manager_capture_quota_sweep() RETURNS BIGINT AS $$
DECLARE removed BIGINT;
BEGIN
    DELETE FROM manager_capture_quota WHERE created_at < now() - interval '7 days';
    GET DIAGNOSTICS removed = ROW_COUNT;
    RETURN removed;
END;
$$ LANGUAGE plpgsql;
