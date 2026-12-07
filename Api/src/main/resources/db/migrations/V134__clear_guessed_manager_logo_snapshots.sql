-- ─────────────────────────────────────────────────────────────────────────────
-- CLEAR THE GUESSED LOGOS LEFT ON MANAGER ROWS
--
-- Runs once, on the WerkPages deploy. Nobody edits a profile by hand.
--
--
-- WHAT IS BEING CLEARED, AND HOW IT IS KNOWN TO BE WRONG
--
-- Logos used to be found by deriving a domain from the company name. Those URLs
-- are still sitting on manager rows:
--
--   manager_logo : https://img.logo.dev/novascotiapower.com?...   <- a GUESS
--   company      : Nova Scotia Power, domain nspower.ca
--   company_logo : https://img.logo.dev/nspower.ca?...            <- the truth
--
-- logo.dev SERVES an image for the guessed domain, so the profile drew a
-- confident mark for the wrong business while the company picker one line below
-- drew the right one. A missing logo is cosmetic; a confident wrong one is a
-- data-integrity problem.
--
-- A stored img.logo.dev URL carries the domain it was built from, so a
-- disagreement with the company's own resolved domain is not a heuristic - it is
-- proof that the URL was built for a different company. CompanyRepository is
-- explicit that the company row is the single source of truth for a logo and
-- that "the logo is only correct BECAUSE the domain is", written together.
--
--
-- WHAT IS DELIBERATELY LEFT ALONE
--
--   * a snapshot that is NOT an img.logo.dev URL. That is somebody's explicit
--     pick - an uploaded or pasted image - and this has no business overwriting
--     a human's answer.
--   * a snapshot whose embedded domain MATCHES the company's. Nothing is wrong
--     with it, and the projection prefers the company's copy anyway.
--   * a manager with no company_id, or a company with no domain. Nothing to
--     compare against, so nothing is provable, so nothing is touched.
--
-- The projection change (COALESCE(c.logo_url, m.company_logo_url)) already fixes
-- every row whose company HAS a logo_url. This migration exists for the rest:
-- where the company's logo_url is null, the snapshot is still the only candidate
-- and a guessed one would go on winning over the correct resolved domain.
--
--
-- REVERSIBLE
--
-- Every cleared value is kept in managers_logo_snapshot_backup with the reason,
-- so this is undoable in one statement. Rollback:
--   db/preflight/rollback_v134_guessed_logo_snapshots.sql
--
-- No RMM impact: this writes only managers.company_logo_url, a column RMM reads
-- and does not depend on being non-null - it is nullable today and plenty of
-- rows already carry NULL.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE IF NOT EXISTS managers_logo_snapshot_backup (
    manager_id       BIGINT PRIMARY KEY REFERENCES managers(id) ON DELETE CASCADE,
    old_logo_url     TEXT   NOT NULL,
    guessed_domain   TEXT   NOT NULL,
    company_domain   TEXT   NOT NULL,
    cleared_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE managers_logo_snapshot_backup IS
  'What V134 cleared from managers.company_logo_url, and why: a logo.dev URL built '
  'from a guessed domain that disagreed with the company''s resolved domain. Kept so '
  'the repair is reversible.';

WITH candidates AS (
    SELECT m.id,
           m.company_logo_url AS old_logo_url,
           -- The domain the stored URL was built from: everything between
           -- 'img.logo.dev/' and the query string.
           lower(split_part(split_part(m.company_logo_url, 'img.logo.dev/', 2), '?', 1))
               AS guessed_domain,
           lower(btrim(c.domain)) AS company_domain
      FROM managers m
      JOIN companies c ON c.id = m.company_id
     WHERE m.company_logo_url LIKE '%img.logo.dev/%'
       AND NULLIF(btrim(c.domain), '') IS NOT NULL
), stale AS (
    SELECT * FROM candidates
     WHERE guessed_domain <> ''
       AND guessed_domain <> company_domain
)
INSERT INTO managers_logo_snapshot_backup
      (manager_id, old_logo_url, guessed_domain, company_domain)
SELECT id, old_logo_url, guessed_domain, company_domain FROM stale
    ON CONFLICT (manager_id) DO NOTHING;

UPDATE managers m
   SET company_logo_url = NULL,
       updated_at       = now()
  FROM managers_logo_snapshot_backup b
 WHERE b.manager_id = m.id
   AND m.company_logo_url = b.old_logo_url;
