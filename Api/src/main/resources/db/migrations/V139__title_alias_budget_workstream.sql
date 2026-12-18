-- ─────────────────────────────────────────────────────────────────────────────
-- WHAT THE ALIAS STORE NEEDED ONCE IT HAD A CALLER: A FIFTH METERED WORKSTREAM,
-- AND A TERMINAL STATE FOR A TITLE THAT WAS SIMPLY MISSING.
--
-- V138 added the alias store. The pass that fills it asks the model one question
-- per distinct unresolved title, and every provider request in this product goes
-- through MeteredCall, which reserves against a per-workstream daily cap.
--
-- V125 wrote four workstreams into a CHECK constraint and two operations into
-- another. Both are closed sets on purpose - a typo in a workstream name would
-- otherwise open an unbudgeted account that no cap applies to, silently. So a
-- fifth workstream is a schema change, and this is it.
--
-- WHY NOT REUSE 'research'. The cap exists to bound one kind of spending, and
-- sharing one with discovery research means a heavy discovery day starves title
-- resolution, or the reverse, with nothing in the ledger saying which. The table
-- comment calls them "separately budgeted" and this is the designed extension.
--
-- SAFETY. Widening a CHECK can never fail on existing rows and can never break a
-- writer: every value that was legal stays legal. RMM does not write these
-- tables at all - they are read and written by the WerkPages discovery and AI
-- jobs - so there is no cross-repository ordering concern beyond the usual one
-- in CLAUDE.md section 11.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE ai_budget_days
    DROP CONSTRAINT ai_budget_day_workstream;

ALTER TABLE ai_budget_days
    ADD CONSTRAINT ai_budget_day_workstream CHECK (workstream IN
      ('new_candidates','pending_backlog','published_quality','research','title_alias'));

ALTER TABLE ai_budget_reservations
    DROP CONSTRAINT ai_budget_reservation_workstream;

ALTER TABLE ai_budget_reservations
    ADD CONSTRAINT ai_budget_reservation_workstream CHECK (workstream IN
      ('new_candidates','pending_backlog','published_quality','research','title_alias'));

/*
  THE OPERATION TOO. ai_budget_fingerprint is unique on the fingerprint ALONE,
  partial on the live states, so the operation name is not part of what makes a
  key unique. It is what the audit reads to say which job spent the money, and
  'research' would be a lie about a call that does no research and runs no
  searches.
*/
ALTER TABLE ai_budget_reservations
    DROP CONSTRAINT ai_budget_reservation_operation;

ALTER TABLE ai_budget_reservations
    ADD CONSTRAINT ai_budget_reservation_operation CHECK
      (operation IN ('identity','research','title_alias'));

COMMENT ON TABLE ai_budget_days IS
  'Hard daily spend cap per workstream, enforced by a single conditional UPDATE. cap_cents '
  'is written once per day from configuration and not re-read, so a restart with a larger '
  'cap cannot respend a half-spent day. Five workstreams since V139: the four discovery '
  'accounts and title_alias, which resolves unrecognised job titles against the catalogue.';


-- ─────────────────────────────────────────────────────────────────────────────
-- AND A FIFTH ALIAS STATE: 'promoted'.
--
-- The common answer to "the catalogue does not know this title" is that the
-- title is perfectly good and the catalogue was incomplete. "Dental Hygienist"
-- is not a misspelling of anything; it was just never curated.
--
-- In that case the admin accepts the proposal, the title enters the catalogue
-- under THAT VERY SPELLING, and there is no redirection to make: the catalogue
-- block in house_job_title already returns it. The question is answered and the
-- row must record that, but it cannot record it as 'approved'.
--
-- WHY IT CANNOT BE 'approved'. V138's two conflict triggers make "an approved
-- alias whose key the catalogue holds" impossible in BOTH orders, deliberately:
-- a spelling the catalogue holds is canonical by definition, so an approved
-- alias for it would be a second answer to a settled question. Approving first
-- then promoting is refused by job_titles_not_an_approved_alias; promoting first
-- then approving is refused by job_title_aliases_not_in_catalogue. That is
-- correct and is not being relaxed.
--
-- So the accepted-and-catalogued case needs its own terminal state. V138 already
-- anticipated it: approved_alias_names_a_title carves out recommendation = 'new'
-- precisely because such a row has no alias target. This names the state.
--
-- 'promoted' houses nothing. house_job_title reads state = 'approved' only, and
-- refuse_alias_the_catalogue_already_holds returns early for any other state, so
-- both triggers and the housing pipeline already behave correctly for it without
-- being touched. findUnresolvedTitles excludes a key with a row in ANY state, so
-- the question is not asked again either.
--
-- Widening a CHECK cannot fail on existing rows and cannot break a writer.
-- ─────────────────────────────────────────────────────────────────────────────

/*
  Dropped by PostgreSQL's own generated name. V138 wrote this CHECK inline on the
  column, which names it <table>_<column>_check, and the table has exactly one
  such constraint. Re-added with a name of its own so the next change to it does
  not depend on a generated one.
*/
ALTER TABLE job_title_aliases
    DROP CONSTRAINT job_title_aliases_state_check;

ALTER TABLE job_title_aliases
    ADD CONSTRAINT alias_state_known CHECK (state IN
      ('proposed', 'approved', 'rejected', 'retired', 'promoted'));

COMMENT ON COLUMN job_title_aliases.state IS
    'proposed: a cached recommendation, houses nothing. approved: an admin agreed this spelling '
    'means canonical_id, and house_job_title acts on it. rejected: an admin disagreed. retired: '
    'an approved alias withdrawn, which also reverses what it changed. promoted: the proposal was '
    'a title the catalogue was simply missing, it is now curated under this very spelling, and no '
    'redirection is needed or permitted.';
