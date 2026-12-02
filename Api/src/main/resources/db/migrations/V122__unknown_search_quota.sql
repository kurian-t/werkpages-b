-- A cap on how many UNKNOWN-MANAGER SEARCHES one address may make in 24 hours.
--
-- WHAT WAS UNCAPPED
--
-- Every write in this product is capped except this one. SubmissionLimits caps managers, reviews,
-- edits and interviews at 10 a day and companies at 12, and each counts
-- `countSubmittedTodayByUser(userId)` - per ACCOUNT. A search by a logged-out visitor has no
-- account, so none of those limits ever reached it.
--
-- The ghost quotas (anonymous_ghost_quota: 1 per 7 days per address, 50/hour and 200/day
-- site-wide) look like they cover this and do not. They govern whether a search PUBLISHES a
-- manager. When one of them holds, the search still records a `pending_approval` row and answers
-- the ordinary "no manager found" - correct behaviour, and deliberately silent - but it meant one
-- visitor could add rows to the moderation queue without limit, forever, and nothing counted them.
--
-- Measured on 2026-12-02: 780 of the ~810 manager submissions in 30 days had submitted_by NULL,
-- i.e. arrived this way. Every account with a name behind it had between 3 and 10.
--
-- WHY 50
--
-- "Is it normal for a person to sit around and search 50 managers in an hour?" It is not. A heavy
-- real user searches a handful. Fifty unknown names from one address in a day is enumeration or a
-- scraper, and 50 is high enough that no real person will meet it.
--
-- WHY A SEPARATE TABLE FROM company_creation_quota
--
-- Same shape, different question, and they must expire independently: twelve companies and fifty
-- searches are different allowances, and sharing a table would mean a visitor who named a new
-- employer spent part of their search budget on it.
--
-- THE ADDRESS IS HASHED, NEVER STORED
--
-- Same rule as anonymous_ghost_quota and company_creation_quota: whether an address has been busy,
-- never which address it was. The hash is domain-separated in the application layer so the three
-- tables cannot be joined on it to follow one address between them.
CREATE TABLE IF NOT EXISTS unknown_search_quota (
    id          BIGSERIAL   PRIMARY KEY,
    -- Nullable, like its sibling, so an authenticated path could be counted here later without a
    -- schema change. Today every row comes from the logged-out path and this is always null.
    user_id     UUID,
    -- Nullable because an address we cannot identify must not be bucketed together with every
    -- other unidentifiable caller - that would let one visitor exhaust the allowance for all of
    -- them. An unidentifiable caller is simply not counted; see the repository.
    ip_hash     TEXT,
    manager_id  BIGINT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT unknown_search_quota_subject CHECK (user_id IS NOT NULL OR ip_hash IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS unknown_search_quota_user_idx ON unknown_search_quota (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS unknown_search_quota_ip_idx   ON unknown_search_quota (ip_hash, created_at DESC);

-- How many unknown-manager searches this subject has made in the window.
--
-- Counts the user and the address together rather than taking the larger of the two, for the same
-- reason company_creation_count does: switching accounts must not hand out a fresh allowance.
CREATE OR REPLACE FUNCTION unknown_search_count(p_user_id UUID, p_ip_hash TEXT, p_hours INT DEFAULT 24)
RETURNS BIGINT AS $$
    SELECT count(*)
    FROM unknown_search_quota q
    WHERE q.created_at > now() - make_interval(hours => p_hours)
      AND ( (p_user_id IS NOT NULL AND q.user_id = p_user_id)
         OR (p_ip_hash IS NOT NULL AND q.ip_hash = p_ip_hash) );
$$ LANGUAGE sql STABLE;

-- Pruning. A rate control, not a record: rows older than the window answer no question.
CREATE OR REPLACE FUNCTION unknown_search_quota_sweep() RETURNS BIGINT AS $$
DECLARE removed BIGINT;
BEGIN
    DELETE FROM unknown_search_quota WHERE created_at < now() - interval '7 days';
    GET DIAGNOSTICS removed = ROW_COUNT;
    RETURN removed;
END;
$$ LANGUAGE plpgsql;
