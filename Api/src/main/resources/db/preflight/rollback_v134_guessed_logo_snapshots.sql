-- ─────────────────────────────────────────────────────────────────────────────
-- ROLLBACK: PUT BACK THE LOGO SNAPSHOTS V134 CLEARED
--
-- V134 NULLed managers.company_logo_url on rows whose stored img.logo.dev URL was
-- built from a domain the company does not have - a leftover from when logos were
-- found by guessing a domain from the company name. Every cleared value was
-- recorded in managers_logo_snapshot_backup, so this is the exact undo.
--
--
-- WHEN YOU WOULD RUN THIS
--
-- If a "guessed" domain turns out to have been right and the COMPANY row is the
-- one that is wrong - a company whose resolved domain is a rebrand, a regional
-- site, or simply a bad resolution - so the snapshot was the better answer after
-- all. That is the only case. A logo merely going missing is not it: a missing
-- logo means the company row has neither a logo_url nor a domain, and the fix for
-- that is to resolve the COMPANY, not to restore a guess.
--
-- Before restoring, look at the row and decide which is actually right:
--
--   SELECT b.manager_id, b.old_logo_url, b.guessed_domain, b.company_domain,
--          c.name, c.logo_url
--     FROM managers_logo_snapshot_backup b
--     JOIN managers  m ON m.id = b.manager_id
--     LEFT JOIN companies c ON c.id = m.company_id;
--
-- If the COMPANY is wrong, the better repair is to correct companies.domain and
-- companies.logo_url - once, for every manager there - rather than restoring a
-- per-manager copy. That is the whole reason the projection prefers the company.
--
--
-- WHAT THIS DOES NOT UNDO
--
-- The projection change. COALESCE(c.logo_url, m.company_logo_url) still prefers
-- the company, so restoring a snapshot only changes what is displayed where the
-- company row has NO logo_url of its own. If you want the snapshot to win over a
-- company that has one, the snapshot is not the mechanism - fix the company.
-- ─────────────────────────────────────────────────────────────────────────────

\echo ''
\echo '=== What would be restored ==============================================='

SELECT b.manager_id,
       m.name                AS manager_name,
       b.old_logo_url,
       b.guessed_domain,
       b.company_domain,
       m.company_logo_url    AS current_value
  FROM managers_logo_snapshot_backup b
  JOIN managers m ON m.id = b.manager_id
 ORDER BY b.manager_id;

\echo ''
\echo '=== THE RESTORE - commented out. Read the above first. =================='
--
-- Only restores rows still carrying NULL, so a snapshot somebody has deliberately
-- set since V134 ran is not overwritten by this.
--
-- BEGIN;
--
-- UPDATE managers m
--    SET company_logo_url = b.old_logo_url,
--        updated_at       = now()
--   FROM managers_logo_snapshot_backup b
--  WHERE b.manager_id = m.id
--    AND m.company_logo_url IS NULL;
--
-- -- Expect the row count above. Then, if you are restoring everything and want
-- -- the repair to be re-runnable from a clean slate:
-- -- DELETE FROM managers_logo_snapshot_backup;
--
-- COMMIT;
